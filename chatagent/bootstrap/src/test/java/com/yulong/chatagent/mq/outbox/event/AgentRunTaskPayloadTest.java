package com.yulong.chatagent.mq.outbox.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRunTaskPayloadTest {

    @Test
    void shouldSerializeOnlyBreakingV2ExecutionAuthority() throws Exception {
        AgentRunTaskPayload payload = new AgentRunTaskPayload(
                AgentRunTaskPayload.SCHEMA_VERSION,
                "agent", "session", "turn", 1L, "message", "hello", 3,
                "user", false, ContractTestSupport.contract("hello"));

        String json = new ObjectMapper().writeValueAsString(payload);

        assertThat(json).contains("\"schemaVersion\":2", "\"version\":\"v2\"", "\"taskPlan\"");
        assertThat(json).doesNotContain("intentResolution", "rewrittenInput", "executionMode");
    }

    @Test
    void shouldRetainRawProtocolReplyOnV2WireWithoutMakingItSemanticAuthority() {
        var contract = ContractTestSupport.contract("summarize the selected policy");
        AgentRunTaskPayload payload = new AgentRunTaskPayload(
                AgentRunTaskPayload.SCHEMA_VERSION,
                "agent", "session", "turn", 1L, "message", "2", 3,
                "user", false, contract);

        ChatEventRoundTripAssert.assertWireAndSemanticValues(payload);
    }

    private static final class ChatEventRoundTripAssert {
        private static void assertWireAndSemanticValues(AgentRunTaskPayload payload) {
            var restored = payload.toChatEvent();
            assertThat(restored.getUserInput()).isEqualTo("2");
            assertThat(restored.getExecutionContract().effectiveRequest())
                    .isEqualTo("summarize the selected policy");
            assertThat(AgentRunTaskPayload.fromChatEvent(restored).userInput()).isEqualTo("2");
            assertThat(AgentRunTaskPayload.fromChatEvent(restored).schemaVersion()).isEqualTo(2);
        }
    }
}
