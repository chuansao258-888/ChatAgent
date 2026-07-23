package com.yulong.chatagent.conversation.model.request;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Request body for creating a chat message within a session turn. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateChatMessageRequest {
    private static final String RETIRED_EXECUTION_MODE_FIELD = "executionMode";

    private String sessionId;
    private String turnId;
    private Long turnSeq;
    private ChatMessageDTO.RoleType role;
    private String content;
    private ChatMessageDTO.MetaData metadata;
    @JsonIgnore
    private boolean retiredExecutionModePresent;

    @JsonAnySetter
    public void captureUnknownField(String name, Object ignoredValue) {
        if (RETIRED_EXECUTION_MODE_FIELD.equals(name)) {
            retiredExecutionModePresent = true;
        }
    }

    public void rejectRetiredFields() {
        if (retiredExecutionModePresent) {
            throw new com.yulong.chatagent.exception.BizException(
                    "CHAT_REQUEST_RETIRED_FIELD: request field 'executionMode' is retired");
        }
    }
}
