package com.yulong.chatagent.chat.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.lang.reflect.Field;
import java.util.Map;

@Configuration
/**
 * Declares named {@link ChatClient} beans for every supported chat model.
 *
 * <p>The bean names are used as routing keys by {@code ChatModelRouter}.</p>
 *
 * <p>中文说明：这里把多个具体模型注册成不同名字的 ChatClient Bean。
 * chat.routing.candidates[].spring-client-key 最终就是拿这些 Bean 名称去 ChatClientRegistry 查。</p>
 */
public class MultiChatClientConfig {
    /**
     * Creates the default DeepSeek chat client (deepseek-v4-flash).
     * Used internally for summarization, intent classification, and other non-routing tasks.
     *
     * @param deepSeekChatModel DeepSeek Spring AI model (auto-configured)
     * @return named chat client bean
     */
    @Bean("deepseek-v4-flash")
    public ChatClient deepSeekV4FlashChatClient(DeepSeekChatModel deepSeekChatModel) {
        // 直接包装 Spring AI 自动配置出来的默认 DeepSeekChatModel。
        return ChatClient.create(deepSeekChatModel);
    }

    /**
     * Creates the DeepSeek v4 pro chat client (deepseek-v4-pro).
     * Extracts the shared {@link DeepSeekApi} from the auto-configured model
     * and creates a new model instance with the "deepseek-v4-pro" model override.
     *
     * @param deepSeekChatModel auto-configured DeepSeek model (used as API source)
     * @param observationRegistry Micrometer observation registry
     * @return named chat client bean
     */
    @Bean("deepseek-v4-pro")
    public ChatClient deepSeekV4ProChatClient(DeepSeekChatModel deepSeekChatModel,
                                               ObservationRegistry observationRegistry) {
        // 复用自动配置模型里的 DeepSeekApi，避免重新读取 api-key/base-url/webClient 等底层配置。
        DeepSeekApi deepSeekApi = extractField(deepSeekChatModel, "deepSeekApi", DeepSeekApi.class);
        DeepSeekChatOptions options = DeepSeekChatOptions.builder()
                .model("deepseek-v4-pro")
                .maxTokens(8192)
                .build();
        // 新建一个默认 model=deepseek-v4-pro 的 DeepSeekChatModel，再包装成独立 ChatClient Bean。
        DeepSeekChatModel proModel = DeepSeekChatModel.builder()
                .deepSeekApi(deepSeekApi)
                .defaultOptions(options)
                .observationRegistry(observationRegistry)
                .build();
        return ChatClient.create(proModel);
    }

    /**
     * Creates the Z.AI multimodal chat client (glm-4.6v-flash).
     *
     * @param observationRegistry Micrometer observation registry
     * @param retryTemplate shared Spring AI retry policy
     * @param responseErrorHandler shared Spring AI response classification
     * @return named chat client bean
     */
    @Bean("glm-4.6v-flash")
    public ChatClient zaiGlm46vFlashChatClient(
            @Value("${spring.ai.openai.base-url}") String baseUrl,
            @Value("${spring.ai.openai.api-key}") String apiKey,
            @Value("${spring.ai.openai.chat.completions-path:/chat/completions}") String completionsPath,
            @Value("${spring.ai.openai.chat.options.model:glm-4.6v-flash}") String modelId,
            RestClient.Builder restClientBuilder,
            WebClient.Builder webClientBuilder,
            ResponseErrorHandler responseErrorHandler,
            RetryTemplate retryTemplate,
            ObservationRegistry observationRegistry) {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .completionsPath(completionsPath)
                .restClientBuilder(fixedLengthRestClient(restClientBuilder))
                .webClientBuilder(webClientBuilder)
                .responseErrorHandler(responseErrorHandler)
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(modelId)
                        .build())
                .retryTemplate(retryTemplate)
                .observationRegistry(observationRegistry)
                .build();
        return ChatClient.create(model);
    }

    /**
     * Creates the Z.AI coding-plan GLM-5.1 chat client through the OpenAI-compatible API.
     *
     * @return named chat client bean
     */
    @Bean("glm-5.1")
    public ChatClient zaiCodingGlm51ChatClient(
            @Value("${spring.ai.openai.base-url}") String baseUrl,
            @Value("${spring.ai.openai.api-key}") String apiKey,
            @Value("${spring.ai.openai.chat.completions-path:/chat/completions}") String completionsPath,
            @Value("${spring.ai.anthropic.chat.options.temperature:0.35}") double temperature,
            @Value("${spring.ai.anthropic.chat.options.top-p:0.85}") double topP,
            @Value("${spring.ai.anthropic.chat.options.max-tokens:8192}") int maxTokens,
            RestClient.Builder restClientBuilder,
            WebClient.Builder webClientBuilder,
            ResponseErrorHandler responseErrorHandler,
            RetryTemplate retryTemplate,
            ObservationRegistry observationRegistry,
            ObjectMapper objectMapper) {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .completionsPath(completionsPath)
                .restClientBuilder(zaiGlmRestClient(restClientBuilder, objectMapper))
                .webClientBuilder(webClientBuilder)
                .responseErrorHandler(responseErrorHandler)
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model("glm-5.1")
                        .temperature(temperature)
                        .topP(topP)
                        .maxTokens(maxTokens)
                        .build())
                .retryTemplate(retryTemplate)
                .observationRegistry(observationRegistry)
                .build();
        return ChatClient.create(model);
    }

    private static RestClient.Builder fixedLengthRestClient(RestClient.Builder builder) {
        return builder.clone().requestInterceptor((request, body, execution) -> {
            request.getHeaders().remove(HttpHeaders.TRANSFER_ENCODING);
            request.getHeaders().setContentLength(body.length);
            return execution.execute(request, body);
        });
    }

    private static RestClient.Builder zaiGlmRestClient(RestClient.Builder builder, ObjectMapper objectMapper) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setOutputStreaming(false);
        requestFactory.setConnectTimeout(30_000);
        requestFactory.setReadTimeout(180_000);
        return builder.clone()
                .requestFactory(requestFactory)
                .requestInterceptor((request, body, execution) -> {
            byte[] effectiveBody;
            try {
                ObjectNode payload = (ObjectNode) objectMapper.readTree(body);
                payload.set("thinking", objectMapper.valueToTree(Map.of("type", "disabled")));
                effectiveBody = objectMapper.writeValueAsBytes(payload);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to prepare Z.AI GLM request", e);
            }
            request.getHeaders().remove(HttpHeaders.TRANSFER_ENCODING);
            request.getHeaders().setContentLength(effectiveBody.length);
            return execution.execute(request, effectiveBody);
        });
    }

    @SuppressWarnings("SameParameterValue")
    private static <T> T extractField(Object target, String fieldName, Class<T> type) {
        try {
            // 反射读取 Spring AI 模型里的私有 API 字段，例如 deepSeekApi。
            // 这样新建派生模型时能复用自动配置好的底层客户端。
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return type.cast(field.get(target));
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new IllegalStateException(
                    "Failed to extract " + fieldName + " from " + target.getClass().getSimpleName(), e);
        }
    }
}
