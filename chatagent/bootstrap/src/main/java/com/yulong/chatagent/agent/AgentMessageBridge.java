package com.yulong.chatagent.agent;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import com.yulong.chatagent.chat.routing.BufferedStreamingResponse;
import com.yulong.chatagent.chat.routing.LLMService;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/**
 * Agent 消息桥接接口。
 * <p>
 * Agent runtime 只产出 Spring AI Message；桥接层负责把这些消息转成数据库记录和 SSE 事件，
 * 让核心 ReAct 循环不直接依赖会话展示层。
 */
public interface AgentMessageBridge {
    /**
     * 持久化一条运行时消息，并推送给前端订阅端。
     *
     * @param chatSessionId 会话 ID
     * @param turnId 当前 turn ID
     * @param message Agent 产出的 assistant/tool 消息
     */
    void persistAndPublish(String chatSessionId, String turnId, Message message);

    /** Publishes a TOOL message that was already committed atomically with its journal row. */
    default void publishPersistedToolResponse(
            com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort.PersistedToolResponse persisted) {
        // Compatibility for test/minimal bridges; production bridge overrides this method.
    }

    /** Captures evidence already persisted with a TOOL response without consuming final-answer state. */
    default EvidenceSnapshot snapshotCurrentEvidence(String chatSessionId, String turnId) {
        return EvidenceSnapshot.empty();
    }

    /** Restores previously committed evidence into the current continuation turn. */
    default void restoreContinuationEvidence(String chatSessionId,
                                             String turnId,
                                             List<EvidenceSnapshot> evidence) {
        // Compatibility for test/minimal bridges.
    }

    record EvidenceSnapshot(
            List<com.yulong.chatagent.rag.model.CitationMetadata> citations,
            com.yulong.chatagent.rag.model.RetrievalOutcomeMetadata retrieval) {
        public EvidenceSnapshot {
            citations = citations == null ? List.of() : List.copyOf(citations);
        }

        public static EvidenceSnapshot empty() {
            return new EvidenceSnapshot(List.of(), null);
        }
    }

    /**
     * 执行最终回答的流式输出。
     *
     * @param chatSessionId 会话 ID
     * @param turnId 当前 turn ID
     * @param prompt 已清空工具的最终回答 Prompt
     * @param llmService LLM 路由服务
     * @param deepThinking 是否使用深度思考模型路由
     * @return 完整最终文本
     */
    String streamFinalResponse(String chatSessionId, String turnId, Prompt prompt, LLMService llmService, boolean deepThinking);

    default FinalStreamResult streamFinalResponseWithOutcome(
            String chatSessionId, String turnId, Prompt prompt,
            LLMService llmService, boolean deepThinking) {
        return new FinalStreamResult(
                FinalStreamStatus.COMPLETE,
                streamFinalResponse(chatSessionId, turnId, prompt, llmService, deepThinking));
    }

    enum FinalStreamStatus { COMPLETE, INTERRUPTED, TIMEOUT, PROVIDER_ERROR, INVALID_FINAL }

    record FinalStreamResult(FinalStreamStatus status, String content) {
        public boolean complete() { return status == FinalStreamStatus.COMPLETE; }
    }

    /**
     * 执行带工具的决策流，并把内容先作为临时 assistant 消息推给前端。
     * <p>
     * 如果模型最终产出 tool calls，临时消息会被删除并通过 TURN_ROLLBACK 通知前端撤回；
     * 如果没有 tool calls，这次流式输出就直接成为最终回答。
     *
     * @param chatSessionId 会话 ID
     * @param turnId 当前 turn ID
     * @param prompt 决策 Prompt
     * @param systemPrompt 路由时附加的决策系统提示词
     * @param tools 本轮可用工具
     * @param llmService LLM 路由服务
     * @return 缓冲后的流式响应，供 Agent loop 判断是否进入工具执行分支
     */
    BufferedStreamingResponse streamDecisionResponse(String chatSessionId,
                                                    String turnId,
                                                    Prompt prompt,
                                                    String systemPrompt,
                                                    List<ToolCallback> tools,
                                                    LLMService llmService);

    /**
     * 收集仅供单一运行时进行工具路由判断的决策响应，不创建用户可见消息。
     */
    BufferedStreamingResponse collectDecisionResponse(String chatSessionId,
                                                      String turnId,
                                                      Prompt prompt,
                                                      String systemPrompt,
                                                      List<ToolCallback> tools,
                                                      LLMService llmService);

}
