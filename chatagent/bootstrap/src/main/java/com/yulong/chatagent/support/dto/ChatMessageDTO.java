package com.yulong.chatagent.support.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import com.yulong.chatagent.rag.model.CitationMetadata;
import com.yulong.chatagent.rag.model.RetrievalOutcomeMetadata;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
public class ChatMessageDTO {
    private String id;

    private String sessionId;

    private String turnId;

    private Long turnSeq;

    private RoleType role;

    private String content;

    private MetaData metadata;

    private Long seqNo;

    private Boolean turnCompleted;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** True when this persisted message belongs to the clarification protocol, not conversation semantics. */
    public boolean isTaskClarificationProtocolMessage() {
        return metadata != null
                && metadata.getTaskClarification() != null
                && metadata.getTaskClarification().protocolMessage();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetaData {
        private ToolResponseMessage.ToolResponse toolResponse;
        private List<AssistantMessage.ToolCall> toolCalls;
        private List<CitationMetadata> citations;
        /** Sanitized retrieval execution outcome for the final assistant message. */
        private RetrievalOutcomeMetadata retrieval;
        /** Typed pre-execution clarification protocol; never contains an intent node ID. */
        private TaskClarificationMetadata taskClarification;
    }

    /**
     * Durable message metadata for a task clarification prompt or reply.
     *
     * <p>The browser may submit only {@code clarificationId} and an offered opaque
     * {@code selectedChoiceId}. Server-side route node identities stay exclusively in Redis.</p>
     */
    public record TaskClarificationMetadata(
            boolean protocolMessage,
            String clarificationId,
            String kind,
            String status,
            List<TaskClarificationChoiceView> choices,
            String selectedChoiceId,
            String effectiveRequest
    ) {
        public TaskClarificationMetadata(boolean protocolMessage,
                                         String clarificationId,
                                         String kind,
                                         String status,
                                         List<TaskClarificationChoiceView> choices,
                                         String selectedChoiceId) {
            this(protocolMessage, clarificationId, kind, status, choices, selectedChoiceId, null);
        }

        public TaskClarificationMetadata {
            choices = choices == null ? List.of() : List.copyOf(choices);
        }
    }

    /** Client-visible choice presentation. Deliberately has no nodeId field. */
    public record TaskClarificationChoiceView(
            String choiceId,
            String label,
            String description,
            String path
    ) {
    }

    @Getter
    @AllArgsConstructor
    public enum RoleType {
        USER("user"),
        ASSISTANT("assistant"),
        SYSTEM("system"),
        TOOL("tool");

        @JsonValue
        private final String role;

        public static RoleType fromRole(String role) {
            for (RoleType value : values()) {
                if (value.role.equals(role)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Invalid role: " + role);
        }
    }
}
