package com.yulong.chatagent.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Creates deterministic calls for pending planned KB, session-file and Web evidence requests. */
public final class RetrievalToolCallPlanner {

    public static final String TOOL_NAME = "SessionFileSearchTool";
    public static final String WEB_TOOL_NAME = "webSearch";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * Plans exactly the cursor-owned pending slice, preserving request order.
     * The planner never scans the immutable contract because its initial PENDING
     * values are not runtime execution state.
     */
    public List<AssistantMessage.ToolCall> plan(String turnId,
                                                List<EvidenceRequest> pendingSlice) {
        if (pendingSlice == null || pendingSlice.isEmpty()) {
            return List.of();
        }
        return pendingSlice.stream()
                .map(request -> switch (request.source()) {
                    case KNOWLEDGE_BASE, SESSION_FILE -> toToolCall(
                            turnId,
                            request.evidenceRequestId(),
                            request.query(),
                            request.evidenceRequestId());
                    case WEB -> toWebToolCall(
                            turnId,
                            request.evidenceRequestId(),
                            request.query(),
                            request.evidenceRequestId());
                })
                .toList();
    }

    public List<AssistantMessage.ToolCall> planLegacy(String turnId, String fallbackQuery) {
        return List.of(toToolCall(turnId, "legacy:E1", fallbackQuery, null));
    }

    private AssistantMessage.ToolCall toToolCall(String turnId,
                                                 String requestId,
                                                 String query,
                                                 String routeKey) {
        return toToolCall(TOOL_NAME, turnId, requestId, query, routeKey);
    }

    private AssistantMessage.ToolCall toWebToolCall(String turnId,
                                                     String requestId,
                                                     String query,
                                                     String routeKey) {
        return toToolCall(WEB_TOOL_NAME, turnId, requestId, query, routeKey);
    }

    private AssistantMessage.ToolCall toToolCall(String toolName,
                                                 String turnId,
                                                 String requestId,
                                                 String query,
                                                 String routeKey) {
        if (!StringUtils.hasText(query)) {
            throw new IllegalStateException("Planned evidence query must not be blank");
        }
        try {
            Map<String, String> values = StringUtils.hasText(routeKey)
                    ? Map.of("query", query.trim(), "routeKey", routeKey)
                    : Map.of("query", query.trim());
            return new AssistantMessage.ToolCall(
                    deterministicId(turnId, requestId),
                    "function",
                    toolName,
                    OBJECT_MAPPER.writeValueAsString(values));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize planned evidence query", exception);
        }
    }

    public static String deterministicId(String turnId, String requestId) {
        String identity = String.valueOf(turnId) + "|" + TurnExecutionContract.VERSION + "|" + requestId;
        return "planned-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }
}
