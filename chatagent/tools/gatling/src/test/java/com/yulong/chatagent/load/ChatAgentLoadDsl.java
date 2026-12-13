package com.yulong.chatagent.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.http.HttpDsl.status;
import static io.gatling.javaapi.http.HttpDsl.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.gatling.http.action.sse.SseInboundMessage;
import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.Session;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

final class ChatAgentLoadDsl {

    /** Unmatched inbound SSE frames Gatling buffers per connection. */
    static final int SSE_UNMATCHED_BUFFER_LIMIT = 256;

    static final String SSE_OUTCOME = "sseOutcome";
    static final String SSE_FRAMES = "sseFrames";
    static final String FIRST_TEXT_MS = "firstTextMs";
    static final String DONE_MS = "doneMs";
    static final String TURN_START_NANOS = "turnStartNanos";
    static final String TURN_START_MS = "turnStartMs";
    static final String TURN_ID = "turnId";

    static final String SUCCESS = "SUCCESS";
    static final String TIMEOUT = "TIMEOUT";
    static final String BUFFER_LIMIT = "BUFFER_LIMIT";

    private static final ObjectMapper SSE_JSON = new ObjectMapper();
    private static final Duration SSE_DRAIN_PAUSE = Duration.ofMillis(20);

    static final String BASE_URL = prop("baseUrl", "CHATAGENT_BASE_URL", "http://localhost:8080");
    static final String USER_PREFIX = prop("userPrefix", "CHATAGENT_LOAD_USER_PREFIX", "load-user");
    static final String PASSWORD = prop("password", "CHATAGENT_LOAD_PASSWORD", "LoadTest@123456");
    static final int CONCURRENT_USERS = intProp("concurrentUsers", "CHATAGENT_LOAD_CONCURRENT_USERS", 200);
    static final int HOLD_SECONDS = intProp("holdSeconds", "CHATAGENT_LOAD_HOLD_SECONDS", 300);

    private ChatAgentLoadDsl() {
    }

    static ChainBuilder registerUniqueUser() {
        return exec(ChatAgentLoadDsl::seedUserCredentials)
                .exec(http("Auth register")
                        .post("/api/auth/register")
                        .body(StringBody("#{authBody}"))
                        .check(status().is(200))
                        .check(jsonPath("$.code").is("200"))
                        .check(jsonPath("$.data.accessToken").saveAs("accessToken")))
                .exitHereIfFailed();
    }

    static ChainBuilder createChatSession(String titlePrefix) {
        return exec(session -> session.set(
                        "createSessionBody",
                        "{\"title\":\"" + json(titlePrefix + "-" + shortId()) + "\"}"
                ))
                .exec(http("Create chat session")
                        .post("/api/chat-sessions")
                        .header("Authorization", "Bearer #{accessToken}")
                        .body(StringBody("#{createSessionBody}"))
                        .check(status().is(200))
                        .check(jsonPath("$.code").is("200"))
                        .check(jsonPath("$.data").saveAs("sessionId")))
                .exitHereIfFailed();
    }

    static Session prepareChatMessage(Session session) {
        String content = session.contains("content") ? session.getString("content") : "Hello";
        String turnId = UUID.randomUUID().toString();
        String body = "{"
                + "\"sessionId\":\"" + json(session.getString("sessionId")) + "\","
                + "\"turnId\":\"" + turnId + "\","
                + "\"role\":\"user\","
                + "\"content\":\"" + json(content) + "\""
                + "}";
        return session
                .set(TURN_ID, turnId)
                .set("messageBody", body)
                .set(TURN_START_NANOS, System.nanoTime())
                .set(TURN_START_MS, System.currentTimeMillis());
    }

    /**
     * Opens an SSE connection for the current session. Capacity and resilience simulations use
     * a fresh session and SSE connection per measured turn so stale buffered terminal events
     * cannot satisfy the next turn's drain.
     */
    static ChainBuilder openSseForSession() {
        return exec(io.gatling.javaapi.http.HttpDsl.sse("Open SSE")
                .sseName("chat-sse")
                .get("/api/sse/connect/#{sessionId}?access_token=#{accessToken}"));
    }

    static ChainBuilder closeSse() {
        return exec(io.gatling.javaapi.http.HttpDsl.sse("Close SSE").sseName("chat-sse").close());
    }

