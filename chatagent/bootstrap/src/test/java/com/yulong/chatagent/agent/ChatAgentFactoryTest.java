package com.yulong.chatagent.agent;

import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.chat.routing.LLMService;
import com.yulong.chatagent.agent.tools.ToolApprovalPort;
import com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatAgentFactoryTest {

    @Test
    void shouldLoadRuntimeAndTrustedToolContextFromContractInsteadOfProtocolReply() {
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        var contract = ContractTestSupport.contract("summarize the selected policy");
        when(contextLoader.load(eq("agent"), eq("session"), eq("summarize the selected policy"), eq(contract)))
                .thenReturn(new AgentRuntimeContext(
                        "agent", "Agent", "", "", "model", 20, List.of(), List.of(),
                        "", "", "", contract));
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(),
                mock(LLMService.class),
                contextLoader,
                mock(AgentMessageBridge.class),
                new AgentRunPolicyProperties(),
                mock(ToolApprovalPort.class),
                mock(ToolExecutionLedgerPort.class));

        ChatAgent created = factory.create("agent", "session", "turn", "user", contract);

        assertThat(created).isNotNull();
        ArgumentCaptor<String> semanticInput = ArgumentCaptor.forClass(String.class);
        verify(contextLoader).load(eq("agent"), eq("session"), semanticInput.capture(), eq(contract));
        assertThat(semanticInput.getValue()).isEqualTo("summarize the selected policy");
    }
}
