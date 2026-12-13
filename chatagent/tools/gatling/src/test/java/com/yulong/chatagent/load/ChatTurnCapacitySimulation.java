package com.yulong.chatagent.load;

import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.ScenarioBuilder;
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
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

/**
 * Synthetic application-capacity workload using the capacity-test profile.
 * Formal execution remains gated by {@code run-capacity-matrix.ps1}; PHASE-03
 * establishes only the workload owner and lifecycle accounting contract.
 */
public class ChatTurnCapacitySimulation extends Simulation {

    private static final int AWAIT_SECONDS =
            ChatAgentLoadDsl.intProp("e2eAwaitSeconds", "CHATAGENT_E2E_AWAIT_SECONDS", 30);

    /** Single synthetic QA question: non-numbered, tool-free and identical for every virtual user. */
    private static final String FIXED_QA_PROMPT = "年假可以结转到下一年吗";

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
            .exec(session -> TurnOutcomeRecorder.submitted(
                    ChatAgentLoadDsl.prepareChatMessage(session.set("content", FIXED_QA_PROMPT))))
            .exec(http("Create capacity chat message")
                    .post("/api/chat-messages").requestTimeout(Duration.ofSeconds(AWAIT_SECONDS))
                    .header("Authorization", "Bearer #{accessToken}")
                    .body(StringBody("#{messageBody}"))
                    .check(status().is(200))
                    .check(jsonPath("$.code").is("200"))
                    .check(jsonPath("$.data.turnId").isEL("#{turnId}")))
            .doIf(session -> session.isFailed()).then(
                    exec(session -> {
                        TurnOutcomeRecorder.terminalFailed();
                        return session;
                    }),
                    closeSse())
            .exitHereIfFailed()
            .exec(session -> session.set("httpMs", System.currentTimeMillis() - session.getLong(ChatAgentLoadDsl.TURN_START_MS)))
            .exec(waitOnSseForTurnDone(AWAIT_SECONDS))
            .exec(ChatTurnCapacitySimulation::settleTurn)
            .exec(closeSse());

    private static io.gatling.javaapi.core.Session settleTurn(io.gatling.javaapi.core.Session session) {
        String outcome = session.getString(ChatAgentLoadDsl.SSE_OUTCOME);
        if (!ChatAgentLoadDsl.SUCCESS.equals(outcome)) {
            if (ChatAgentLoadDsl.TIMEOUT.equals(outcome)) {
                TurnOutcomeRecorder.timedOut();
            } else {
                // BUFFER_LIMIT, BAD_FRAME, unattributed or non-success terminals invalidate the turn.
                TurnOutcomeRecorder.terminalFailed();
            }
            return session;
        }
        return TurnOutcomeRecorder.successful(
                session, Duration.ofMillis(session.getLong(ChatAgentLoadDsl.DONE_MS)).toNanos());
    }

    private final ScenarioBuilder workload = scenario("Chat turn capacity")
            .exec(registerUniqueUser())
            .exec(oneTurn);

    {
        TurnOutcomeRecorder.reset();
        setUp(workload.injectClosed(
                        constantConcurrentUsers(CONCURRENT_USERS)
                                .during(Duration.ofSeconds(HOLD_SECONDS))))
                .protocols(httpProtocol);
    }

    @Override
    public void after() {
        TurnOutcomeRecorder.interruptOutstanding();
        TurnOutcomeRecorder.Snapshot snapshot = TurnOutcomeRecorder.snapshot(0L);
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
