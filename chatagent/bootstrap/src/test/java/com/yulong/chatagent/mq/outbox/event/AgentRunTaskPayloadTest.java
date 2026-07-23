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
}
