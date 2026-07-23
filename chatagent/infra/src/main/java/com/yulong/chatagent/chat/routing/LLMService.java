package com.yulong.chatagent.chat.routing;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.Disposable;

import java.util.List;

/**
 * LLM 路由服务的业务接口。
 *
 * <p>同步方法用于 Agent 内部需要完整 ChatResponse 的场景；
 * 流式方法用于真实回复和首包探测场景，返回 Disposable 让调用方可以取消正在进行的流。
 * 所有 {@code deepThinking} 参数只表示 provider reasoning capability，不选择 Agent runtime。</p>
 */
public interface LLMService {

    // 旧同步路由入口已停用：当前 Agent runtime 统一走流式路由，
    // 由 streamDecisionWithRouting 收集完整 ChatResponse，或由 streamChat 直接推送最终回答。
    // ChatResponse chatWithRouting(Prompt prompt, String systemPrompt, List<ToolCallback> tools);

    /** 流式决策调用：内部先走流式路由，再收集成 BufferedStreamingResponse；provider reasoning 默认关闭。 */
    default BufferedStreamingResponse streamDecisionWithRouting(Prompt prompt, String systemPrompt, List<ToolCallback> tools) {
        return streamDecisionWithRouting(prompt, systemPrompt, tools, false);
    }

    /** 带外部回调的流式决策调用；collector 和 callback 同时收流，provider reasoning 默认关闭。 */
    default BufferedStreamingResponse streamDecisionWithRouting(Prompt prompt,
                                                                String systemPrompt,
                                                                List<ToolCallback> tools,
                                                                StreamCallback callback) {
        return streamDecisionWithRouting(prompt, systemPrompt, tools, callback, false);
    }

    /** 流式决策调用，显式指定 provider reasoning capability；该参数不选择 Agent runtime。 */
    BufferedStreamingResponse streamDecisionWithRouting(Prompt prompt, String systemPrompt,
                                                        List<ToolCallback> tools, boolean deepThinking);

    /** 带外部回调的流式决策调用，显式指定 provider reasoning capability。 */
    BufferedStreamingResponse streamDecisionWithRouting(Prompt prompt, String systemPrompt,
                                                        List<ToolCallback> tools,
                                                        StreamCallback callback, boolean deepThinking);

    /** 真实流式聊天入口；deepThinking 仅控制 provider reasoning，Disposable 用于超时或取消。 */
    Disposable streamChat(Prompt prompt, boolean deepThinking, StreamCallback callback);
}