    /**
     * Waits for this turn's terminal state on the open {@code chat-sse} connection by draining
     * unmatched inbound frames, so no check can be starved by frames that arrive before the POST
     * response. Every outcome is published through the session key {@code sseOutcome}; only
     * {@code SUCCESS} leaves the session unmarked, all others fail it.
     *
     * <p>Required session keys: {@code turnStartNanos}, {@code turnStartMs}, {@code turnId} and an
     * established {@code chat-sse} connection. Always produced: {@code sseOutcome},
     * {@code firstTextMs}, {@code doneMs} ({@code -1} when the signal was never observed).</p>
     *
     * @param awaitSeconds deadline measured monotonically from {@code turnStartNanos}
     */
    static ChainBuilder waitOnSseForTurnDone(int awaitSeconds) {
        return waitOnSseForTurnDone(awaitSeconds, true);
    }

    /**
     * Shared waiter. The exact {@code turnId} is required in every mode for attribution; a terminal
     * event with a missing or foreign id can never yield success. {@code requireContent} now
     * only controls whether assistant content must be observed before the turn may succeed.
     */
    static ChainBuilder waitOnSseForTurnDone(int awaitSeconds, boolean requireContent) {
        ChainBuilder drain = drainStep(awaitSeconds, requireContent, false);
        ChainBuilder finalDrain = drainStep(awaitSeconds, requireContent, true);
        ChainBuilder cycle = exec(io.gatling.javaapi.core.CoreDsl.pause(SSE_DRAIN_PAUSE)).exec(drain);
        return exec(session -> session
                        .set(SSE_OUTCOME, "")
                        .set(SSE_FRAMES, 0L)
                        .set(FIRST_TEXT_MS, -1L)
                        .set(DONE_MS, -1L))
                .exec(drain)
                .asLongAs(session -> !settled(session) && !pastDeadline(session, awaitSeconds)).on(cycle)
                .exec(finalDrain)
                .doIf(session -> !settled(session))
                    .then(exec(session -> settle(session, TIMEOUT)))
                .doIf(session -> settled(session) && !SUCCESS.equals(session.getString(SSE_OUTCOME)))
                    .then(exec(Session::markAsFailed));
    }

    private static ChainBuilder drainStep(int awaitSeconds, boolean requireContent, boolean finalPass) {
        return exec(io.gatling.javaapi.http.HttpDsl.sse.processUnmatchedMessages(
                "chat-sse",
                (List<SseInboundMessage> messages, Session session) ->
                        drain(awaitSeconds, requireContent, finalPass, messages, session)));
    }

    private static Session drain(int awaitSeconds, boolean requireContent, boolean finalPass,
                                 List<SseInboundMessage> messages, Session session) {
        boolean priorSuccess = SUCCESS.equals(session.getString(SSE_OUTCOME));
        if (settled(session) && !(finalPass && priorSuccess)) {
            // Only the final pass re-scans a prior success, to catch a duplicate DONE that lands
            // after the earlier batch already succeeded. Any other terminal outcome is immutable.
            return session;
        }
        long frames = session.getLong(SSE_FRAMES) + messages.size();
        session = session.set(SSE_FRAMES, frames);
        if (messages.size() >= SSE_UNMATCHED_BUFFER_LIMIT || frames >= SSE_UNMATCHED_BUFFER_LIMIT) {
            return settle(session, BUFFER_LIMIT);
        }
        TurnFrameAccumulator accumulator = new TurnFrameAccumulator(
                session.getString(TURN_ID),
                session.getLong(TURN_START_MS),
                // The monotonic clock owns the deadline: a completion observed after it is a timeout,
                // never a success, even if its frame timestamp falls inside the last drain window.
                pastDeadline(session, awaitSeconds),
                requireContent,
                session.getLong(FIRST_TEXT_MS),
                priorSuccess ? session.getLong(DONE_MS) : -1L);
        for (SseInboundMessage frame : messages) {
            accumulator.accept(frame);
            if (accumulator.terminal != null) {
                break;
            }
        }
        session = session.set(FIRST_TEXT_MS, accumulator.firstTextMs);
        if (accumulator.terminal != null) {
            return settle(session, accumulator.terminal);
        }
        if (priorSuccess) {
            // A clean final pass confirms the earlier success; nothing new to override it.
            return session;
        }
        if (accumulator.doneMs < 0L) {
            return session;
        }
        if (accumulator.late) {
            return settle(session, TIMEOUT);
        }
        if (requireContent && accumulator.firstTextMs < 0L) {
            // A DONE observed before any matching assistant content is never a success, even within
            // a single batch where the content frame never arrives.
            return settle(session, "DONE_WITHOUT_CONTENT");
        }
        return settle(session.set(DONE_MS, accumulator.doneMs), SUCCESS);
    }

    /** Merges the frames of one drain batch into this turn's attribution, content and completion. */
    private static final class TurnFrameAccumulator {

        private final String turnId;
        private final long startMs;
        private final boolean requireContent;
        private final boolean late;

