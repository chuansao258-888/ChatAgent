package com.yulong.chatagent.agent;

import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.agent.runtime.AgentDefinition;
import com.yulong.chatagent.agent.runtime.AgentDefinitionLoader;
import com.yulong.chatagent.agent.runtime.AgentMemoryLoader;
import com.yulong.chatagent.agent.runtime.AgentSessionFileSummaryResolver;
import com.yulong.chatagent.agent.runtime.AgentSessionSummaryResolver;
import com.yulong.chatagent.agent.runtime.AgentToolCallbackFactory;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.chat.routing.ChatRoutingProperties;
import com.yulong.chatagent.memory.application.LongTermMemoryRecallService;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultAgentRuntimeContextLoaderTest {

    @Test
    void shouldUseEffectiveObjectiveForCurrentMemoryAndLongTermRecall() {
        AgentDefinitionLoader definitionLoader = mock(AgentDefinitionLoader.class);
        AgentMemoryLoader memoryLoader = mock(AgentMemoryLoader.class);
        AgentSessionFileSummaryResolver fileSummaryResolver = mock(AgentSessionFileSummaryResolver.class);
        AgentSessionSummaryResolver summaryResolver = mock(AgentSessionSummaryResolver.class);
        AgentToolCallbackFactory callbackFactory = mock(AgentToolCallbackFactory.class);
        LongTermMemoryRecallService recallService = mock(LongTermMemoryRecallService.class);
        ChatRoutingProperties routing = new ChatRoutingProperties();
        AgentDTO config = AgentDTO.builder()
                .id("agent")
                .name("Agent")
                .systemPrompt("system")
                .chatOptions(AgentDTO.ChatOptions.builder().messageLength(20).tokenBudget(1000).build())
                .build();
        when(definitionLoader.load("agent")).thenReturn(new AgentDefinition(config));
        when(memoryLoader.load("session", config)).thenReturn(List.of(new UserMessage("older request")));
        when(fileSummaryResolver.resolve(config, "session")).thenReturn("");
        when(summaryResolver.resolve("session")).thenReturn("");
        when(callbackFactory.createCatalog(config)).thenReturn(List.of());
        when(recallService.recall("session", "summarize the selected policy")).thenReturn("");
        DefaultAgentRuntimeContextLoader loader = new DefaultAgentRuntimeContextLoader(
                TestPromptLoader.create(), definitionLoader, memoryLoader, fileSummaryResolver,
                summaryResolver, callbackFactory, recallService, routing);

        AgentRuntimeContext context = loader.load(
                "agent", "session", "summarize the selected policy",
                ContractTestSupport.contract("summarize the selected policy"));

        assertThat(context.memory()).extracting(Message::getText)
                .containsExactly("older request", "summarize the selected policy")
                .doesNotContain("2");
        verify(recallService).recall("session", "summarize the selected policy");
    }
}
