package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TaskClarificationProtocolTest {
    @Test
    void shouldRoundTripOpaqueChoiceMetadataWithoutANodeIdentity() throws Exception {
        ChatMessageDTO.MetaData metadata = ChatMessageDTO.MetaData.builder()
                .taskClarification(new ChatMessageDTO.TaskClarificationMetadata(
                        true, "clarification-1", "ROUTE_CHOICE", "PENDING",
                        List.of(new ChatMessageDTO.TaskClarificationChoiceView(
                                "c1", "Orders", "Order questions", "Business / Orders")), null))
                .build();

        String json = new ObjectMapper().writeValueAsString(metadata);
        ChatMessageDTO.MetaData restored = new ObjectMapper().readValue(json, ChatMessageDTO.MetaData.class);

        assertThat(restored.getTaskClarification().choices().get(0).choiceId()).isEqualTo("c1");
        assertThat(json).doesNotContain("nodeId", "node-a");
    }
}