        private long firstTextMs;
        private long doneMs;
        private String terminal;

        private TurnFrameAccumulator(String turnId, long startMs, boolean late,
                                     boolean requireContent, long firstTextMs, long doneMs) {
            this.turnId = turnId;
            this.startMs = startMs;
            this.late = late;
            this.requireContent = requireContent;
            this.firstTextMs = firstTextMs;
            this.doneMs = doneMs;
        }

        private void accept(SseInboundMessage frame) {
            String raw = frame.message();
            if (raw == null || raw.isBlank()) {
                return;
            }
            JsonNode envelope;
            try {
                envelope = SSE_JSON.readTree(raw);
            } catch (Exception unparsable) {
                terminal = "BAD_FRAME";
                return;
            }
            if (!envelope.isObject()) {
                terminal = "BAD_FRAME";
                return;
            }
            // Skip connection lifecycle (init, connected) and heartbeat frames: only data messages
            // carry turn signals. Their payload lives under the nested data object.
            if (!"message".equals(envelope.path("event").asText(""))) {
                return;
            }
            JsonNode data = envelope.path("data");
            if (!data.isObject()) {
                terminal = "BAD_FRAME";
                return;
            }
            JsonNode payload = data.path("payload");
            String type = data.path("type").asText("");
            long elapsed = elapsedMillis(frame.timestamp(), startMs);
            if (type.isBlank() || !payload.isObject()) {
                terminal = "BAD_FRAME";
                return;
            }
            switch (type) {
                case "AI_GENERATED_CONTENT" -> observeContent(payload, elapsed);
                case "AI_ERROR", "TURN_ROLLBACK" -> observeFailure(type, payload);
                case "AI_DONE" -> observeDone(payload, elapsed);
                // AI_THINKING, AI_EXECUTING and foreign frames carry no terminal signal.
                default -> {
                }
            }
        }

        private void observeContent(JsonNode payload, long elapsed) {
            JsonNode message = payload.path("message");
            if (doneMs < 0L && firstTextMs < 0L
                    && message.path("turnId").asText("").equals(turnId)
                    && "assistant".equalsIgnoreCase(message.path("role").asText(""))
                    && !message.path("content").asText("").isBlank()) {
                firstTextMs = elapsed;
            }
        }

        private void observeFailure(String type, JsonNode payload) {
            String eventTurnId = payload.path("turnId").asText("");
            if (eventTurnId.isBlank()) {
                // A terminal event with no id can never be attributed, so it can never be a success.
                terminal = "UNATTRIBUTED_TERMINAL";
                return;
            }
            if (eventTurnId.equals(turnId)) {
                terminal = type;
            }
        }

        private void observeDone(JsonNode payload, long elapsed) {
            String eventTurnId = payload.path("turnId").asText("");
            if (eventTurnId.isBlank()) {
                terminal = "UNATTRIBUTED_TERMINAL";
                return;
            }
            if (!eventTurnId.equals(turnId)) {
                return;
            }
            if (!payload.path("done").isBoolean() || !payload.path("done").booleanValue()) {
                terminal = "DONE_WITHOUT_FLAG";
                return;
            }
            if (doneMs >= 0L) {
                terminal = "DUPLICATE_DONE";
                return;
            }
            doneMs = elapsed;
        }
    }

    private static boolean settled(Session session) {
        return session.contains(SSE_OUTCOME) && !session.getString(SSE_OUTCOME).isEmpty();
    }

    private static Session settle(Session session, String outcome) {
        return session.set(SSE_OUTCOME, outcome);
    }

    private static boolean pastDeadline(Session session, int awaitSeconds) {
        return System.nanoTime() - session.getLong(TURN_START_NANOS)
                >= Duration.ofSeconds(awaitSeconds).toNanos();
    }

    private static long elapsedMillis(long timestampMillis, long startMs) {
        long now = System.currentTimeMillis();
        long received = timestampMillis;
        if (received < startMs) {
            received = startMs;
        } else if (received > now) {
            received = now;
        }
        return received - startMs;
    }

    static String prop(String key, String envKey, String defaultValue) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            value = System.getenv(envKey);
        }
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    static int intProp(String key, String envKey, int defaultValue) {
        String value = prop(key, envKey, Integer.toString(defaultValue));
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static Session seedUserCredentials(Session session) {
        String username = USER_PREFIX + "-" + shortId();
        String body = "{"
                + "\"username\":\"" + json(username) + "\","
                + "\"password\":\"" + json(PASSWORD) + "\""
                + "}";
        return session
                .set("username", username)
                .set("password", PASSWORD)
                .set("authBody", body);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static String json(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (c < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.toString();
    }
}
