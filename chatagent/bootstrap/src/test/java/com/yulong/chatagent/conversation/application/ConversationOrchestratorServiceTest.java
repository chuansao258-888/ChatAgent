package com.yulong.chatagent.conversation.application;

import com.yulong.chatagent.agent.runtime.AgentSessionFileSummaryResolver;
import com.yulong.chatagent.conversation.event.ChatEventDispatcher;
import com.yulong.chatagent.conversation.model.SseMessage;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.conversation.model.request.CreateChatMessageRequest;
import com.yulong.chatagent.conversation.model.response.CreateChatMessageResponse;
import com.yulong.chatagent.conversation.model.vo.ChatSessionVO;
import com.yulong.chatagent.conversation.summary.ConversationTurnCompletionPublisher;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.intent.application.ConversationTurnPreparationService;
import com.yulong.chatagent.intent.application.IntentOperationalProperties;
import com.yulong.chatagent.intent.application.RecentVisibleTurn;
import com.yulong.chatagent.intent.application.TurnPreparationContext;
import com.yulong.chatagent.intent.application.TurnPreparationContextAssembler;
import com.yulong.chatagent.intent.application.TurnPreparationResult;
import com.yulong.chatagent.sse.SseService;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationOrchestratorServiceTest {

    private final ConversationOrchestratorService subject = new ConversationOrchestratorService(
            mock(ChatSessionFacadeService.class),
            mock(ChatSessionRepository.class),
            mock(ChatMessageFacadeService.class),
            mock(ConversationTurnPreparationService.class),
            mock(ChatEventDispatcher.class),
            mock(ConversationTurnCompletionPublisher.class),
            mock(SseService.class),
            mock(AgentSessionFileSummaryResolver.class),
            mock(TurnPreparationContextAssembler.class),
            TransactionOperations.withoutTransaction()
    );

    @Test
    void handleUserTurnShouldRejectNonCanonicalTurnId() {
        CreateChatMessageRequest request = CreateChatMessageRequest.builder()
                .sessionId("session-1")
                .turnId("turn:bad")
                .role(ChatMessageDTO.RoleType.USER)
                .content("hello")
                .build();

        assertThatThrownBy(() -> subject.handleUserTurn(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("turnId must be a canonical lowercase UUID");
    }

    @Test
    void shouldReuseLoadedHistoryForSanitizedTurnPreparation() {
        ChatSessionFacadeService sessionService = mock(ChatSessionFacadeService.class);
        ChatSessionRepository sessionRepository = mock(ChatSessionRepository.class);
        ChatMessageFacadeService messageService = mock(ChatMessageFacadeService.class);
        ConversationTurnPreparationService preparationService = mock(ConversationTurnPreparationService.class);
        ChatEventDispatcher dispatcher = mock(ChatEventDispatcher.class);
        AgentSessionFileSummaryResolver assetResolver = mock(AgentSessionFileSummaryResolver.class);
        TurnPreparationContextAssembler assembler = new TurnPreparationContextAssembler(new IntentOperationalProperties());
        ConversationOrchestratorService service = new ConversationOrchestratorService(
                sessionService, sessionRepository, messageService, preparationService, dispatcher,
                mock(ConversationTurnCompletionPublisher.class), mock(SseService.class),
                assetResolver, assembler, TransactionOperations.withoutTransaction());
        String turnId = "11111111-1111-1111-1111-111111111111";
        when(sessionService.getChatSession("session-1")).thenReturn(
                ChatSessionVO.builder().id("session-1").agentId("agent-1").build());
        when(sessionRepository.allocateNextTurnSeq("session-1")).thenReturn(2L);
        when(messageService.createChatMessage(any(CreateChatMessageRequest.class))).thenReturn(
                CreateChatMessageResponse.builder().chatMessageId("current").turnId(turnId).turnSeq(2L).build());
        when(messageService.getChatMessagesBySessionIdRecently("session-1", 12)).thenReturn(List.of(
                message("u1", "old-turn", 1L, ChatMessageDTO.RoleType.USER,
                        "visible question", true),
                message("a1", "old-turn", 2L, ChatMessageDTO.RoleType.ASSISTANT,
                        "visible answer", true),
                message("current", turnId, 4L, ChatMessageDTO.RoleType.USER,
                        "what about it?", false)));
        when(assetResolver.resolveForSession("session-1", "agent-1")).thenReturn("PDF");
        when(preparationService.prepare(any(TurnPreparationContext.class)))
                .thenReturn(TurnPreparationResult.direct("prepared"));
        when(sessionRepository.findById("session-1"))
                .thenReturn(ChatSessionDTO.builder().id("session-1").userId("user-1").build());

        service.handleUserTurn(CreateChatMessageRequest.builder()
                .sessionId("session-1").turnId(turnId).role(ChatMessageDTO.RoleType.USER)
                .content("what about it?").build());

        ArgumentCaptor<TurnPreparationContext> contextCaptor =
                ArgumentCaptor.forClass(TurnPreparationContext.class);
        verify(preparationService).prepare(contextCaptor.capture());
        assertThat(contextCaptor.getValue().recentVisibleTurns())
                .extracting(RecentVisibleTurn::text)
                .containsExactly("visible question", "visible answer")
                .doesNotContain("what about it?");
        assertThat(contextCaptor.getValue().sessionAssetSummary()).isEqualTo("PDF");
        verify(messageService, times(1)).getChatMessagesBySessionIdRecently("session-1", 12);
        // P3-07: the summary reuses the already-resolved agentId, so chat_session is read once per turn.
        verify(assetResolver, times(1)).resolveForSession("session-1", "agent-1");
        verify(sessionRepository, times(1)).findById("session-1");
    }

    @Test
    void shouldPersistAndPublishClarificationMetadataWithTheAssistantPrompt() {
        ChatSessionFacadeService sessionService = mock(ChatSessionFacadeService.class);
        ChatSessionRepository sessionRepository = mock(ChatSessionRepository.class);
        ChatMessageFacadeService messageService = mock(ChatMessageFacadeService.class);
        ConversationTurnPreparationService preparationService = mock(ConversationTurnPreparationService.class);
        SseService sseService = mock(SseService.class);
        ConversationOrchestratorService service = new ConversationOrchestratorService(
                sessionService, sessionRepository, messageService, preparationService,
                mock(ChatEventDispatcher.class), mock(ConversationTurnCompletionPublisher.class),
                sseService, mock(AgentSessionFileSummaryResolver.class),
                new TurnPreparationContextAssembler(new IntentOperationalProperties()),
                TransactionOperations.withoutTransaction());
        String turnId = "11111111-1111-1111-1111-111111111111";
        when(sessionService.getChatSession("session-1")).thenReturn(
                ChatSessionVO.builder().id("session-1").agentId("agent-1").build());
        when(sessionRepository.allocateNextTurnSeq("session-1")).thenReturn(1L);
        when(messageService.createChatMessage(any(CreateChatMessageRequest.class))).thenReturn(
                CreateChatMessageResponse.builder().chatMessageId("message-1")
                        .turnId(turnId).turnSeq(1L).build());
        when(messageService.getChatMessagesBySessionIdRecently("session-1", 12)).thenReturn(List.of(
                message("message-1", turnId, 1L, ChatMessageDTO.RoleType.USER, "route this", false)));
        ChatMessageDTO.MetaData metadata = ChatMessageDTO.MetaData.builder()
                .taskClarification(new ChatMessageDTO.TaskClarificationMetadata(
                        true, "clarification-1", "ROUTE_CHOICE", "PENDING",
                        List.of(new ChatMessageDTO.TaskClarificationChoiceView(
                                "c1", "Orders", "Order questions", "Business / Orders")), null))
                .build();
        when(preparationService.prepare(any())).thenReturn(
                TurnPreparationResult.direct("Please choose", metadata).withUserReplyMetadata(metadata));

        service.handleUserTurn(CreateChatMessageRequest.builder()
                .sessionId("session-1").turnId(turnId).role(ChatMessageDTO.RoleType.USER)
                .content("route this").build());

        ArgumentCaptor<CreateChatMessageRequest> saved =
                ArgumentCaptor.forClass(CreateChatMessageRequest.class);
        verify(messageService, times(2)).createChatMessage(saved.capture());
        CreateChatMessageRequest assistant = saved.getAllValues().stream()
                .filter(request -> request.getRole() == ChatMessageDTO.RoleType.ASSISTANT)
                .findFirst().orElseThrow();
        assertThat(assistant.getMetadata().getTaskClarification().clarificationId())
                .isEqualTo("clarification-1");
        verify(messageService).updateChatMessage(
                org.mockito.ArgumentMatchers.eq("message-1"),
                org.mockito.ArgumentMatchers.argThat(update -> update.getMetadata() == metadata));

        ArgumentCaptor<SseMessage> events = ArgumentCaptor.forClass(SseMessage.class);
        verify(sseService, times(2)).publish(org.mockito.ArgumentMatchers.eq("session-1"), events.capture());
        assertThat(events.getAllValues()).anySatisfy(event -> assertThat(
                event.getPayload().getMessage().getMetadata().getTaskClarification().choices())
                .extracting(ChatMessageDTO.TaskClarificationChoiceView::choiceId)
                .containsExactly("c1"));
    }

    @Test
    void shouldFinalizeResolvedDirectClarificationOnlyAfterPersistingTheReply() {
        ChatSessionFacadeService sessionService = mock(ChatSessionFacadeService.class);
        ChatSessionRepository sessionRepository = mock(ChatSessionRepository.class);
        ChatMessageFacadeService messageService = mock(ChatMessageFacadeService.class);
        ConversationTurnPreparationService preparationService = mock(ConversationTurnPreparationService.class);
        ConversationTurnCompletionPublisher completionPublisher =
                mock(ConversationTurnCompletionPublisher.class);
        ConversationOrchestratorService service = new ConversationOrchestratorService(
                sessionService, sessionRepository, messageService, preparationService,
                mock(ChatEventDispatcher.class), completionPublisher, mock(SseService.class),
                mock(AgentSessionFileSummaryResolver.class),
                new TurnPreparationContextAssembler(new IntentOperationalProperties()),
                TransactionOperations.withoutTransaction());
        String turnId = "22222222-2222-2222-2222-222222222222";
        when(sessionService.getChatSession("session-1")).thenReturn(
                ChatSessionVO.builder().id("session-1").agentId("agent-1").build());
        when(sessionRepository.allocateNextTurnSeq("session-1")).thenReturn(1L);
        when(messageService.createChatMessage(any(CreateChatMessageRequest.class))).thenReturn(
                CreateChatMessageResponse.builder().chatMessageId("message-1")
                        .turnId(turnId).turnSeq(1L).build());
        when(messageService.getChatMessagesBySessionIdRecently("session-1", 12)).thenReturn(List.of(
                message("message-1", turnId, 1L, ChatMessageDTO.RoleType.USER, "choice", false)));
        when(preparationService.prepare(any())).thenReturn(
                TurnPreparationResult.direct("resolved system reply")
                        .withResolvedClarification("clarification-1"));

        service.handleUserTurn(CreateChatMessageRequest.builder()
                .sessionId("session-1").turnId(turnId).role(ChatMessageDTO.RoleType.USER)
                .content("choice").build());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                messageService, completionPublisher, preparationService);
        order.verify(messageService, times(2)).createChatMessage(any(CreateChatMessageRequest.class));
        order.verify(completionPublisher).publishCompletedTurn("session-1", turnId);
        order.verify(preparationService)
                .finalizeClarificationDispatch("session-1", "clarification-1");
    }

    private ChatMessageDTO message(String id, String turnId, Long seq,
                                   ChatMessageDTO.RoleType role, String content,
                                   boolean completed) {
        return ChatMessageDTO.builder()
                .id(id).turnId(turnId).seqNo(seq).role(role).content(content)
                .turnCompleted(completed)
                .build();
    }
}
