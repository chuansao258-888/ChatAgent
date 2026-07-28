package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Redis-backed clarification state.
 *
 * <p>The primary key is a hash whose {@code state} and {@code userId} are first-class fields, not
 * substrings of the serialized payload. The CAS therefore compares exact field values and stays
 * correct regardless of how the payload is serialized.</p>
 *
 * <p>Both keys carry the same {@code {sessionId}} hash tag so the primary hash and the session
 * pointer always land in one slot; resolve, follow-up creation and pointer switch are consequently
 * one atomic script rather than a read-modify-write race.</p>
 *
 * <p>Every script returns an explicit numeric code. A Redis mutation count is never used as a
 * success signal: {@code HSET} returns the number of *new* fields, so updating an existing field
 * returns 0 even though it succeeded — the same trap {@code PK-016} records for {@code ZADD XX}.</p>
 */
@Component
public class RedisTaskClarificationStore implements TaskClarificationStore {

    static final String KEY_PREFIX = "chatagent:task-clarification:";
    static final String FIELD_STATE = "state";
    static final String FIELD_USER_ID = "userId";
    static final String FIELD_PAYLOAD = "payload";
    static final String FIELD_DISPATCH_KEY = "dispatchKey";
    static final String FIELD_EXPIRES_AT = "expiresAtEpochSecond";

    // Explicit Lua return codes. Never inferred from a mutation count.
    private static final long CODE_OK = 1;
    private static final long CODE_NOT_FOUND = -1;
    private static final long CODE_ALREADY_RESOLVED = -2;
    private static final long CODE_IDENTITY_MISMATCH = -3;
    private static final long CODE_EXPIRED = -4;
    private static final long CODE_ALREADY_EXISTS = -5;
    private static final long CODE_POINTER_MOVED = -6;
    private static final long CODE_FOLLOW_UP_EXISTS = -7;

    static final DefaultRedisScript<Long> CREATE_SCRIPT;
    static final DefaultRedisScript<Long> RESOLVE_SCRIPT;
    static final DefaultRedisScript<Long> FINALIZE_SCRIPT;
    static final DefaultRedisScript<Long> DISCARD_SCRIPT;

