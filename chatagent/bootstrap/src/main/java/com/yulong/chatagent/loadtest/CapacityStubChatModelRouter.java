package com.yulong.chatagent.loadtest;

import com.yulong.chatagent.chat.ChatClientRegistry;
import com.yulong.chatagent.chat.ChatModelRouter;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * In-process stub {@link ChatModelRouter} active only under the
 * {@code capacity-test} profile.
 *
 * <p>Auxiliary callers (intent, memory extractor, summarizer, reranker,
 * ingestion) resolve a {@link ChatClient} by name through {@code ChatModelRouter}
 * and call it directly, bypassing {@code RoutingLLMService}. This stub returns a
 * cached {@link ChatClient} wrapping {@link CapacityStubChatModel} so none of those
 * auxiliary calls hit a blackholed provider under the profile.</p>
 *
 * The real planner must receive a structured response even if the assistant has no intent tree.
 */
@Profile("capacity-test")
@Primary
@Component
public class CapacityStubChatModelRouter extends ChatModelRouter {

    private final ChatClient stubChatClient;

    public CapacityStubChatModelRouter(ChatClientRegistry chatClientRegistry, CapacityTestProperties properties) {
        // The registry + default model satisfy the parent constructor; the stub
        // overrides route(...) regardless of the requested model id.
        super(chatClientRegistry, "glm-5.1");
        this.stubChatClient = ChatClient.create(new CapacityStubChatModel(
                properties.getMockTtftMs(), properties.getMockStreamTotalMs()));
    }

    @Override
    public ChatClient route(String requestedModel) {
        // Every auxiliary caller gets the same canned stub, regardless of the
        // model id it requested, so no provider HTTP is attempted.
        return stubChatClient;
    }
}
