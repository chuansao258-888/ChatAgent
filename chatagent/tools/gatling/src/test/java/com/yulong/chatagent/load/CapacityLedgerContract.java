package com.yulong.chatagent.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** BP-04/05 offline contract. No application, network, or Gatling engine required. */
public final class CapacityLedgerContract {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws IOException {
        Path dir = Files.createTempDirectory("capacity-ledger-");
        try {
            verifyTurns(dir);
            verifySetupFailure(dir);
            System.out.println("CAPACITY_LEDGER_CONTRACT_PASS");
        } finally {
            Files.deleteIfExists(dir.resolve("turn-ledger.jsonl"));
            Files.deleteIfExists(dir.resolve("injection.json"));
            Files.delete(dir);
        }
    }

    private static void verifyTurns(Path dir) throws IOException {
        CapacityLedger ledger = new CapacityLedger(dir, "contract", 3);
        ledger.enter(1000);
        ledger.enter(1001);
        ledger.submit("1", "a", "user-a", 1040);
        ledger.submit("2", "b", "user-b", 1041);
        ledger.http("a", 460, true);
        ledger.settle("a", "successful", "SUCCESS", 0, 230);
        ledger.leave(1510);
        ledger.http("b", 500, false);
        ledger.settle("b", "terminalFailed", "NOT_OBSERVED", -1, -1);
        ledger.leave(1580);
        ledger.enter(3000);
        ledger.submit("3", "c", "user-c", 3030);
        ledger.http("c", 10, true);
        ledger.settle("c", "timedOut", "TIMEOUT", 11, -1);
        try {
            ledger.settle("c", "successful", "SUCCESS", 11, 32000);
            throw new AssertionError("late success replaced timeout");
        } catch (IllegalStateException expected) {
            // A terminal row cannot be rewritten.
        }
        ledger.leave(33040);
        ledger.write();
        JsonNode injection = JSON.readTree(dir.resolve("injection.json").toFile());
        check(injection.required("startMs").asLong() == 1000 && injection.required("lastMs").asLong() == 3000);
        check(injection.required("active").toString().equals("[2,0,1]"));
        check(injection.required("submitted").asInt() == 3 && injection.required("setupFailed").asInt() == 0);
        List<String> rows = Files.readAllLines(dir.resolve("turn-ledger.jsonl"));
        check(rows.size() == 3);
        JsonNode a = JSON.readTree(rows.get(0));
        check(a.required("httpMs").asLong() == 460 && a.required("firstTextMs").asLong() == 0);
        check(a.required("doneMs").asLong() == 230 && a.required("hasContent").asBoolean());
        JsonNode b = JSON.readTree(rows.get(1));
        check(b.required("firstTextMs").isNull() && !b.required("hasContent").asBoolean());
        check(b.required("http").asText().equals("ERROR"));
        JsonNode c = JSON.readTree(rows.get(2));
        check(c.required("outcome").asText().equals("timedOut") && c.required("doneMs").isNull());
        Files.delete(dir.resolve("turn-ledger.jsonl"));
        Files.delete(dir.resolve("injection.json"));
    }

    private static void verifySetupFailure(Path dir) throws IOException {
        CapacityLedger ledger = new CapacityLedger(dir, "contract", 1);
        ledger.enter(1000);
        ledger.enter(1001);
        ledger.submit("4", "d", "user-d", 1040);
        ledger.write();
        JsonNode injection = JSON.readTree(dir.resolve("injection.json").toFile());
        check(injection.required("entered").asInt() == 2 && injection.required("setupFailed").asInt() == 1);
        check(injection.required("active").isEmpty());
        JsonNode d = JSON.readTree(dir.resolve("turn-ledger.jsonl").toFile());
        check(d.required("outcome").asText().equals("interrupted") && d.required("httpMs").isNull());
    }

    private static void check(boolean ok) {
        if (!ok) {
            throw new AssertionError("Unexpected capacity evidence");
        }
    }
}
