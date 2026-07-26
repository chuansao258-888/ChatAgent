package com.yulong.chatagent.agent;

import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.Locale;

/**
 * Typed classification for one coordinator-produced tool response.
 * Display text remains compatible, while runtime and ledger decisions use this
 * single classifier instead of maintaining separate prefix lists.
 */
public record ToolCallOutcome(
        String toolCallId,
        Code code,
        String safeReasonCode
) {

    public enum Code {
        SUCCESS,
        APPROVAL_REQUIRED,
        APPROVAL_FAILURE,
        BATCH_STOPPED_FOR_APPROVAL,
        BUDGET_EXHAUSTED,
        DEADLINE_FAILURE,
        UNKNOWN_TOOL,
        INVALID_ARGUMENTS,
        SCHEMA_FAILURE,
        REPEATED_CALL_BLOCKED,
        LEDGER_FAILURE,
        CALLBACK_FAILURE
    }

    public static ToolCallOutcome classify(ToolResponseMessage.ToolResponse response) {
        if (response == null) {
            return new ToolCallOutcome(null, Code.CALLBACK_FAILURE, "TOOL_RESPONSE_MISSING");
        }
        return classify(response.id(), response.responseData());
    }

    public static ToolCallOutcome classify(String toolCallId, String responseData) {
        if (responseData == null) {
            return new ToolCallOutcome(toolCallId, Code.CALLBACK_FAILURE, "TOOL_RESPONSE_MISSING");
        }
        if (responseData.startsWith("CONFIRMATION_REQUIRED")) {
            return new ToolCallOutcome(toolCallId, Code.APPROVAL_REQUIRED, "CONFIRMATION_REQUIRED");
        }
        if (responseData.startsWith("BATCH_STOPPED_FOR_APPROVAL")) {
            return new ToolCallOutcome(
                    toolCallId, Code.BATCH_STOPPED_FOR_APPROVAL, "BATCH_STOPPED_FOR_APPROVAL");
        }
        if (responseData.startsWith("TOOL_APPROVAL_")
                || responseData.startsWith("CONFIRMATION_")) {
            return new ToolCallOutcome(toolCallId, Code.APPROVAL_FAILURE, prefix(responseData));
        }
        if (responseData.startsWith("TOOL_PROPOSAL_BUDGET_EXHAUSTED")
                || responseData.startsWith("TOOL_DISPATCH_BUDGET_EXHAUSTED")
                || responseData.startsWith("WEB_DISPATCH_BUDGET_EXHAUSTED")
                || responseData.startsWith("ELAPSED_DEADLINE_EXHAUSTED")) {
            return new ToolCallOutcome(toolCallId, Code.BUDGET_EXHAUSTED, prefix(responseData));
        }
        if (responseData.startsWith("TOOL_DEADLINE_")) {
            return new ToolCallOutcome(toolCallId, Code.DEADLINE_FAILURE, prefix(responseData));
        }
        if (responseData.startsWith("TOOL_UNKNOWN")) {
            return new ToolCallOutcome(toolCallId, Code.UNKNOWN_TOOL, "TOOL_UNKNOWN");
        }
        if (responseData.startsWith("TOOL_SCHEMA_")) {
            return new ToolCallOutcome(toolCallId, Code.SCHEMA_FAILURE, prefix(responseData));
        }
        if (responseData.startsWith("TOOL_ARGUMENTS_")
                || responseData.startsWith("Error: tool name")
                || responseData.startsWith("Error: tool arguments")
                || responseData.startsWith("Error: tool call rejected by preflight")) {
            return new ToolCallOutcome(
                    toolCallId, Code.INVALID_ARGUMENTS, "TOOL_ARGUMENTS_INVALID");
        }
        if (responseData.startsWith("REPEATED_CALL_BLOCKED")) {
            return new ToolCallOutcome(
                    toolCallId, Code.REPEATED_CALL_BLOCKED, "REPEATED_CALL_BLOCKED");
        }
        if (responseData.startsWith("TOOL_LEDGER_")) {
            return new ToolCallOutcome(toolCallId, Code.LEDGER_FAILURE, prefix(responseData));
        }
        // Spring AI converts exceptions thrown by @Tool methods into paired responseData
        // instead of propagating them to the coordinator. Keep that adapter-specific
        // conversion at this single typed boundary so ledger/runtime reducers never
        // interpret a failed retrieval as SUCCESS.
        if (responseData.startsWith("Contract retrieval failed:")) {
            return new ToolCallOutcome(
                    toolCallId,
                    Code.CALLBACK_FAILURE,
                    "TOOL_RETRIEVAL_DEPENDENCY_FAILURE");
        }
        String normalized = responseData.toLowerCase(Locale.ROOT);
        if (responseData.startsWith("Tool execution produced no paired response")) {
            return new ToolCallOutcome(
                    toolCallId, Code.CALLBACK_FAILURE, "TOOL_RESPONSE_MISSING");
        }
        if (normalized.contains("temporarily unavailable")
                || normalized.contains("timed out")
                || normalized.contains("rate limit")) {
            return new ToolCallOutcome(
                    toolCallId, Code.CALLBACK_FAILURE, "TOOL_RETRYABLE_FAILURE");
        }
        if (responseData.startsWith("Error:") || responseData.startsWith("TOOL_")) {
            return new ToolCallOutcome(
                    toolCallId, Code.CALLBACK_FAILURE, "TOOL_CALLBACK_FAILURE");
        }
        return new ToolCallOutcome(toolCallId, Code.SUCCESS, null);
    }

    public boolean blocksRun() {
        return code == Code.APPROVAL_REQUIRED;
    }

    public boolean budgetExhausted() {
        return code == Code.BUDGET_EXHAUSTED;
    }

    public boolean failure() {
        return switch (code) {
            case SUCCESS, APPROVAL_REQUIRED, BUDGET_EXHAUSTED -> false;
            case APPROVAL_FAILURE, BATCH_STOPPED_FOR_APPROVAL, DEADLINE_FAILURE,
                    UNKNOWN_TOOL, INVALID_ARGUMENTS, SCHEMA_FAILURE,
                    REPEATED_CALL_BLOCKED, LEDGER_FAILURE, CALLBACK_FAILURE -> true;
        };
    }

    public boolean retryable(String responseData) {
        if (code != Code.CALLBACK_FAILURE) {
            return false;
        }
        if ("TOOL_RETRIEVAL_DEPENDENCY_FAILURE".equals(safeReasonCode)) {
            return true;
        }
        if (responseData == null) {
            return false;
        }
        String normalized = responseData.toLowerCase(Locale.ROOT);
        return responseData.startsWith("TOOL_RETRYABLE_FAILURE")
                || normalized.contains("temporarily unavailable")
                || normalized.contains("timed out")
                || normalized.contains("rate limit");
    }

    private static String prefix(String responseData) {
        int separator = responseData.indexOf(':');
        if (separator > 0) {
            return responseData.substring(0, separator);
        }
        if (responseData.startsWith("Error")) {
            return "TOOL_CALLBACK_FAILURE";
        }
        if (responseData.startsWith("Tool execution produced")) {
            return "TOOL_RESPONSE_MISSING";
        }
        return responseData;
    }
}
