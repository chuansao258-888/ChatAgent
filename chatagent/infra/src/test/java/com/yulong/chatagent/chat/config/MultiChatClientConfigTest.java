package com.yulong.chatagent.chat.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.openai.OpenAiAudioSpeechModel;
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiImageModel;
import org.springframework.ai.openai.OpenAiModerationModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MultiChatClientConfigTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldCallExactZaiCodingCompletionPathWithFixedVlmModel() throws Exception {
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/coding/paas/v4/chat/completions", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeCompletion(exchange);
        });
        server.start();

        ChatClient client = new MultiChatClientConfig().zaiGlm46vFlashChatClient(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/coding/paas/v4",
                "test-key",
                "/chat/completions",
                "glm-4.6v-flash",
                RestClient.builder(),
                WebClient.builder(),
                new DefaultResponseErrorHandler(),
                RetryTemplate.builder().maxAttempts(1).fixedBackoff(1).build(),
                ObservationRegistry.NOOP);

        assertThat(client.prompt("describe the image").call().content()).isEqualTo("ok");
        assertThat(requestPath).hasValue("/api/coding/paas/v4/chat/completions");
        assertThat(requestBody.get()).contains("\"model\":\"glm-4.6v-flash\"");
    }

    @Test
    void shouldCallExactZaiCodingCompletionPathWithGlm51Model() throws Exception {
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> contentLength = new AtomicReference<>();
        AtomicReference<String> transferEncoding = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/coding/paas/v4/chat/completions", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            contentLength.set(exchange.getRequestHeaders().getFirst("content-length"));
            transferEncoding.set(exchange.getRequestHeaders().getFirst("transfer-encoding"));
            writeCompletion(exchange);
        });
        server.start();

        ChatClient client = new MultiChatClientConfig().zaiCodingGlm51ChatClient(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/coding/paas/v4",
                "test-key",
                "/chat/completions",
                0.35,
                0.85,
                8192,
                RestClient.builder(),
                WebClient.builder(),
                new DefaultResponseErrorHandler(),
                RetryTemplate.builder().maxAttempts(1).fixedBackoff(1).build(),
                ObservationRegistry.NOOP,
                new ObjectMapper());

        assertThat(client.prompt("extract metadata").call().content()).isEqualTo("ok");
        assertThat(requestPath).hasValue("/api/coding/paas/v4/chat/completions");
        assertThat(requestBody.get())
                .contains("\"model\":\"glm-5.1\"")
                .contains("\"max_tokens\":8192")
                .contains("\"thinking\":{\"type\":\"disabled\"}");
        assertThat(contentLength.get()).isEqualTo(String.valueOf(
                requestBody.get().getBytes(StandardCharsets.UTF_8).length));
        assertThat(transferEncoding).hasValue(null);
    }

    @Test
    void shouldRegisterOnlyTheNamedOpenAiCompatibleChatClient() {
        new ApplicationContextRunner()
                .withUserConfiguration(TestDependencies.class, MultiChatClientConfig.class)
                .withPropertyValues(
                        "spring.ai.openai.base-url=http://127.0.0.1:1/api/coding/paas/v4",
                        "spring.ai.openai.api-key=test-key",
                        "spring.ai.openai.chat.completions-path=/chat/completions",
                        "spring.ai.openai.chat.options.model=glm-4.6v-flash")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("glm-4.6v-flash");
                    assertThat(context).hasBean("glm-5.1");
                    assertThat(context.getBeansOfType(OpenAiChatModel.class)).isEmpty();
                    assertThat(context.getBeansOfType(OpenAiEmbeddingModel.class)).isEmpty();
                    assertThat(context.getBeansOfType(OpenAiImageModel.class)).isEmpty();
                    assertThat(context.getBeansOfType(OpenAiAudioSpeechModel.class)).isEmpty();
                    assertThat(context.getBeansOfType(OpenAiAudioTranscriptionModel.class)).isEmpty();
                    assertThat(context.getBeansOfType(OpenAiModerationModel.class)).isEmpty();
                });
    }

    private static void writeCompletion(HttpExchange exchange) throws IOException {
        byte[] body = """
                {"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"glm-4.6v-flash","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDependencies {
        @Bean
        DeepSeekChatModel deepSeekChatModel() {
            DeepSeekApi api = mock(DeepSeekApi.class);
            return DeepSeekChatModel.builder()
                    .deepSeekApi(api)
                    .defaultOptions(DeepSeekChatOptions.builder().model("deepseek-v4-flash").build())
                    .observationRegistry(ObservationRegistry.NOOP)
                    .build();
        }

        @Bean
        RestClient.Builder restClientBuilder() {
            return RestClient.builder();
        }

        @Bean
        WebClient.Builder webClientBuilder() {
            return WebClient.builder();
        }

        @Bean
        ResponseErrorHandler responseErrorHandler() {
            return new DefaultResponseErrorHandler();
        }

        @Bean
        RetryTemplate retryTemplate() {
            return RetryTemplate.builder().maxAttempts(1).fixedBackoff(1).build();
        }

        @Bean
        ObservationRegistry observationRegistry() {
            return ObservationRegistry.NOOP;
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
