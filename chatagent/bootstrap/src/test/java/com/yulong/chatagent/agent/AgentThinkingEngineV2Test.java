package com.yulong.chatagent.agent;

import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.chat.routing.LLMService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentThinkingEngineV2Test {

    @Test
    void toolDecisionWithoutAllowedCallbackMustNotEnterFinalStream() {
        ChatMemory memory = mock(ChatMemory.class);
        AgentMessageBridge bridge = mock(AgentMessageBridge.class);
        when(memory.get("session")).thenReturn(List.of(new UserMessage("send the notice")));
        AgentThinkingEngine engine = new AgentThinkingEngine(
                TestPromptLoader.create(),
                mock(LLMService.class),
                mock(ChatOptions.class),
                List.of(),
                "",
                "",
                "turn",
                bridge,
                2,
                ContractTestSupport.contract("send the notice"),
                List.of(),
                false);

        var response = engine.think(memory, "session");

        assertThat(response.hasToolCalls()).isFalse();
        verifyNoInteractions(bridge);
    }
}
