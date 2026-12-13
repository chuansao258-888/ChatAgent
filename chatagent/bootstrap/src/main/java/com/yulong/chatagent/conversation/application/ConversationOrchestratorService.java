package com.yulong.chatagent.conversation.application;

import com.yulong.chatagent.agent.runtime.AgentSessionFileSummaryResolver;
import com.yulong.chatagent.conversation.application.model.ConversationTurnContext;
import com.yulong.chatagent.conversation.event.ChatEvent;
import com.yulong.chatagent.conversation.event.ChatEventDispatcher;
import com.yulong.chatagent.conversation.model.SseMessage;
import com.yulong.chatagent.conversation.model.request.CreateChatMessageRequest;
import com.yulong.chatagent.conversation.model.request.UpdateChatMessageRequest;
import com.yulong.chatagent.conversation.model.response.CreateChatMessageResponse;
import com.yulong.chatagent.conversation.model.vo.ChatMessageVO;
import com.yulong.chatagent.conversation.model.vo.ChatSessionVO;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.conversation.summary.ConversationTurnCompletionPublisher;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.intent.application.ConversationTurnPreparationService;
import com.yulong.chatagent.intent.application.TurnPreparationResult;
import com.yulong.chatagent.intent.application.TurnPreparationContext;
import com.yulong.chatagent.intent.application.TurnPreparationContextAssembler;
import com.yulong.chatagent.sse.SseService;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 单轮用户输入的会话编排器。
 * <p>
 * 这是 conversation 模块最核心的主服务，位于：
 * <ul>
 *     <li>上游同步 HTTP 入口；</li>
 *     <li>下游异步 Agent runtime；</li>
 *     <li>中间的意图准备、direct reply 分流和事件派发。</li>
 * </ul>
 * 它做的不是“生成回答”，而是把一次用户输入稳定地组织成一个 turn：
 * 校验请求、保存用户消息、验证上下文一致性、执行 prepare，然后决定是直接回复还是派发 ChatEvent。
 * <p>
 * 由于 prepare 可能触发 Redis 澄清查询或 Planner LLM 调用，入口链路被拆成两段短事务：
 * 事务 A 只负责 turn 上下文装配，prepare 在事务外执行，事务 B 只负责最终落库与派发。
 */
