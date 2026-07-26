package com.yulong.chatagent.chat;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.ResponseFormat;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatModelRouterTest {

    @Test
    void shouldRouteRequestedModelWhenSupported() {
        ChatClientRegistry registry = mock(ChatClientRegistry.class);
        ChatClient chatClient = mock(ChatClient.class);
        when(registry.supports("glm-4.6")).thenReturn(true);
        when(registry.getRequired("glm-4.6")).thenReturn(chatClient);

        ChatModelRouter router = new ChatModelRouter(registry, "deepseek-v4-flash");

        ChatClient routed = router.route("glm-4.6");

        assertThat(routed).isSameAs(chatClient);
    }

    @Test
    void shouldFallbackToDefaultModelWhenRequestIsBlank() {
        ChatClientRegistry registry = mock(ChatClientRegistry.class);
        ChatClient chatClient = mock(ChatClient.class);
        when(registry.getRequired("deepseek-v4-flash")).thenReturn(chatClient);

        ChatModelRouter router = new ChatModelRouter(registry, "deepseek-v4-flash");

        ChatClient routed = router.route(" ");

        assertThat(routed).isSameAs(chatClient);
    }

    @Test
    void shouldFailFastForUnsupportedModel() {
        ChatClientRegistry registry = mock(ChatClientRegistry.class);
        when(registry.supports("unknown-model")).thenReturn(false);
        when(registry.availableModels()).thenReturn(Set.of("deepseek-v4-flash", "glm-4.6"));

        ChatModelRouter router = new ChatModelRouter(registry, "deepseek-v4-flash");

        assertThatThrownBy(() -> router.route("unknown-model"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unsupported chat model: unknown-model")
                .hasMessageContaining("deepseek-v4-flash");
    }

    @Test
    void shouldMapJsonObjectIntentOnlyForDeepSeek() {
        ChatModelRouter router = new ChatModelRouter(mock(ChatClientRegistry.class), "glm-4.6");
        ChatOptions neutral = ChatOptions.builder().temperature(0.0).maxTokens(1536).build();

        ChatOptions deepSeek = router.adaptOptions(
                "deepseek-v4-flash", neutral, ChatModelRouter.OutputIntent.JSON_OBJECT);
        ChatOptions other = router.adaptOptions(
                "glm-4.6", neutral, ChatModelRouter.OutputIntent.JSON_OBJECT);

        assertThat(deepSeek).isInstanceOf(DeepSeekChatOptions.class);
        assertThat(((DeepSeekChatOptions) deepSeek).getResponseFormat().getType())
                .isEqualTo(ResponseFormat.Type.JSON_OBJECT);
        assertThat(deepSeek.getTemperature()).isZero();
        assertThat(deepSeek.getMaxTokens()).isEqualTo(1536);
        assertThat(other).isSameAs(neutral);
    }
}