    static {
        // KEYS[1] primary hash, KEYS[2] session pointer.
        // ARGV: 1 userId, 2 payload, 3 clarificationId, 4 ttlSeconds, 5 expiresAtEpochSecond.
        CREATE_SCRIPT = new DefaultRedisScript<>();
        CREATE_SCRIPT.setScriptText("""
                local primary = KEYS[1]
                local pointer = KEYS[2]
                local userId = ARGV[1]
                local payload = ARGV[2]
                local clarificationId = ARGV[3]
                local ttl = tonumber(ARGV[4])

                if redis.call('exists', primary) == 1 then
                    return -5
                end
                if redis.call('exists', pointer) == 1 then
                    return -5
                end
                redis.call('hset', primary, 'state', 'PENDING', 'userId', userId,
                           'payload', payload, 'expiresAtEpochSecond', ARGV[5])
                redis.call('expire', primary, ttl)
                redis.call('set', pointer, clarificationId, 'EX', ttl)
                return 1
                """);
        CREATE_SCRIPT.setResultType(Long.class);

        // KEYS[1] primary hash, KEYS[2] session pointer, KEYS[3] follow-up primary hash.
        // ARGV: 1 clarificationId, 2 userId, 3 resolvedPayload, 4 dispatchKey,
        //       5 followUpId ('' when none), 6 followUpPayload, 7 followUpUserId, 8 ttlSeconds,
        //       9 followUpExpiresAtEpochSecond.
        //
        // Resolve, follow-up creation and pointer switch are one atomic step, so a third reply can
        // only observe a fully-old or fully-new state — never "old resolved but new undiscoverable".
        RESOLVE_SCRIPT = new DefaultRedisScript<>();
        RESOLVE_SCRIPT.setScriptText("""
                local primary = KEYS[1]
                local pointer = KEYS[2]
                local followUpKey = KEYS[3]
                local clarificationId = ARGV[1]
                local userId = ARGV[2]
                local resolvedPayload = ARGV[3]
                local dispatchKey = ARGV[4]
                local followUpId = ARGV[5]
                local followUpPayload = ARGV[6]
                local followUpUserId = ARGV[7]
                local ttl = tonumber(ARGV[8])

                if redis.call('exists', primary) == 0 then
                    -- Dangling pointer: the primary expired but the pointer survived. Repair it so
                    -- discovery cannot keep returning a clarification that no longer exists.
                    if redis.call('get', pointer) == clarificationId then
                        redis.call('del', pointer)
                    end
                    return -1
                end

                if redis.call('get', pointer) ~= clarificationId then
                    return -6
                end

                local state = redis.call('hget', primary, 'state')
                if state == 'RESOLVED' then
                    return -2
                end
                if state ~= 'PENDING' then
                    return -1
                end
                if redis.call('hget', primary, 'userId') ~= userId then
                    return -3
                end
                local expiresAt = tonumber(redis.call('hget', primary, 'expiresAtEpochSecond') or '0')
                local now = tonumber(redis.call('time')[1])
                if expiresAt > 0 and expiresAt <= now then
                    redis.call('del', primary)
                    if redis.call('get', pointer) == clarificationId then
                        redis.call('del', pointer)
                    end
                    return -4
                end
                if followUpId ~= '' and redis.call('exists', followUpKey) == 1 then
                    return -7
                end

                redis.call('hset', primary, 'state', 'RESOLVED',
                           'payload', resolvedPayload, 'dispatchKey', dispatchKey)
                redis.call('expire', primary, ttl)
                if followUpId ~= '' then
                    redis.call('hset', followUpKey, 'state', 'PENDING',
                               'userId', followUpUserId, 'payload', followUpPayload,
                               'expiresAtEpochSecond', ARGV[9])
                    redis.call('expire', followUpKey, ttl)
                    redis.call('set', pointer, followUpId, 'EX', ttl)
                else
                    -- Hold the pointer on the resolved clarification until the outbox insert
                    -- succeeds; finalizeDispatch closes that recovery window.
                    redis.call('set', pointer, clarificationId, 'EX', ttl)
                end
                return 1
                """);
        RESOLVE_SCRIPT.setResultType(Long.class);

        // KEYS[1] session pointer. ARGV[1] clarificationId.
        FINALIZE_SCRIPT = new DefaultRedisScript<>();
        FINALIZE_SCRIPT.setScriptText("""
                local pointer = KEYS[1]
                if redis.call('get', pointer) == ARGV[1] then
                    redis.call('del', pointer)
                    return 1
                end
                return -6
                """);
        FINALIZE_SCRIPT.setResultType(Long.class);

        // KEYS[1] primary hash, KEYS[2] session pointer. ARGV[1] clarificationId.
        // Abandonment (cancel / none-of-these / topic switch): both keys go together so no
        // orphaned primary or pointer survives.
        DISCARD_SCRIPT = new DefaultRedisScript<>();
        DISCARD_SCRIPT.setScriptText("""
                local primary = KEYS[1]
                local pointer = KEYS[2]
                redis.call('del', primary)
                if redis.call('get', pointer) == ARGV[1] then
                    redis.call('del', pointer)
                end
                return 1
                """);
        DISCARD_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration ttl;

    public RedisTaskClarificationStore(StringRedisTemplate redis,
                                       ObjectMapper objectMapper,
                                       @Value("${chatagent.intent.pending-ttl-minutes:5}") long ttlMinutes) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ttl = Duration.ofMinutes(Math.max(ttlMinutes, 1));
    }

