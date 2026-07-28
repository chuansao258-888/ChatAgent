package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live-Redis contract for the clarificationId primary hash and the session recovery pointer.
 *
 * <p>These run against a real Redis because the guarantees under test are Lua/CAS guarantees: an
 * embedded or mocked client would prove nothing about atomicity across the two keys. Per
 * {@code PK-016}, none of the assertions rely on a mutation count — every transition is judged by
 * the store's explicit typed outcome.</p>
 */
class RedisTaskClarificationStoreRedisIT {

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;
    private static ObjectMapper objectMapper;
    private static boolean redisAvailable;

    private String sessionId;
    private RedisTaskClarificationStore store;

    @BeforeAll
    static void connect() {
        RedisStandaloneConfiguration configuration =
                new RedisStandaloneConfiguration("127.0.0.1", 6379);
        String password = System.getenv("CHATAGENT_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) {
            configuration.setPassword(password);
        }
        connectionFactory = new LettuceConnectionFactory(configuration);
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try {
            redis.hasKey("chatagent:task-clarification:probe");
            redisAvailable = true;
        } catch (RuntimeException unavailable) {
            // Environment-gated like the other live-infrastructure contracts: skip loudly rather
            // than pass vacuously when Redis is absent or the credential was not loaded.
            redisAvailable = false;
        }
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void newSession() {
        assumeTrue(redisAvailable, "live Redis on 127.0.0.1:6379 with CHATAGENT_REDIS_PASSWORD is required");
        sessionId = "it-" + UUID.randomUUID();
        store = new RedisTaskClarificationStore(redis, objectMapper, 5);
    }

    @AfterEach
    void clearSessionKeys() {
        if (!redisAvailable) {
            return;
        }
        redis.delete(redis.keys(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}*"));
    }

    @Test
    void shouldCreateThePrimaryHashAndPointTheSessionAtIt() {
        PendingTaskClarification pending = clarification("c-1", "user-1");

        assertThat(store.create(pending)).isEqualTo(TaskClarificationStore.CreateOutcome.CREATED);
        assertThat(store.stateOf(sessionId, "c-1")).isEqualTo(TaskClarificationState.PENDING);
        assertThat(store.findById(sessionId, "c-1")).isNotNull();
    }

    @Test
    void shouldRejectASecondCreateForTheSameClarificationId() {
        store.create(clarification("c-1", "user-1"));

        assertThat(store.create(clarification("c-1", "user-1")))
                .isEqualTo(TaskClarificationStore.CreateOutcome.ALREADY_EXISTS);
    }

    @Test
    void shouldNotReplaceAnExistingSessionPointerWithAnotherInitialClarification() {
        store.create(clarification("c-1", "user-1"));

        assertThat(store.create(clarification("c-2", "user-1")))
                .isEqualTo(TaskClarificationStore.CreateOutcome.ALREADY_EXISTS);
        assertThat(store.findCurrent(sessionId).clarificationId()).isEqualTo("c-1");
        assertThat(store.findById(sessionId, "c-2")).isNull();
    }

    @Test
    void shouldDiscoverTheCurrentClarificationFromTheSessionPointerAlone() {
        store.create(clarification("c-1", "user-1"));

        PendingTaskClarification found = store.findCurrent(sessionId);

        // A reply carrying no metadata must still find its clarification.
        assertThat(found).isNotNull();
        assertThat(found.clarificationId()).isEqualTo("c-1");
    }

    @Test
    void shouldRepairADanglingPointerWhosePrimaryHashIsGone() {
        store.create(clarification("c-1", "user-1"));
        redis.delete(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:id:c-1");

        assertThat(store.findCurrent(sessionId)).isNull();
        // The repair must remove the pointer, not merely return null for it.
        assertThat(redis.hasKey(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current"))
                .isFalse();
    }

    @Test
    void shouldRepairADanglingPointerFromTheResolvePathToo() {
        store.create(clarification("c-1", "user-1"));
        redis.delete(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:id:c-1");

        TaskClarificationStore.ResolveResult result =
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        assertThat(result.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.NOT_FOUND);
        assertThat(redis.hasKey(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current"))
                .isFalse();
    }

    @Test
    void shouldLetExactlyOneOfTwoConcurrentConsumersWinTheTransition() throws Exception {
        store.create(clarification("c-1", "user-1"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<TaskClarificationStore.ResolveOutcome> attempt = () -> {
            start.await(5, TimeUnit.SECONDS);
            return store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1").outcome();
        };
        try {
            Future<TaskClarificationStore.ResolveOutcome> first = pool.submit(attempt);
            Future<TaskClarificationStore.ResolveOutcome> second = pool.submit(attempt);
            start.countDown();
            List<TaskClarificationStore.ResolveOutcome> outcomes =
                    List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));

            // Exactly one dispatch identity may be formed, no matter how the two race.
            assertThat(outcomes).containsExactlyInAnyOrder(
                    TaskClarificationStore.ResolveOutcome.RESOLVED,
                    TaskClarificationStore.ResolveOutcome.ALREADY_RESOLVED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldReportAlreadyResolvedWhenTheSameReplyIsSubmittedTwice() {
        store.create(clarification("c-1", "user-1"));
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        TaskClarificationStore.ResolveResult repeat =
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        assertThat(repeat.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.ALREADY_RESOLVED);
        // The winning dispatch identity is unchanged, so a retry cannot create a second dispatch.
        assertThat(store.dispatchKeyOf(sessionId, "c-1")).isEqualTo("dispatch-1");
    }

    @Test
    void shouldNotLetADifferentReplyOverwriteTheWinningDispatchIdentity() {
        store.create(clarification("c-1", "user-1"));
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        TaskClarificationStore.ResolveResult other =
                store.resolve(sessionId, "c-1", "user-1", null, "reply-2", "dispatch-2");

        assertThat(other.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.ALREADY_RESOLVED);
        assertThat(store.dispatchKeyOf(sessionId, "c-1")).isEqualTo("dispatch-1");
    }

    @Test
    void shouldRejectAReplyFromADifferentUser() {
        store.create(clarification("c-1", "user-1"));

        TaskClarificationStore.ResolveResult result =
                store.resolve(sessionId, "c-1", "intruder", null, "reply-1", "dispatch-1");

        assertThat(result.outcome())
                .isEqualTo(TaskClarificationStore.ResolveOutcome.IDENTITY_MISMATCH);
        assertThat(store.stateOf(sessionId, "c-1")).isEqualTo(TaskClarificationState.PENDING);
        assertThat(store.findCurrent(sessionId)).isNotNull();
    }

    @Test
    void shouldRejectResolutionAfterTheSessionPointerMoved() {
        store.create(clarification("c-1", "user-1"));
        redis.opsForValue().set(
                RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current", "c-other");

        TaskClarificationStore.ResolveResult result =
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        assertThat(result.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.POINTER_MOVED);
        assertThat(store.stateOf(sessionId, "c-1")).isEqualTo(TaskClarificationState.PENDING);
    }

    @Test
    void shouldNotOverwriteAnExistingFollowUpPrimary() {
        store.create(clarification("c-1", "user-1"));
        PendingTaskClarification followUp = clarification("c-2", "user-1");
        String followUpKey = RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:id:c-2";
        redis.opsForHash().put(followUpKey, RedisTaskClarificationStore.FIELD_STATE, "PENDING");

        TaskClarificationStore.ResolveResult result =
                store.resolve(sessionId, "c-1", "user-1", followUp, "reply-1", "dispatch-1");

        assertThat(result.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.FOLLOW_UP_EXISTS);
        assertThat(store.stateOf(sessionId, "c-1")).isEqualTo(TaskClarificationState.PENDING);
    }

    @Test
    void shouldTreatALogicallyExpiredClarificationAsExpiredRatherThanResolvable() {
        PendingTaskClarification expired = new PendingTaskClarification(
                "c-1", sessionId, "user-1", TaskClarificationState.PENDING, plan(), "T1", null,
                List.of(), List.of(), 0, Instant.now().minusSeconds(60), "why", List.of(), null, null);
        // Write the expired payload directly so Redis TTL has not yet evicted the key.
        store.create(expired);
        redis.opsForHash().put(
                RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:id:c-1",
                RedisTaskClarificationStore.FIELD_PAYLOAD, payloadOf(expired));
        redis.opsForHash().put(
                RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:id:c-1",
                RedisTaskClarificationStore.FIELD_EXPIRES_AT,
                String.valueOf(Instant.now().minusSeconds(60).getEpochSecond()));

        TaskClarificationStore.ResolveResult result =
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        assertThat(result.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.EXPIRED);
        assertThat(store.stateOf(sessionId, "c-1")).isNull();
        assertThat(store.findCurrent(sessionId)).isNull();
    }

    @Test
    void shouldKeepTheRecoveryPointerWhenTheProcessDiesBetweenCasAndOutbox() {
        store.create(clarification("c-1", "user-1"));

                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        // Simulated crash before the outbox insert: the pointer must still designate the resolved
        // clarification so a metadata-free retry can rediscover and complete the same dispatch.
        assertThat(redis.opsForValue().get(
                RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current"))
                .isEqualTo("c-1");
        assertThat(store.dispatchKeyOf(sessionId, "c-1")).isEqualTo("dispatch-1");
    }

    @Test
    void shouldPersistTheMergedPlanForCrashRecoveryWithoutReinterpretingTheReply() {
        store.create(clarification("c-1", "user-1"));
        TurnTaskPlan merged = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(new TurnTask(
                "T1", "resolved objective", TaskOperation.QA, null, null, List.of(), null, List.of())));

        store.resolve(sessionId, "c-1", "user-1", merged, null,
                "reply-stable", "dispatch-stable");

        PendingTaskClarification recovered = store.findCurrent(sessionId);
        assertThat(recovered.state()).isEqualTo(TaskClarificationState.RESOLVED);
        assertThat(recovered.plan().tasks().get(0).objective()).isEqualTo("resolved objective");
        assertThat(recovered.dispatchKey()).isEqualTo("dispatch-stable");
        assertThat(recovered.resolvedReplyIdentity()).isEqualTo("reply-stable");
        assertThat(recovered.attemptCount()).isEqualTo(1);
    }

    @Test
    void shouldFinalizeThePointerOnlyAfterTheOutboxInsertSucceeded() {
        store.create(clarification("c-1", "user-1"));
                store.resolve(sessionId, "c-1", "user-1", null, "reply-1", "dispatch-1");

        assertThat(store.finalizeDispatch(sessionId, "c-1"))
                .isEqualTo(TaskClarificationStore.FinalizeOutcome.FINALIZED);
        assertThat(redis.hasKey(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current"))
                .isFalse();
        // A second finalize must not delete a pointer that has since moved on.
        assertThat(store.finalizeDispatch(sessionId, "c-1"))
                .isEqualTo(TaskClarificationStore.FinalizeOutcome.POINTER_ALREADY_MOVED);
    }

    @Test
    void shouldSwitchAtomicallyToAFollowUpSoAThirdReplyNeverSeesAGap() {
        store.create(clarification("c-1", "user-1"));
        PendingTaskClarification followUp = clarification("c-2", "user-1");

        TaskClarificationStore.ResolveResult first =
                store.resolve(sessionId, "c-1", "user-1", followUp, "reply-1", "dispatch-1");
        assertThat(first.outcome()).isEqualTo(TaskClarificationStore.ResolveOutcome.RESOLVED);

        // The boundary the plan cares about: the old state is RESOLVED and the follow-up is already
        // discoverable. A third reply can only observe a fully-old or fully-new state.
        assertThat(store.stateOf(sessionId, "c-1")).isEqualTo(TaskClarificationState.RESOLVED);
        assertThat(store.stateOf(sessionId, "c-2")).isEqualTo(TaskClarificationState.PENDING);

        PendingTaskClarification current = store.findCurrent(sessionId);
        assertThat(current).isNotNull();
        assertThat(current.clarificationId()).isEqualTo("c-2");

        // The old clarification is no longer current, so it is rejected before its state can be
        // treated as a retry; the third reply resolves only the follow-up.
        assertThat(store.resolve(sessionId, "c-1", "user-1", null, "reply-x", "dispatch-x").outcome())
                .isEqualTo(TaskClarificationStore.ResolveOutcome.POINTER_MOVED);
        assertThat(store.resolve(sessionId, "c-2", "user-1", null, "reply-2", "dispatch-2").outcome())
                .isEqualTo(TaskClarificationStore.ResolveOutcome.RESOLVED);
    }

    @Test
    void shouldDiscardBothKeysWhenTheClarificationIsAbandoned() {
        store.create(clarification("c-1", "user-1"));

        store.discard(sessionId, "c-1");

        assertThat(store.findById(sessionId, "c-1")).isNull();
        assertThat(redis.hasKey(RedisTaskClarificationStore.KEY_PREFIX + "{" + sessionId + "}:current"))
                .isFalse();
    }

    @Test
    void shouldDiscardWhateverThePointerDesignatesWhenOnlyTheSessionIsKnown() {
        store.create(clarification("c-1", "user-1"));

        store.discardCurrent(sessionId);

        assertThat(store.findById(sessionId, "c-1")).isNull();
        assertThat(store.findCurrent(sessionId)).isNull();
    }

    private PendingTaskClarification clarification(String clarificationId, String userId) {
        return new PendingTaskClarification(
                clarificationId, sessionId, userId, TaskClarificationState.PENDING, plan(),
                "T1", null,
                List.of(new ClarificationChoice("c1", "Option 1", "node-a"),
                        new ClarificationChoice("c2", "Option 2", "node-b")),
                List.of(), 0, null, "which one?", List.of(), null, null);
    }

    private TurnTaskPlan plan() {
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(new TurnTask(
                "T1", "do the thing", TaskOperation.QA, null, null, List.of(), null, List.of())));
    }

    private String payloadOf(PendingTaskClarification pending) {
        try {
            return objectMapper.writeValueAsString(pending);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
