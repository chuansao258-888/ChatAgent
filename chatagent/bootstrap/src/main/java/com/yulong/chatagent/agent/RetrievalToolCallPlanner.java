package com.yulong.chatagent.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Creates deterministic calls for pending planned RAG evidence requests. */
public final class RetrievalToolCallPlanner {

    public static final String TOOL_NAME = "SessionFileSearchTool";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    public List<AssistantMessage.ToolCall> plan(TurnExecutionContract contract,
                                                String turnId,
                                                String currentTaskId,
                                                String fallbackQuery,
                                                int maxToolCalls) {
        if (contract == null) {
            return List.of(toToolCall(turnId, "legacy:E1", fallbackQuery, null));
        }
        List<EvidenceRequest> pending = contract.taskPlan().tasks().stream()
                .filter(task -> task.taskId().equals(currentTaskId))
                .flatMap(task -> task.evidenceRequests().stream())
                .filter(request -> request.initialStatus() == EvidenceRequestStatus.PENDING)
                .filter(request -> request.source() == EvidenceSource.KNOWLEDGE_BASE
                        || request.source() == EvidenceSource.SESSION_FILE)
                .limit(Math.max(maxToolCalls, 1))
                .toList();
        return pending.stream()
                .map(request -> toToolCall(
                        turnId,
                        request.evidenceRequestId(),
                        request.query(),
                        request.evidenceRequestId()))
                .toList();
    }

    private AssistantMessage.ToolCall toToolCall(String turnId,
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
                    TOOL_NAME,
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
