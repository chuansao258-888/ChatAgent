package com.yulong.chatagent.agent;

import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.agent.runtime.AgentRunContext;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.AgentRuntimeEngine;
import com.yulong.chatagent.agent.runtime.ReactRuntimeEngine;
import com.yulong.chatagent.agent.runtime.contract.TurnContractProperties;
import com.yulong.chatagent.agent.runtime.contract.TurnContractEnforcementException;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.chat.routing.LLMService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatAgentFactoryTest {

    @Test
    void shouldPassContractToRuntimeLoaderOnlyInEnforceMode() {
        LLMService llmService = mock(LLMService.class);
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        AgentMessageBridge messageBridge = mock(AgentMessageBridge.class);
        TurnExecutionContract contract = ContractTestSupport.contractBuilder()
                .build(null, "use the uploaded report.xlsx", null);
        AgentRuntimeContext context = runtimeContext(contract);
        when(contextLoader.load("agent-1", "session-1", null, null,
                "use the uploaded report.xlsx", contract))
                .thenReturn(context);

        TurnContractProperties properties = new TurnContractProperties();
        properties.setRetrievalEnforcement("enforce");
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), llmService, contextLoader, messageBridge,
                new AgentRunPolicyProperties(), properties);

        ChatAgent agent = factory.create("agent-1", "session-1", "turn-1", null,
                null, "user-1", "use the uploaded report.xlsx", contract);

        verify(contextLoader).load("agent-1", "session-1", null, null,
                "use the uploaded report.xlsx", contract);
        AgentRunContext runContext = (AgentRunContext) ReflectionTestUtils.getField(agent, "runContext");
        assertThat(runContext.executionContract()).isSameAs(contract);
    }

    @Test
    void shouldKeepWarnModeOnLegacyRuntimePath() {
        LLMService llmService = mock(LLMService.class);
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        AgentMessageBridge messageBridge = mock(AgentMessageBridge.class);
        TurnExecutionContract contract = ContractTestSupport.contractBuilder()
                .build(null, "use the uploaded report.xlsx", null);
        when(contextLoader.load("agent-1", "session-1", null, null,
                "use the uploaded report.xlsx"))
                .thenReturn(runtimeContext(null));

        TurnContractProperties properties = new TurnContractProperties();
        properties.setRetrievalEnforcement("warn");
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), llmService, contextLoader, messageBridge,
                new AgentRunPolicyProperties(), properties);

        ChatAgent agent = factory.create("agent-1", "session-1", "turn-1", null,
                null, "user-1", "use the uploaded report.xlsx", contract);

        verify(contextLoader).load("agent-1", "session-1", null, null,
                "use the uploaded report.xlsx");
        AgentRunContext runContext = (AgentRunContext) ReflectionTestUtils.getField(agent, "runContext");
        assertThat(runContext.executionContract()).isNull();
    }

    @Test
    void shouldRejectMissingContractBeforeLoadingContextInEnforceMode() {
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), mock(LLMService.class), contextLoader,
                mock(AgentMessageBridge.class), new AgentRunPolicyProperties(),
                new TurnContractProperties());

        assertThatThrownBy(() -> factory.create(
                "agent-1", "session-1", "turn-1", null, null, "user-1",
                "hello", null))
                .isInstanceOf(TurnContractEnforcementException.class)
                .hasMessageContaining("requires a turn execution contract");

        verifyNoInteractions(contextLoader);
    }

    @Test
    void shouldRejectLoaderThatDropsEnforcedContract() {
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        TurnExecutionContract contract = ContractTestSupport.contractBuilder()
                .build(null, "use uploaded report.pdf", null);
        when(contextLoader.load(
                "agent-1", "session-1", null, null,
                "use uploaded report.pdf", contract))
                .thenReturn(runtimeContext(null));
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), mock(LLMService.class), contextLoader,
                mock(AgentMessageBridge.class), new AgentRunPolicyProperties(),
                new TurnContractProperties());

        assertThatThrownBy(() -> factory.create(
                "agent-1", "session-1", "turn-1", null, null, "user-1",
                "use uploaded report.pdf", contract))
                .isInstanceOf(TurnContractEnforcementException.class)
                .hasMessageContaining("did not preserve");
    }

    @Test
    void shouldKeepMasterDisabledModeOnLegacyRuntimePath() {
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        TurnExecutionContract contract = ContractTestSupport.contractBuilder()
                .build(null, "hello", null);
        when(contextLoader.load(
                "agent-1", "session-1", null, null,
                "hello"))
                .thenReturn(runtimeContext(null));
        TurnContractProperties properties = new TurnContractProperties();
        properties.setEnabled(false);
        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), mock(LLMService.class), contextLoader,
                mock(AgentMessageBridge.class), new AgentRunPolicyProperties(), properties);

        ChatAgent agent = factory.create(
                "agent-1", "session-1", "turn-1", null, null, "user-1",
                "hello", contract);

        AgentRunContext runContext = (AgentRunContext) ReflectionTestUtils.getField(agent, "runContext");
        assertThat(runContext.executionContract()).isNull();
    }

    @Test
    void shouldCreateAgentUsingRuntimeContext() {
        LLMService llmService = mock(LLMService.class);
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        AgentMessageBridge messageBridge = mock(AgentMessageBridge.class);
        Message message = mock(Message.class);
        ToolCallback toolCallback = mock(ToolCallback.class);

        AgentRuntimeContext context = new AgentRuntimeContext(
                "agent-1",
                "Support",
                "support agent",
                "system prompt",
                "glm-4.6",
                12,
                List.of(message),
                List.of(toolCallback),
                "session file summary",
                "session summary",
                "relevant long-term memory",
                null
        );

        when(contextLoader.load("agent-1", "session-1", null, null, null)).thenReturn(context);

        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), llmService, contextLoader, messageBridge,
                new AgentRunPolicyProperties(),
                legacyProperties()
        );

        ChatAgent chatAgent = factory.create("agent-1", "session-1");

        assertThat(ReflectionTestUtils.getField(chatAgent, "agentId")).isEqualTo("agent-1");
        assertThat(ReflectionTestUtils.getField(chatAgent, "name")).isEqualTo("Support");
        // ChatAgent now delegates to runtime engine, verify the runContext is set
        AgentRunContext runContext = (AgentRunContext) ReflectionTestUtils.getField(chatAgent, "runContext");
        assertThat(runContext).isNotNull();
        assertThat(runContext.sessionFileSummary()).isEqualTo("session file summary");
        assertThat(runContext.relevantLongTermMemories()).isEqualTo("relevant long-term memory");
        // ReAct is the only runtime engine.
        AgentRuntimeEngine engine = (AgentRuntimeEngine) ReflectionTestUtils.getField(chatAgent, "runtimeEngine");
        assertThat(engine).isInstanceOf(ReactRuntimeEngine.class);
    }

    @Test
    void shouldOmitLongTermMemoryWhenRuntimeContextHasNone() {
        LLMService llmService = mock(LLMService.class);
        AgentRuntimeContextLoader contextLoader = mock(AgentRuntimeContextLoader.class);
        AgentMessageBridge messageBridge = mock(AgentMessageBridge.class);

        AgentRuntimeContext context = new AgentRuntimeContext(
                "agent-1",
                "Support",
                "support agent",
                "system prompt",
                "glm-4.6",
                12,
                List.of(),
                List.of(),
                "session file summary",
                "session summary",
                "",
                null
        );

        when(contextLoader.load("agent-1", "session-1", null, null, null)).thenReturn(context);

        ChatAgentFactory factory = new ChatAgentFactory(
                TestPromptLoader.create(), llmService, contextLoader, messageBridge,
                new AgentRunPolicyProperties(),
                legacyProperties()
        );

        ChatAgent chatAgent = factory.create("agent-1", "session-1");

        AgentRunContext runContext = (AgentRunContext) ReflectionTestUtils.getField(chatAgent, "runContext");
        assertThat(runContext.relevantLongTermMemories()).isEmpty();
    }

    private AgentRuntimeContext runtimeContext(TurnExecutionContract contract) {
        return new AgentRuntimeContext(
                "agent-1", "Support", "support agent", "system prompt", "glm-4.6", 12,
                List.of(), List.of(), "session file summary", "session summary", "",
                contract);
    }

    private TurnContractProperties legacyProperties() {
        TurnContractProperties properties = new TurnContractProperties();
        properties.setRetrievalEnforcement("warn");
        return properties;
    }
}