@Service
@Slf4j
public class ConversationOrchestratorService {
    private static final int RECENT_HISTORY_LIMIT = 12;
    private static final Pattern TURN_ID_PATTERN = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    );

    private final ChatSessionFacadeService chatSessionFacadeService;
    private final ChatSessionRepository chatSessionRepository;
    private final ChatMessageFacadeService chatMessageFacadeService;
    private final ConversationTurnPreparationService conversationTurnPreparationService;
    private final ChatEventDispatcher chatEventDispatcher;
    private final ConversationTurnCompletionPublisher conversationTurnCompletionPublisher;
    private final SseService sseService;
    private final AgentSessionFileSummaryResolver sessionAssetSummaryResolver;
    private final TurnPreparationContextAssembler turnPreparationContextAssembler;
    private final TransactionOperations transactionOperations;

    public ConversationOrchestratorService(ChatSessionFacadeService chatSessionFacadeService,
                                           ChatSessionRepository chatSessionRepository,
                                           ChatMessageFacadeService chatMessageFacadeService,
                                           ConversationTurnPreparationService conversationTurnPreparationService,
                                           ChatEventDispatcher chatEventDispatcher,
                                           ConversationTurnCompletionPublisher conversationTurnCompletionPublisher,
                                           SseService sseService,
                                           AgentSessionFileSummaryResolver sessionAssetSummaryResolver,
                                           TurnPreparationContextAssembler turnPreparationContextAssembler,
                                           TransactionOperations transactionOperations) {
        this.chatSessionFacadeService = chatSessionFacadeService;
        this.chatSessionRepository = chatSessionRepository;
        this.chatMessageFacadeService = chatMessageFacadeService;
        this.conversationTurnPreparationService = conversationTurnPreparationService;
        this.chatEventDispatcher = chatEventDispatcher;
        this.conversationTurnCompletionPublisher = conversationTurnCompletionPublisher;
        this.sseService = sseService;
        this.sessionAssetSummaryResolver = sessionAssetSummaryResolver;
        this.turnPreparationContextAssembler = turnPreparationContextAssembler;
        this.transactionOperations = transactionOperations;
    }

    /**
     * 处理一次用户输入，并启动后续对话流程。
     *
     * @param request 用户消息创建请求
     * @return 已创建的用户侧消息记录
     */
    public CreateChatMessageResponse handleUserTurn(CreateChatMessageRequest request) {
        // 入口编排拆成两段短事务，中间夹一段事务外的 prepare：
        // 事务 A：会话绑定、序号分配、用户消息落库、最近历史与附件摘要读取；
        // 事务外：意图准备（可能触发 Redis 澄清查询或 Planner LLM 调用）；
        // 事务 B：消息更新、direct reply 落库或 ChatEvent/Outbox 派发。
        validateRequest(request);
        CreateChatMessageRequest normalizedRequest = normalizeRequest(request);

        TurnSetup setup = transactionOperations.execute(status -> loadTurnSetup(normalizedRequest));

        TurnPreparationResult preparationResult = prepareTurn(setup);

        ChatMessageVO directReplyMessage = transactionOperations.execute(
                status -> persistPreparedTurn(setup, preparationResult));

        // 事务 B 提交后才允许 SSE 推送和澄清指针清理，避免回滚后前端收到不可达状态。
        publishPreparedTurnCommitted(setup, preparationResult, directReplyMessage);

        return setup.turnContext().createdUserMessage();
    }

    private void validateRequest(CreateChatMessageRequest request) {
        // 对话入口只接受 USER 消息；assistant/tool/system 消息只能由后端运行时创建。
        Assert.notNull(request, "CreateChatMessageRequest must not be null");
        request.rejectRetiredFields();
        Assert.hasText(request.getSessionId(), "SessionId must not be empty");
        Assert.hasText(request.getContent(), "Content must not be empty");
        Assert.notNull(request.getRole(), "Role must not be null");
        if (request.getRole() != ChatMessageDTO.RoleType.USER) {
            throw new BizException("Conversation entrypoint only accepts user messages");
        }
        if (StringUtils.hasText(request.getTurnId())
                && !TURN_ID_PATTERN.matcher(request.getTurnId().trim()).matches()) {
            throw new BizException("turnId must be a canonical lowercase UUID");
        }
    }

    /**
     * 短事务 A：只持有会话行锁和数据库连接完成必要的读写，返回后续步骤所需的稳定上下文。
     */
    private TurnSetup loadTurnSetup(CreateChatMessageRequest request) {
        // turnId 是整轮对话的稳定关联键，后续 assistant/tool 消息、SSE、metrics 都靠它串起来。
        ChatSessionVO chatSession = chatSessionFacadeService.getChatSession(request.getSessionId());
        String resolvedAgentId = requireAgentId(chatSession, request.getSessionId());
        // userId 在事务 A 一次性读取，事务 B 派发时无需再回查 chat_session。
        String sessionUserId = resolveSessionUserId(request.getSessionId());

        Long turnSeq = chatSessionRepository.allocateNextTurnSeq(request.getSessionId());
        if (turnSeq == null || turnSeq <= 0L) {
            throw new BizException("Failed to allocate turn sequence for session: " + request.getSessionId());
        }
        CreateChatMessageRequest sequencedRequest = withTurnSeq(request, turnSeq);

        // 先保存用户消息，再读取最近历史，确保当前输入也进入 Agent 的 L1 记忆候选。
        CreateChatMessageResponse createdMessage = chatMessageFacadeService.createChatMessage(sequencedRequest);
        List<ChatMessageDTO> recentHistory = loadRecentHistory(sequencedRequest.getSessionId());
        // 复用本事务已解析出的 agentId，避免资源摘要再次回查 chat_session。
        String sessionAssetSummary = sessionAssetSummaryResolver.resolveForSession(
                sequencedRequest.getSessionId(), resolvedAgentId);

        ConversationTurnContext turnContext = new ConversationTurnContext(
                sequencedRequest,
                chatSession,
                createdMessage,
                recentHistory,
                sessionAssetSummary
        );
        verifyTurnContext(turnContext);

        log.info("Conversation turn context built: sessionId={}, agentId={}, userMessageId={}, turnSeq={}, recentHistorySize={}",
                sequencedRequest.getSessionId(),
                resolvedAgentId,
                createdMessage.getChatMessageId(),
                turnSeq,
                recentHistory.size());

        return new TurnSetup(turnContext, resolvedAgentId, sessionUserId);
    }

    /**
     * 事务外：意图准备会做分类、查询改写和澄清判断。澄清类结果会直接回复，不进入 Agent runtime。
     * 该步骤可能访问 Redis 或调用 Planner LLM，因此绝不能在数据库事务内执行。
     */
    private TurnPreparationResult prepareTurn(TurnSetup setup) {
        ConversationTurnContext turnContext = setup.turnContext();
        TurnPreparationContext preparationContext = turnPreparationContextAssembler.assemble(
                setup.resolvedAgentId(),
                turnContext.request().getSessionId(),
                turnContext.request().getContent(),
                turnContext.createdUserMessage().getChatMessageId(),
                turnContext.recentHistory(),
                turnContext.sessionAssetSummary(),
                turnContext.request().getMetadata()
        );
        return conversationTurnPreparationService.prepare(preparationContext);
    }

    /**
     * 短事务 B：把 prepare 的结论原子地落库与派发。
     *
     * @return direct reply 的待推送消息；正常派发时返回 {@code null}
     */
    private ChatMessageVO persistPreparedTurn(TurnSetup setup, TurnPreparationResult preparationResult) {
        ConversationTurnContext turnContext = setup.turnContext();
        if (preparationResult.userReplyMetadata() != null) {
            UpdateChatMessageRequest update = new UpdateChatMessageRequest();
            update.setMetadata(preparationResult.userReplyMetadata());
            chatMessageFacadeService.updateChatMessage(
                    turnContext.createdUserMessage().getChatMessageId(), update);
        }
        if (preparationResult.isDirectReply()) {
            // 直接回复通常来自系统澄清或路由层决策，仍然要落库；SSE 推送留到事务提交之后。
            ChatMessageVO messageVo = persistDirectReply(turnContext, preparationResult);
            conversationTurnCompletionPublisher.publishCompletedTurn(
                    turnContext.request().getSessionId(),
                    turnContext.request().getTurnId()
            );
            return messageVo;
        }

        // 非直接回复时，这一层并不直接调用 ChatAgent.run()。
        // 它只把本轮最小运行快照包装成 ChatEvent，交给后续异步执行链处理。
        // Outbox 写入与业务事务保持原子，提交后由 afterCommit 钩子立即投递。
        chatEventDispatcher.dispatch(
                new ChatEvent(
                        setup.resolvedAgentId(),
                        turnContext.request().getSessionId(),
                        turnContext.request().getTurnId(),
                        turnContext.request().getTurnSeq(),
                        turnContext.createdUserMessage().getChatMessageId(),
                        turnContext.request().getContent(),
                        turnContext.historySize(),
                        setup.sessionUserId(),
                        preparationResult.executionContract(),
                        preparationResult.dispatchIdempotencyKey()
                )
        );
        return null;
    }

    /**
     * 事务 B 提交后：只有成功提交才推送 direct reply SSE、清理澄清指针。
     */
    private void publishPreparedTurnCommitted(TurnSetup setup,
                                              TurnPreparationResult preparationResult,
                                              ChatMessageVO directReplyMessage) {
        String sessionId = setup.turnContext().request().getSessionId();
        if (preparationResult.isDirectReply()) {
            pushDirectReply(sessionId, directReplyMessage);
        }
        if (StringUtils.hasText(preparationResult.resolvedClarificationId())) {
            conversationTurnPreparationService.finalizeClarificationDispatch(
                    sessionId, preparationResult.resolvedClarificationId());
        }
    }

    private ChatMessageVO persistDirectReply(ConversationTurnContext turnContext,
                                             TurnPreparationResult preparationResult) {
        // direct reply 由编排层直接产生，不经过 Agent runtime，也不存在 token 级流式过程。
        // 但为了让前端协议统一，仍然要持久化一条 ASSISTANT 消息，并在提交后推送 SSE。
        String sessionId = turnContext.request().getSessionId();
        String turnId = turnContext.request().getTurnId();
        Long turnSeq = turnContext.request().getTurnSeq();
        CreateChatMessageResponse savedMessage = chatMessageFacadeService.createChatMessage(
                CreateChatMessageRequest.builder()
                        .sessionId(sessionId)
                        .turnId(turnId)
                        .turnSeq(turnSeq)
                        .role(ChatMessageDTO.RoleType.ASSISTANT)
                        .content(preparationResult.directReply())
                        .metadata(preparationResult.directReplyMetadata())
                        .build()
        );

        return ChatMessageVO.builder()
                .id(savedMessage.getChatMessageId())
                .sessionId(sessionId)
                .turnId(turnId)
                .turnSeq(turnSeq)
                .role(ChatMessageDTO.RoleType.ASSISTANT)
                .content(preparationResult.directReply())
                .metadata(preparationResult.directReplyMetadata())
                .build();
    }

    private void pushDirectReply(String sessionId, ChatMessageVO messageVo) {
        sseService.publish(sessionId, SseMessage.builder()
                .type(SseMessage.Type.AI_GENERATED_CONTENT)
                .payload(SseMessage.Payload.builder()
                        .message(messageVo)
                        .build())
                .build());

        sseService.publish(sessionId, SseMessage.builder()
                .type(SseMessage.Type.AI_DONE)
                .payload(SseMessage.Payload.builder()
                        .done(true)
                        .build())
                .build());
    }

    private void verifyTurnContext(ConversationTurnContext turnContext) {
        // 如果保存后读回的最近历史不包含当前用户消息，Agent 会拿不到最新输入，必须立即失败。
        boolean containsCreatedMessage = turnContext.recentHistory().stream()
                .anyMatch(message -> turnContext.createdUserMessage().getChatMessageId().equals(message.getId()));
        if (!containsCreatedMessage) {
            throw new BizException("Failed to reload recent history after persisting user message");
        }
    }

    private List<ChatMessageDTO> loadRecentHistory(String sessionId) {
        // recent history 只取最近窗口，供后续上下文检查和 Agent memory 候选使用，
        // 这里不做完整会话历史加载。
        return chatMessageFacadeService.getChatMessagesBySessionIdRecently(sessionId, RECENT_HISTORY_LIMIT);
    }

    private CreateChatMessageRequest normalizeRequest(CreateChatMessageRequest request) {
        // 前端可以传入 turnId；没有传时后端生成，保证一次用户输入有唯一 turn。
        String turnId = request.getTurnId();
        if (turnId == null || turnId.isBlank()) {
            turnId = UUID.randomUUID().toString();
        } else {
            turnId = turnId.trim();
        }
        return CreateChatMessageRequest.builder()
                .sessionId(request.getSessionId().trim())
                .turnId(turnId)
                .turnSeq(null)
                .role(request.getRole())
                .content(request.getContent().trim())
                .metadata(request.getMetadata())
                .build();
    }

    private CreateChatMessageRequest withTurnSeq(CreateChatMessageRequest request, Long turnSeq) {
        return CreateChatMessageRequest.builder()
                .sessionId(request.getSessionId())
                .turnId(request.getTurnId())
                .turnSeq(turnSeq)
                .role(request.getRole())
                .content(request.getContent())
                .metadata(request.getMetadata())
                .build();
    }

    private String requireAgentId(ChatSessionVO chatSession, String sessionId) {
        if (chatSession == null) {
            throw new BizException("Chat session not found: " + sessionId);
        }
        String agentId = chatSession.getAgentId();
        if (agentId == null || agentId.isBlank()) {
            throw new BizException("Chat session is missing its internal assistant binding: " + sessionId);
        }
        return agentId;
    }

    private String resolveSessionUserId(String sessionId) {
        // userId 对会话编排层来说不是强依赖，但进入异步 Agent 执行后，
        // toolContext、审计、指标等场景都可能需要它，因此这里尽量提前补齐。
        ChatSessionDTO chatSession = chatSessionRepository.findById(sessionId);
        return chatSession == null ? null : chatSession.getUserId();
    }

    /** 事务 A 装配出的稳定上下文，避免事务 B 再次读取会话或推断 agentId。 */
    private record TurnSetup(ConversationTurnContext turnContext,
                             String resolvedAgentId,
                             String sessionUserId) {
    }
}