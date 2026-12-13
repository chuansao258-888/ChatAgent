package com.yulong.chatagent.load;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** One closed-user run. Gatling event loops only update memory, never files. */
final class CapacityLedger {
    private static final String VERSION = "single-turn-closed-v4";
    private final Path directory;
    private final String runId;
    private final int[] peaks;
    private final Map<String, Turn> turns = new LinkedHashMap<>();
    private long startMs;
    private long lastMs;
    private int entered;
    private int active;
    private int second;

    CapacityLedger(Path directory, String runId, int seconds) {
        if (!directory.isAbsolute() || runId.isBlank() || seconds < 1) {
            throw new IllegalArgumentException("Capacity evidence requires an absolute directory, run ID and window.");
        }
        this.directory = directory;
        this.runId = runId;
        this.peaks = new int[seconds];
    }

    synchronized void enter(long now) {
        if (entered++ == 0) {
            startMs = now;
        }
        lastMs = Math.max(lastMs, now);
        advance(now);
        active++;
        if (second < peaks.length) {
            peaks[second] = Math.max(peaks[second], active);
        }
    }

    synchronized void leave(long now) {
        advance(now);
        active--;
    }

    // Carry concurrency across quiet seconds. Count activity in [start, end) only.
    private void advance(long now) {
        long bucket = (now - startMs) / 1000;
        while (second < peaks.length && second < bucket) {
            second++;
            if (second < peaks.length && (second < bucket || (now - startMs) % 1000 > 0)) {
                peaks[second] = active;
            }
        }
    }

    synchronized void submit(String sessionId, String turnId, String username, long submittedMs) {
        if (turns.putIfAbsent(turnId, new Turn(runId, sessionId, turnId, username, submittedMs)) != null) {
            throw new IllegalStateException("Duplicate capacity turn.");
        }
    }

    synchronized void http(String turnId, long elapsedMs, boolean ok) {
        Turn turn = turns.get(turnId);
        turn.httpMs = elapsedMs;
        turn.http = ok ? "OK" : "ERROR";
    }

    synchronized void settle(String turnId, String outcome, String sse, long firstTextMs, long doneMs) {
        Turn turn = turns.get(turnId);
        if (!"interrupted".equals(turn.outcome)) {
            throw new IllegalStateException("Already settled capacity turn.");
        }
        turn.sse = sse;
        turn.hasContent = firstTextMs >= 0;
        turn.firstTextMs = turn.hasContent ? firstTextMs : null;
        turn.doneMs = doneMs >= 0 ? doneMs : null;
        turn.outcome = outcome;
    }

    synchronized void write() throws IOException {
        Files.createDirectories(directory);
        ObjectMapper json = new ObjectMapper();
        try (BufferedWriter file = Files.newBufferedWriter(directory.resolve("turn-ledger.jsonl"),
                StandardOpenOption.CREATE_NEW)) {
            for (Turn turn : turns.values()) {
                file.write(json.writeValueAsString(turn));
                file.write('\n');
            }
        }
        // Setup chains exit early on failure. Never report an inflated active count for those runs.
        int setupFailed = entered - turns.size();
        Injection injection = new Injection(1, VERSION, runId, startMs, lastMs, entered,
                setupFailed, turns.size(), setupFailed == 0 && active == 0 ? peaks : new int[0]);
        Files.writeString(directory.resolve("injection.json"), json.writeValueAsString(injection) + "\n",
                StandardOpenOption.CREATE_NEW);
    }

    private record Injection(int schemaVersion, String workloadVersion, String runId,
                             long startMs, long lastMs, int entered, int setupFailed,
                             int submitted, int[] active) {}

    /** Explicit allowlist. Never pass the Gatling session or request body to the serializer. */
    private static final class Turn {
        public final int schemaVersion = 1;
        public final String workloadVersion = VERSION;
        public final String runId;
        public final String sessionId;
        public final String turnId;
        public final String username;
        public final long submittedMs;
        public Long httpMs;
        public Long firstTextMs;
        public Long doneMs;
        public String http = "ERROR";
        public String sse = "NOT_OBSERVED";
        public boolean hasContent;
        public String outcome = "interrupted";

        Turn(String runId, String sessionId, String turnId, String username, long submittedMs) {
            this.runId = runId;
            this.sessionId = sessionId;
            this.turnId = turnId;
            this.username = username;
            this.submittedMs = submittedMs;
        }
    }
}
