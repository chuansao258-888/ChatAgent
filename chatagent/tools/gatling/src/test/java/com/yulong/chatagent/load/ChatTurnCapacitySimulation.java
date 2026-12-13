package com.yulong.chatagent.load;

import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static com.yulong.chatagent.load.ChatAgentLoadDsl.BASE_URL;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.CONCURRENT_USERS;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.HOLD_SECONDS;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.closeSse;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.createChatSession;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.openSseForSession;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.prepareChatMessage;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.registerUniqueUser;
import static com.yulong.chatagent.load.ChatAgentLoadDsl.waitOnSseForTurnDone;
import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.atOnceUsers;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

/** One isolated turn per injected user. The closed injection owns the measurement window. */
public class ChatTurnCapacitySimulation extends Simulation {

    private static final int AWAIT_SECONDS =
            ChatAgentLoadDsl.intProp("e2eAwaitSeconds", "CHATAGENT_E2E_AWAIT_SECONDS", 30);

    /** Single synthetic QA question: non-numbered, tool-free and identical for every virtual user. */
    private static final String FIXED_QA_PROMPT = "年假可以结转到下一年吗";
    private static final boolean SMOKE = Boolean.getBoolean("capacitySmoke");
    private final CapacityLedger ledger = createLedger();

    private static CapacityLedger createLedger() {
        String directory = System.getProperty("capacityEvidenceDir");
        if (directory == null) {
            return null;
        }
        return new CapacityLedger(Path.of(directory),
                System.getProperty("capacityRunId", ChatAgentLoadDsl.USER_PREFIX), SMOKE ? 1 : HOLD_SECONDS);
    }

    private final HttpProtocolBuilder httpProtocol = http
            .baseUrl(BASE_URL)
            .acceptHeader("application/json")
            .contentTypeHeader("application/json")
            .userAgentHeader("ChatAgent-Gatling/1.0")
            .sseUnmatchedInboundMessageBufferSize(ChatAgentLoadDsl.SSE_UNMATCHED_BUFFER_LIMIT)
            .disableCaching();

    private final ChainBuilder oneTurn = exec(createChatSession("capacity-turn"))
            .exec(openSseForSession())
            .exitHereIfFailed()
            .exec(this::submit)
            .exec(http("Create capacity chat message")
                    .post("/api/chat-messages").requestTimeout(Duration.ofSeconds(AWAIT_SECONDS))
                    .header("Authorization", "Bearer #{accessToken}")
                    .body(StringBody("#{messageBody}"))
                    .check(status().is(200))
                    .check(jsonPath("$.code").is("200"))
                    .check(jsonPath("$.data.turnId").isEL("#{turnId}")))
            .exec(this::recordHttp)
            .doIf(session -> !session.isFailed()).then(waitOnSseForTurnDone(AWAIT_SECONDS))
            .exec(this::settleTurn)
            .exec(closeSse())
            .exec(session -> {
                if (ledger != null) {
                    ledger.leave(System.currentTimeMillis());
                }
                return session;
            });

    private Session submit(Session session) {
        Session ready = prepareChatMessage(session.set("content", FIXED_QA_PROMPT));
        if (ledger != null) {
            ledger.submit(ready.getString("sessionId"), ready.getString(ChatAgentLoadDsl.TURN_ID),
                    ready.getString("username"), ready.getLong(ChatAgentLoadDsl.TURN_START_MS));
        }
        return TurnOutcomeRecorder.submitted(ready);
    }

    private Session recordHttp(Session session) {
        long elapsed = System.currentTimeMillis() - session.getLong(ChatAgentLoadDsl.TURN_START_MS);
        if (ledger != null) {
            ledger.http(session.getString(ChatAgentLoadDsl.TURN_ID), elapsed, !session.isFailed());
        }
        return session.set("httpMs", elapsed);
    }

