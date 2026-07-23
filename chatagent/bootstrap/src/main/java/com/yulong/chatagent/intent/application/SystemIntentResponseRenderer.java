package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import com.yulong.chatagent.agent.runtime.contract.IntentNodeBinding;

/**
 * SYSTEM 意图的直答渲染器。
 *
 * SYSTEM 意图不会进入 AgentRuntime，也不会走工具/知识库；
 * ConversationTurnPreparationService 识别到 SYSTEM 后，会直接调用这里生成回复。
 */
@Component
public class SystemIntentResponseRenderer {

    private final PromptLoader promptLoader;

    public SystemIntentResponseRenderer(PromptLoader promptLoader) {
        this.promptLoader = promptLoader;
    }

    public String render(IntentNodeBinding binding, String userInput) {
        if (binding == null) {
            return userInput;
        }
        String template = binding.systemPromptOverride();
        if (!StringUtils.hasText(template)) {
            return promptLoader.load(PromptConstants.FALLBACK_SYSTEM_INTENT);
        }
        return template
                .replace("{{userInput}}", userInput == null ? "" : userInput)
                .replace("{{intentPath}}", binding.pathLabel() == null ? "" : binding.pathLabel());
    }
}