    @Override
    public CreateOutcome create(PendingTaskClarification pending) {
        PendingTaskClarification stored = withExpiry(pending);
        Long code = redis.execute(
                CREATE_SCRIPT,
                List.of(primaryKey(pending.sessionId(), pending.clarificationId()),
                        pointerKey(pending.sessionId())),
                nullSafe(pending.userId()),
                serialize(stored),
                pending.clarificationId(),
                String.valueOf(ttl.toSeconds()),
                String.valueOf(stored.expiresAt().getEpochSecond()));
        return code != null && code == CODE_OK ? CreateOutcome.CREATED : CreateOutcome.ALREADY_EXISTS;
    }

    @Override
    public PendingTaskClarification findById(String sessionId, String clarificationId) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(clarificationId)) {
            return null;
        }
        Object payload = redis.opsForHash()
                .get(primaryKey(sessionId, clarificationId), FIELD_PAYLOAD);
        return read(payload == null ? null : payload.toString());
    }

    @Override
    public PendingTaskClarification findCurrent(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return null;
        }
        String clarificationId = redis.opsForValue().get(pointerKey(sessionId));
        if (!StringUtils.hasText(clarificationId)) {
            return null;
        }
        PendingTaskClarification pending = findById(sessionId, clarificationId);
        if (pending == null) {
            // Compare-and-delete: do not erase a pointer that moved after the read above.
            redis.execute(FINALIZE_SCRIPT, List.of(pointerKey(sessionId)), clarificationId);
        }
        return pending;
    }

    @Override
    public ResolveResult resolve(String sessionId,
                                 String clarificationId,
                                 String userId,
                                 TurnTaskPlan resolvedPlan,
                                 PendingTaskClarification followUp,
                                 String resolvedReplyIdentity,
                                 String dispatchKey) {
        PendingTaskClarification current = readIgnoringExpiry(
                redis.opsForHash().get(primaryKey(sessionId, clarificationId), FIELD_PAYLOAD));
        PendingTaskClarification resolved = current == null ? null : new PendingTaskClarification(
                current.clarificationId(), current.sessionId(), current.userId(),
                TaskClarificationState.RESOLVED,
                resolvedPlan == null ? current.plan() : resolvedPlan,
                current.currentTaskId(),
                current.currentEvidenceRequestId(), current.choices(), current.missingDimensions(),
                current.attemptCount() + 1, current.expiresAt(), current.originalInput(),
                current.confirmedAnswers(), dispatchKey, resolvedReplyIdentity);

        PendingTaskClarification storedFollowUp = followUp == null ? null : withExpiry(followUp);
        String followUpId = storedFollowUp == null ? "" : storedFollowUp.clarificationId();
        Long code = redis.execute(
                RESOLVE_SCRIPT,
                List.of(primaryKey(sessionId, clarificationId),
                        pointerKey(sessionId),
                        primaryKey(sessionId, followUpId.isEmpty() ? clarificationId : followUpId)),
                clarificationId,
                nullSafe(userId),
                resolved == null ? "" : serialize(resolved),
                nullSafe(dispatchKey),
                followUpId,
                storedFollowUp == null ? "" : serialize(storedFollowUp),
                storedFollowUp == null ? "" : nullSafe(storedFollowUp.userId()),
                String.valueOf(ttl.toSeconds()),
                storedFollowUp == null ? "" : String.valueOf(storedFollowUp.expiresAt().getEpochSecond()));

        if (code == null || code == CODE_NOT_FOUND) {
            return ResolveResult.of(ResolveOutcome.NOT_FOUND);
        }
        if (code == CODE_ALREADY_RESOLVED) {
            return ResolveResult.of(ResolveOutcome.ALREADY_RESOLVED);
        }
        if (code == CODE_IDENTITY_MISMATCH) {
            return ResolveResult.of(ResolveOutcome.IDENTITY_MISMATCH);
        }
        if (code == CODE_EXPIRED) {
            return ResolveResult.of(ResolveOutcome.EXPIRED);
        }
        if (code == CODE_POINTER_MOVED) {
            return ResolveResult.of(ResolveOutcome.POINTER_MOVED);
        }
        if (code == CODE_FOLLOW_UP_EXISTS) {
            return ResolveResult.of(ResolveOutcome.FOLLOW_UP_EXISTS);
        }
        if (code == CODE_OK) {
            return new ResolveResult(ResolveOutcome.RESOLVED, resolved, dispatchKey);
        }
        return ResolveResult.of(ResolveOutcome.NOT_FOUND);
    }

    @Override
    public FinalizeOutcome finalizeDispatch(String sessionId, String clarificationId) {
        Long code = redis.execute(
                FINALIZE_SCRIPT, List.of(pointerKey(sessionId)), nullSafe(clarificationId));
        return code != null && code == CODE_OK
                ? FinalizeOutcome.FINALIZED : FinalizeOutcome.POINTER_ALREADY_MOVED;
    }

    @Override
    public void discard(String sessionId, String clarificationId) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(clarificationId)) {
            return;
        }
        redis.execute(
                DISCARD_SCRIPT,
                List.of(primaryKey(sessionId, clarificationId), pointerKey(sessionId)),
                clarificationId);
    }

    @Override
    public void discardCurrent(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        String clarificationId = redis.opsForValue().get(pointerKey(sessionId));
        if (StringUtils.hasText(clarificationId)) {
            discard(sessionId, clarificationId);
            return;
        }
        redis.delete(pointerKey(sessionId));
    }

    /** Reads the stored state field directly; used by tests and recovery diagnostics. */
    TaskClarificationState stateOf(String sessionId, String clarificationId) {
        Object state = redis.opsForHash().get(primaryKey(sessionId, clarificationId), FIELD_STATE);
        return state == null ? null : TaskClarificationState.valueOf(state.toString());
    }

    /** Reads the dispatch key that the winning reply owns, or null when unresolved. */
    String dispatchKeyOf(String sessionId, String clarificationId) {
        Object key = redis.opsForHash().get(primaryKey(sessionId, clarificationId), FIELD_DISPATCH_KEY);
        return key == null || key.toString().isEmpty() ? null : key.toString();
    }

    private PendingTaskClarification withExpiry(PendingTaskClarification pending) {
        return new PendingTaskClarification(
                pending.clarificationId(), pending.sessionId(), pending.userId(),
                pending.state(), pending.plan(), pending.currentTaskId(),
                pending.currentEvidenceRequestId(), pending.choices(), pending.missingDimensions(),
                pending.attemptCount(), Instant.now().plus(ttl), pending.originalInput(),
                pending.confirmedAnswers(), pending.dispatchKey(), pending.resolvedReplyIdentity());
    }

    /** Read path: a logically expired record is reported as absent. */
    private PendingTaskClarification read(String payload) {
        PendingTaskClarification pending = readIgnoringExpiry(payload);
        if (pending == null || pending.expiresAt() == null) {
            return pending;
        }
        return pending.expiresAt().isBefore(Instant.now()) ? null : pending;
    }

    /** Transition path: expiry must stay observable so it can be reported as {@code EXPIRED}. */
    private PendingTaskClarification readIgnoringExpiry(Object payload) {
        return readIgnoringExpiry(payload == null ? null : payload.toString());
    }

    private PendingTaskClarification readIgnoringExpiry(String payload) {
        if (!StringUtils.hasText(payload)) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, PendingTaskClarification.class);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private String serialize(PendingTaskClarification pending) {
        try {
            return objectMapper.writeValueAsString(pending);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize pending task clarification", exception);
        }
    }

    private String nullSafe(String value) {
        return value == null ? "" : value;
    }

    /** Hash-tagged so the primary hash and the session pointer share one slot. */
    private String primaryKey(String sessionId, String clarificationId) {
        return KEY_PREFIX + "{" + sessionId + "}:id:" + clarificationId;
    }

    private String pointerKey(String sessionId) {
        return KEY_PREFIX + "{" + sessionId + "}:current";
    }
}
