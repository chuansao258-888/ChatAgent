package com.yulong.chatagent.load;

import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.PopulationBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpDsl;
import io.gatling.javaapi.http.HttpProtocolBuilder;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.atOnceUsers;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

/**
 * BP-02: exercises the shared {@code ChatAgentLoadDsl.waitOnSseForTurnDone}
 * contract against a loopback fixture using the real Gatling SSE machinery.
 * Nothing here touches the product backend; the fixture only mimics the
 * production frame shapes (event name "message", SseMessage envelope,
 * comment heartbeats).
 */
public class SseTurnContractSimulation extends Simulation {

    /** Case name -> {awaitSeconds, required sseOutcome}. */
    private static final Map<String, String[]> CASES = new LinkedHashMap<>();
    private static final int POST_DELAY_MS = 400;
    private static final int FOREIGN_POST_DELAY_MS = 700;
    private static final String FOREIGN_TURN = "00000000-0000-4000-8000-000000000000";
    private static final String SUCCESS = "SUCCESS";
    private static final String TIMEOUT = "TIMEOUT";
    private static final String BUFFER_LIMIT = "BUFFER_LIMIT";

    private static final ConcurrentMap<String, String> VERDICTS = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, StreamHandle> STREAMS = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService LATE_PUSHES =
            Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "sse-contract-late-push");
                thread.setDaemon(true);
                return thread;
            });
    private static final HttpServer SERVER = startBackend();
    private static final int PORT = SERVER.getAddress().getPort();

    static {
        CASES.put("success", new String[] {"15", SUCCESS});
        CASES.put("success-after-foreign-error", new String[] {"15", SUCCESS});
        CASES.put("only-mid", new String[] {"4", TIMEOUT});
        CASES.put("foreign-done-only", new String[] {"4", TIMEOUT});
        CASES.put("no-terminal", new String[] {"4", TIMEOUT});
        CASES.put("done-after-error", new String[] {"15", "AI_ERROR"});
        CASES.put("early-done", new String[] {"15", "DONE_WITHOUT_CONTENT"});
        CASES.put("duplicate", new String[] {"15", "DUPLICATE_DONE"});
        CASES.put("unattributed", new String[] {"15", "UNATTRIBUTED_TERMINAL"});
        CASES.put("rollback", new String[] {"15", "TURN_ROLLBACK"});
        CASES.put("malformed", new String[] {"15", "BAD_FRAME"});
        CASES.put("buffer-saturation", new String[] {"15", BUFFER_LIMIT});
    }

    private final HttpProtocolBuilder httpProtocol = http
            .baseUrl("http://127.0.0.1:" + PORT)
            .acceptHeader("application/json")
            .contentTypeHeader("application/json")
            .userAgentHeader("ChatAgent-SseContract/1.0")
            .sseUnmatchedInboundMessageBufferSize(256)
            .disableCaching();

    {
        List<PopulationBuilder> populations = new ArrayList<>();
        for (Map.Entry<String, String[]> entry : CASES.entrySet()) {
            populations.add(scenario(entry.getKey()).exec(turnChain(
                    entry.getKey(),
                    Integer.parseInt(entry.getValue()[0]),
                    entry.getValue()[1])).injectOpen(atOnceUsers(1)));
        }
        setUp(populations.toArray(new PopulationBuilder[0])).protocols(httpProtocol);
    }

    private ChainBuilder turnChain(String caseName, int awaitSeconds, String expectedOutcome) {
        return exec(session -> {
                    String turnId = UUID.randomUUID().toString();
                    return session.set("turnId", turnId).set("messageBody",
                            "{\"sessionId\":\"sse-contract-" + caseName + "\",\"turnId\":\"" + turnId
                                    + "\",\"role\":\"user\",\"content\":\"contract probe\"}");
                })
                .exec(HttpDsl.sse("Open SSE " + caseName).sseName("chat-sse")
                        .get("/api/sse/connect?case=" + caseName + "&turnId=#{turnId}"))
                .exitHereIfFailed()
                .exec(session -> session
                        .set("turnStartMs", System.currentTimeMillis())
                        .set("turnStartNanos", System.nanoTime())
                        .set("waitStartNanos", 0L))
                .exec(http("POST " + caseName)
                        .post("/api/chat-messages?case=" + caseName + "&turnId=#{turnId}")
                        .header("Authorization", "Bearer sse-contract-token")
                        .body(StringBody("#{messageBody}"))
                        .check(status().is(200))
                        .check(jsonPath("$.code").is("200"))
                        .check(jsonPath("$.data.turnId").isEL("#{turnId}")))
                .exitHereIfFailed()
                .exec(session -> session.set("waitStartNanos", System.nanoTime()))
                .exec(ChatAgentLoadDsl.waitOnSseForTurnDone(awaitSeconds))
                .exec(session -> judge(session, caseName, expectedOutcome, awaitSeconds))
                .exec(HttpDsl.sse("Close SSE " + caseName).sseName("chat-sse").close());
    }

    private static Session judge(Session session, String caseName, String expected, int awaitSeconds) {
        String outcome = session.contains("sseOutcome") ? session.getString("sseOutcome") : "<missing>";
        long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - session.getLong("waitStartNanos"));
        String violation = verify(session, caseName, expected, outcome, waitMs, awaitSeconds);
        if (violation == null) {
            VERDICTS.put(caseName, "PASS outcome=" + outcome + " waitMs=" + waitMs);
            // Expected failures are cleared only after the verdict is recorded.
            return SUCCESS.equals(expected) ? session : session.markAsSucceeded();
        }
        VERDICTS.put(caseName, "FAIL expected=" + expected + " outcome=" + outcome
                + " waitMs=" + waitMs + " detail=" + violation);
        return session.markAsFailed();
    }

    private static String verify(Session session, String caseName, String expected,
                                 String outcome, long waitMs, int awaitSeconds) {
        switch (expected) {
            case SUCCESS: {
                if (session.isFailed() || !SUCCESS.equals(outcome)) {
                    return "outcome=" + outcome + " failed=" + session.isFailed();
                }
                long firstTextMs = session.getLong("firstTextMs");
                long doneMs = session.getLong("doneMs");
                if (firstTextMs <= 0) {
                    return "firstTextMs=" + firstTextMs;
                }
                if (doneMs < firstTextMs) {
                    return "doneMs=" + doneMs + " precedes firstTextMs=" + firstTextMs;
                }
                if (caseName.equals("success")) {
                    if (firstTextMs >= POST_DELAY_MS) {
                        return "TTFT " + firstTextMs + "ms gated by POST delay";
                    }
                    if (doneMs > 3000) {
                        return "doneMs=" + doneMs;
                    }
                } else if (firstTextMs < 100 || firstTextMs >= FOREIGN_POST_DELAY_MS) {
                    return "same-turn TTFT " + firstTextMs + "ms outside 100..700";
                }
                return null;
            }
            case TIMEOUT: {
                if (!TIMEOUT.equals(outcome)) {
                    return "outcome=" + outcome;
                }
                if (!session.isFailed() || TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - session.getLong("turnStartNanos")) < awaitSeconds * 1000L - 10) {
                    return "returned after " + waitMs + "ms < await budget " + awaitSeconds + "s";
                }
                if (caseName.equals("only-mid")
                        && (!session.contains("firstTextMs") || session.getLong("firstTextMs") <= 0)) {
                    return "same-turn intermediate frames did not set firstTextMs";
                }
                if (caseName.equals("only-mid") && session.getLong("doneMs") >= 0) {
                    return "doneMs present without terminal frame";
                }
                if (caseName.equals("foreign-done-only") && session.getLong("firstTextMs") >= 0) {
                    return "foreign turn polluted firstTextMs";
                }
                if (caseName.equals("no-terminal") && session.getLong("firstTextMs") >= 0) {
                    return "AI_EXECUTING counted as content";
                }
                return null;
            }
            case BUFFER_LIMIT: {
                return session.isFailed() && BUFFER_LIMIT.equals(outcome) ? null : "outcome=" + outcome;
            }
            default: {
                if (!session.isFailed()) {
                    return "explicit failure case was not marked failed";
                }
                if (!expected.equals(outcome)) {
                    return "outcome=" + outcome + " must be an explicit non-timeout failure";
                }
                return null;
            }
        }
    }

    @Override
    public void after() {
        int failed = 0;
        for (String caseName : CASES.keySet()) {
            String verdict = VERDICTS.getOrDefault(caseName, "FAIL expected="
                    + CASES.get(caseName)[1] + " outcome=<not-recorded>");
            if (!verdict.startsWith("PASS")) {
                failed++;
            }
            System.out.println("[BP-02-SSE-CONTRACT] case=" + caseName + " " + verdict);
        }
        System.out.println("[BP-02-SSE-CONTRACT] FINAL count=" + CASES.size()
                + " verdict=" + (failed == 0 ? "PASS" : "FAIL"));
        SERVER.stop(0);
        LATE_PUSHES.shutdownNow();
        if (failed != 0) {
            throw new IllegalStateException("BP-02 SSE turn contract violations: " + failed);
        }
    }

    private static HttpServer startBackend() {
        try {
            HttpServer server = HttpServer.create(
                    new InetSocketAddress("127.0.0.1", 0), 16);
            server.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "sse-contract-backend");
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/api/sse/connect", SseTurnContractSimulation::serveStream);
            server.createContext("/api/chat-messages", SseTurnContractSimulation::serveChatMessage);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start BP-02 loopback fixture", e);
        }
    }

    private static void serveStream(HttpExchange exchange) throws IOException {
        Map<String, String> query = query(exchange);
        StreamHandle handle = new StreamHandle(
                query.get("case") + "|" + query.get("turnId"), exchange.getResponseBody());
        STREAMS.put(handle.key, handle);
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            push(handle, "event: init\ndata: connected\n\n: heartbeat\n\n");
            synchronized (handle.lock) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                while (!handle.finished && System.nanoTime() < deadline) {
                    handle.lock.wait(200);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            finish(handle);
            exchange.close();
        }
    }

    private static void serveChatMessage(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        Map<String, String> query = query(exchange);
        String caseName = query.get("case");
        String turnId = query.get("turnId");
        StreamHandle handle = STREAMS.get(caseName + "|" + turnId);
        long t0 = System.nanoTime();
        int postDelay = caseName.equals("success-after-foreign-error")
                ? FOREIGN_POST_DELAY_MS : POST_DELAY_MS;
        if (handle != null) {
            emitEarlyFrames(caseName, handle, turnId, t0);
        }
        sleepUntil(t0, postDelay);
        respondJson(exchange, "{\"code\":\"200\",\"message\":\"ok\",\"data\":{\"turnId\":\""
                + turnId + "\"}}");
    }

    /** Frames pushed while the POST response is still in flight reproduce early SSE delivery. */
    private static void emitEarlyFrames(String caseName, StreamHandle handle, String turnId, long t0) {
        switch (caseName) {
            case "success" -> {
                sleepUntil(t0, 20);
                push(handle, content(turnId, "partial "));
                sleepUntil(t0, 60);
                push(handle, content(turnId, "reply"));
                LATE_PUSHES.execute(() -> {
                    sleepUntil(t0, 180);
                    push(handle, done(turnId));
                    sleepUntil(t0, 260);

                });
            }
            case "success-after-foreign-error" -> {
                sleepUntil(t0, 20);
                push(handle, content(FOREIGN_TURN, "stale"));
                sleepUntil(t0, 60);
                push(handle, error(FOREIGN_TURN));
                sleepUntil(t0, 110);
                push(handle, done(FOREIGN_TURN));
                sleepUntil(t0, 180);
                push(handle, content(turnId, "correct "));
                LATE_PUSHES.execute(() -> {
                    sleepUntil(t0, 550);
                    push(handle, done(turnId));
                    sleepUntil(t0, 640);

                });
            }
            case "only-mid" -> {
                sleepUntil(t0, 20);
                push(handle, content(turnId, "chunk "));
                sleepUntil(t0, 80);
                push(handle, content(turnId, "more"));
            }
            case "foreign-done-only" -> {
                sleepUntil(t0, 20);
                push(handle, done(FOREIGN_TURN));
            }
            case "no-terminal" -> {
                sleepUntil(t0, 20);
                push(handle, executing(turnId));
                sleepUntil(t0, 80);
                push(handle, executing(turnId));
            }
            case "done-after-error" -> {
                sleepUntil(t0, 20);
                push(handle, error(turnId));
                sleepUntil(t0, 60);
                push(handle, done(turnId));
                sleepUntil(t0, 120);

            }
            case "early-done" -> {
                sleepUntil(t0, 20);
                push(handle, done(turnId));
                push(handle, content(turnId, "too late"));
                sleepUntil(t0, 80);

            }
            case "duplicate" -> {
                push(handle, content(turnId, "valid"));
                push(handle, done(turnId));
                push(handle, done(turnId));
            }
            case "unattributed" -> push(handle, done(""));
            case "malformed" -> push(handle, "event: message\ndata: broken\n\n");
            case "rollback" -> push(handle, error(turnId).replace("AI_ERROR", "TURN_ROLLBACK"));
            case "buffer-saturation" -> {
                sleepUntil(t0, 10);
                for (int i = 0; i < 256; i++) {
                    push(handle, content(turnId, "f" + i));
                }
                push(handle, done(turnId));

            }
            default -> {
                // Unknown case: stream stays open so the waiter reports TIMEOUT.
            }
        }
    }

    private static String content(String turnId, String text) {
        return "event: message\ndata: {\"type\":\"AI_GENERATED_CONTENT\",\"payload\":{\"message\":"
                + "{\"turnId\":\"" + turnId + "\",\"role\":\"assistant\",\"content\":\"" + text
                + "\"}}}\n\n";
    }

    private static String done(String turnId) {
        return "event: message\ndata: {\"type\":\"AI_DONE\",\"payload\":{\"turnId\":\"" + turnId
                + "\",\"done\":true}}\n\n";
    }

    private static String error(String turnId) {
        return "event: message\ndata: {\"type\":\"AI_ERROR\",\"payload\":{\"turnId\":\"" + turnId
                + "\",\"message\":{\"turnId\":\"" + turnId + "\",\"role\":\"assistant\","
                + "\"content\":\"boom\"}}}\n\n";
    }

    private static String executing(String turnId) {
        return "event: message\ndata: {\"type\":\"AI_EXECUTING\",\"payload\":{\"turnId\":\"" + turnId
                + "\",\"statusText\":\"planning\"}}\n\n";
    }

    private static final class StreamHandle {
        private final String key;
        private final OutputStream out;
        private final Object lock = new Object();
        private volatile boolean finished;

        private StreamHandle(String key, OutputStream out) {
            this.key = key;
            this.out = out;
        }
    }

    private static void push(StreamHandle handle, String frame) {
        try {
            synchronized (handle.out) {
                handle.out.write(frame.getBytes(StandardCharsets.UTF_8));
                handle.out.flush();
            }
        } catch (IOException clientGone) {
            finish(handle);
        }
    }

    private static void finish(StreamHandle handle) {
        if (handle.finished) {
            return;
        }
        handle.finished = true;
        STREAMS.remove(handle.key, handle);
        synchronized (handle.lock) {
            handle.lock.notifyAll();
        }
    }

    private static void sleepUntil(long t0, long millis) {
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(millis) - (System.nanoTime() - t0);
        if (remainingNanos > 0) {
            try {
                TimeUnit.NANOSECONDS.sleep(remainingNanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void respondJson(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> parsed = new HashMap<>();
        String raw = exchange.getRequestURI().getQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int split = pair.indexOf('=');
                if (split > 0) {
                    parsed.put(URLDecoder.decode(pair.substring(0, split), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return parsed;
    }
}