    private Session settleTurn(Session session) {
        boolean observed = session.contains(ChatAgentLoadDsl.SSE_OUTCOME);
        String sse = observed ? session.getString(ChatAgentLoadDsl.SSE_OUTCOME) : "NOT_OBSERVED";
        long first = observed ? session.getLong(ChatAgentLoadDsl.FIRST_TEXT_MS) : -1;
        long done = observed ? session.getLong(ChatAgentLoadDsl.DONE_MS) : -1;
        String outcome;
        if (ChatAgentLoadDsl.SUCCESS.equals(sse) && !session.isFailed()) {
            outcome = "successful";
            TurnOutcomeRecorder.successful(session, Duration.ofMillis(done).toNanos());
        } else if (ChatAgentLoadDsl.TIMEOUT.equals(sse)
                || (!observed && session.getLong("httpMs") >= AWAIT_SECONDS * 1000L)) {
            outcome = "timedOut";
            TurnOutcomeRecorder.timedOut();
        } else {
            outcome = "terminalFailed";
            TurnOutcomeRecorder.terminalFailed();
        }
        if (ledger != null) {
            ledger.settle(session.getString(ChatAgentLoadDsl.TURN_ID), outcome, sse, first, done);
        }
        return session;
    }

    private final ScenarioBuilder workload = scenario("Chat turn capacity")
            .exec(session -> {
                if (ledger != null) {
                    ledger.enter(System.currentTimeMillis());
                }
                return session;
            })
            .exec(registerUniqueUser())
            .exec(oneTurn);

    {
        TurnOutcomeRecorder.reset();
        if (SMOKE) {
            setUp(workload.injectOpen(atOnceUsers(1))).protocols(httpProtocol);
        } else {
            setUp(workload.injectClosed(constantConcurrentUsers(CONCURRENT_USERS)
                    .during(Duration.ofSeconds(HOLD_SECONDS)))).protocols(httpProtocol);
        }
    }

    @Override
    public void after() {
        TurnOutcomeRecorder.interruptOutstanding();
        TurnOutcomeRecorder.Snapshot snapshot = TurnOutcomeRecorder.snapshot(0L);
        if (ledger != null) {
            try {
                ledger.write();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to write capacity ledger", e);
            }
        }
        writeOutcome(snapshot);
        writeSamples(TurnOutcomeRecorder.successfulDurationsNanos());
        if (!snapshot.reconciled() || snapshot.invalidSuccessAfterFailedCheck() != 0L) {
            throw new IllegalStateException("Turn outcomes failed reconciliation.");
        }
    }

    private static void writeOutcome(TurnOutcomeRecorder.Snapshot snapshot) {
        Path path = evidencePath("CHATAGENT_TURN_OUTCOME_PATH", "turn-outcomes.json");
        String json = """
                {"schemaVersion":1,"submitted":%d,"successful":%d,"terminalFailed":%d,"timedOut":%d,"interrupted":%d,"finalInFlight":%d,"invalidSuccessAfterFailedCheck":%d,"reconciled":%s}
                """.formatted(
                snapshot.submitted(), snapshot.successful(), snapshot.terminalFailed(),
                snapshot.timedOut(), snapshot.interrupted(), snapshot.finalInFlight(),
                snapshot.invalidSuccessAfterFailedCheck(), snapshot.reconciled());
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, json);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write turn outcome evidence", e);
        }
    }

    private static void writeSamples(List<Long> durationNanos) {
        Path path = evidencePath("CHATAGENT_TURN_SAMPLES_PATH", "turn-samples.json");
        String samples = durationNanos.stream()
                .map(nanos -> Long.toString(Duration.ofNanos(nanos).toMillis()))
                .reduce((left, right) -> left + "," + right)
                .orElse("");
        String json = "{\"schemaVersion\":1,\"unit\":\"ms\",\"samples\":[" + samples + "]}\n";
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, json);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write turn sample evidence", e);
        }
    }

    private static Path evidencePath(String environmentName, String defaultFileName) {
        String configured = System.getenv(environmentName);
        return configured == null || configured.isBlank()
                ? Path.of("tools", "gatling", "target", "gatling", defaultFileName)
                : Path.of(configured);
    }
}
