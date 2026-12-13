package com.yulong.chatagent.conversation.application;

import com.yulong.chatagent.agent.runtime.AgentSessionFileSummaryResolver;
import com.yulong.chatagent.conversation.event.ChatEvent;
import com.yulong.chatagent.conversation.event.ChatEventDispatcher;
import com.yulong.chatagent.conversation.model.SseMessage;
import com.yulong.chatagent.conversation.model.request.CreateChatMessageRequest;
import com.yulong.chatagent.conversation.model.request.UpdateChatMessageRequest;
import com.yulong.chatagent.conversation.model.response.CreateChatMessageResponse;
import com.yulong.chatagent.conversation.model.vo.ChatSessionVO;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.conversation.summary.ConversationTurnCompletionPublisher;
import com.yulong.chatagent.intent.application.ConversationTurnPreparationService;
import com.yulong.chatagent.intent.application.IntentOperationalProperties;
import com.yulong.chatagent.intent.application.TurnPreparationContext;
import com.yulong.chatagent.intent.application.TurnPreparationContextAssembler;
import com.yulong.chatagent.intent.application.TurnPreparationResult;
import com.yulong.chatagent.sse.SseService;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the P2-C transaction split: two short transactions around an untransacted prepare step,
 * with SSE and clarification cleanup only after the second transaction commits.
 */
class ConversationOrchestratorShortTransactionTest {

    private static final String SESSION_ID = "session-1";
    private static final String TURN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String USER_MESSAGE_ID = "message-1";
    private static final String CLARIFICATION_ID = "clarification-1";

    private final RecordingTransactionOperations transactions = new RecordingTransactionOperations();
    private final List<ObservedCall> observed = new ArrayList<>();

    @Test
    void shouldCommitShortTransactionAThenPrepareWithoutTransactionThenCommitShortTransactionB() {
        Fixture f = new Fixture(transactions);
        stubTurnBootstrap(f);
        stubCreateChatMessage(f);

        ChatMessageDTO.MetaData replyMetadata = ChatMessageDTO.MetaData.builder().build();
        when(f.preparationService.prepare(any(TurnPreparationContext.class))).thenAnswer(invocation -> {
            mark("prepare");
            return new TurnPreparationResult(
                    null, null, null, null, replyMetadata, CLARIFICATION_ID, "dispatch-key", null);
        });
        doAnswer(invocation -> {
            mark("updateUserMessage");
            return null;
        }).when(f.messageService).updateChatMessage(eq(USER_MESSAGE_ID), any(UpdateChatMessageRequest.class));
        doAnswer(invocation -> {
            mark("dispatch");
            return null;
        }).when(f.dispatcher).dispatch(any(ChatEvent.class));
        doAnswer(invocation -> {
            mark("finalizeClarification");
            return null;
        }).when(f.preparationService).finalizeClarificationDispatch(eq(SESSION_ID), eq(CLARIFICATION_ID));
        doAnswer(invocation -> {
            mark("sse:" + ((SseMessage) invocation.getArgument(1)).getType());
            return null;
        }).when(f.sseService).publish(eq(SESSION_ID), any());

        f.subject.handleUserTurn(request());

        // Short transaction A holds every context load.
        assertThat(depthOf("getChatSession")).isEqualTo(1);
        assertThat(depthOf("resolveSessionUser")).isEqualTo(1);
        assertThat(depthOf("allocateNextTurnSeq")).isEqualTo(1);
        assertThat(depthOf("createUserMessage")).isEqualTo(1);
        assertThat(depthOf("loadRecentHistory")).isEqualTo(1);
        assertThat(depthOf("resolveAssets")).isEqualTo(1);
        verify(f.assetResolver).resolveForSession(SESSION_ID, "agent-1");

        // Prepare and the post-commit work never run inside a database transaction.
        assertThat(depthOf("prepare")).isZero();
        assertThat(depthOf("finalizeClarification")).isZero();

        // Short transaction B persists the reply metadata and dispatches atomically.
        assertThat(depthOf("updateUserMessage")).isEqualTo(1);
        assertThat(depthOf("dispatch")).isEqualTo(1);

        assertThat(indexOf("prepare")).isGreaterThan(indexOf("createUserMessage"));
        assertThat(indexOf("dispatch")).isGreaterThan(indexOf("prepare"));
        assertThat(indexOf("finalizeClarification")).isGreaterThan(indexOf("dispatch"));

        assertThat(hasCall("createAssistantMessage")).isFalse();
        verify(f.completionPublisher, never()).publishCompletedTurn(any(), any());
        verify(f.sseService, never()).publish(any(), any());

        ArgumentCaptor<ChatEvent> event = ArgumentCaptor.forClass(ChatEvent.class);
        verify(f.dispatcher).dispatch(event.capture());
        assertThat(event.getValue().getUserId()).isEqualTo("user-1");
        assertThat(event.getValue().getDispatchIdempotencyKey()).isEqualTo("dispatch-key");

        assertThat(transactions.executions()).isEqualTo(2);
        assertThat(transactions.depth()).isZero();
    }

    @Test
    void shouldPushDirectReplyAndFinalizeOnlyAfterShortTransactionBCommits() {
        Fixture f = new Fixture(transactions);
        stubTurnBootstrap(f);
        stubCreateChatMessage(f);

        ChatMessageDTO.MetaData directReplyMetadata = ChatMessageDTO.MetaData.builder().build();
        ChatMessageDTO.MetaData userReplyMetadata = ChatMessageDTO.MetaData.builder().build();
        when(f.preparationService.prepare(any(TurnPreparationContext.class))).thenAnswer(invocation -> {
            mark("prepare");
            return TurnPreparationResult.direct("answer", directReplyMetadata)
                    .withUserReplyMetadata(userReplyMetadata)
                    .withResolvedClarification(CLARIFICATION_ID);
        });
        doAnswer(invocation -> {
            mark("updateUserMessage");
            return null;
        }).when(f.messageService).updateChatMessage(eq(USER_MESSAGE_ID), any(UpdateChatMessageRequest.class));
        when(f.completionPublisher.publishCompletedTurn(SESSION_ID, TURN_ID)).thenAnswer(invocation -> {
            mark("publishCompletedTurn");
            return true;
        });
        doAnswer(invocation -> {
            mark("sse:" + ((SseMessage) invocation.getArgument(1)).getType());
            return null;
        }).when(f.sseService).publish(eq(SESSION_ID), any());
        doAnswer(invocation -> {
            mark("finalizeClarification");
            return null;
        }).when(f.preparationService).finalizeClarificationDispatch(eq(SESSION_ID), eq(CLARIFICATION_ID));

        f.subject.handleUserTurn(request());

        assertThat(depthOf("prepare")).isZero();
        assertThat(depthOf("updateUserMessage")).isEqualTo(1);
        assertThat(depthOf("createAssistantMessage")).isEqualTo(1);
        assertThat(depthOf("publishCompletedTurn")).isEqualTo(1);

        assertThat(depthOf("sse:AI_GENERATED_CONTENT")).isZero();
        assertThat(depthOf("sse:AI_DONE")).isZero();
        assertThat(depthOf("finalizeClarification")).isZero();

        assertThat(indexOf("createAssistantMessage")).isGreaterThan(indexOf("prepare"));
        assertThat(indexOf("publishCompletedTurn")).isGreaterThan(indexOf("createAssistantMessage"));
        assertThat(indexOf("sse:AI_GENERATED_CONTENT")).isGreaterThan(indexOf("publishCompletedTurn"));
        assertThat(indexOf("sse:AI_DONE")).isGreaterThan(indexOf("sse:AI_GENERATED_CONTENT"));
        assertThat(indexOf("finalizeClarification")).isGreaterThan(indexOf("sse:AI_DONE"));

        ArgumentCaptor<CreateChatMessageRequest> messages =
                ArgumentCaptor.forClass(CreateChatMessageRequest.class);
        verify(f.messageService, times(2)).createChatMessage(messages.capture());
        CreateChatMessageRequest assistant = messages.getAllValues().stream()
                .filter(message -> message.getRole() == ChatMessageDTO.RoleType.ASSISTANT)
                .findFirst().orElseThrow();
        assertThat(assistant.getContent()).isEqualTo("answer");
        assertThat(assistant.getMetadata()).isSameAs(directReplyMetadata);

        verify(f.dispatcher, never()).dispatch(any());
        assertThat(transactions.executions()).isEqualTo(2);
        assertThat(transactions.depth()).isZero();
    }

    @Test
    void shouldNotPushSseOrFinalizeWhenShortTransactionBRollsBack() {
        Fixture f = new Fixture(transactions);
        stubTurnBootstrap(f);
        when(f.messageService.createChatMessage(any(CreateChatMessageRequest.class))).thenAnswer(invocation -> {
            CreateChatMessageRequest message = invocation.getArgument(0);
            if (message.getRole() == ChatMessageDTO.RoleType.USER) {
                mark("createUserMessage");
                return CreateChatMessageResponse.builder()
                        .chatMessageId(USER_MESSAGE_ID).turnId(TURN_ID).turnSeq(1L).build();
            }
            mark("createAssistantMessage");
            throw new IllegalStateException("assistant persist failed");
        });
        when(f.preparationService.prepare(any(TurnPreparationContext.class))).thenAnswer(invocation -> {
            mark("prepare");
            return TurnPreparationResult.direct("answer").withResolvedClarification(CLARIFICATION_ID);
        });
        doAnswer(invocation -> {
            mark("sse:" + ((SseMessage) invocation.getArgument(1)).getType());
            return null;
        }).when(f.sseService).publish(eq(SESSION_ID), any());
        doAnswer(invocation -> {
            mark("finalizeClarification");
            return null;
        }).when(f.preparationService).finalizeClarificationDispatch(eq(SESSION_ID), eq(CLARIFICATION_ID));
        when(f.completionPublisher.publishCompletedTurn(SESSION_ID, TURN_ID)).thenAnswer(invocation -> {
            mark("publishCompletedTurn");
            return true;
        });

        assertThatThrownBy(() -> f.subject.handleUserTurn(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("assistant persist failed");

        assertThat(depthOf("createAssistantMessage")).isEqualTo(1);
        verify(f.completionPublisher, never()).publishCompletedTurn(any(), any());
        verify(f.preparationService, never()).finalizeClarificationDispatch(any(), any());
        verify(f.sseService, never()).publish(any(), any());
        assertThat(transactions.executions()).isEqualTo(2);
        assertThat(transactions.depth()).isZero();
    }

    @Test
    void shouldNeverStartShortTransactionBWhenPrepareFails() {
        Fixture f = new Fixture(transactions);
        stubTurnBootstrap(f);
        stubCreateChatMessage(f);
        when(f.preparationService.prepare(any(TurnPreparationContext.class))).thenAnswer(invocation -> {
            mark("prepare");
            throw new IllegalStateException("prepare failed");
        });
        doAnswer(invocation -> {
            mark("updateUserMessage");
            return null;
        }).when(f.messageService).updateChatMessage(eq(USER_MESSAGE_ID), any(UpdateChatMessageRequest.class));
        doAnswer(invocation -> {
            mark("dispatch");
            return null;
        }).when(f.dispatcher).dispatch(any(ChatEvent.class));

        assertThatThrownBy(() -> f.subject.handleUserTurn(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prepare failed");

        assertThat(depthOf("createUserMessage")).isEqualTo(1);
        assertThat(depthOf("prepare")).isZero();
        verify(f.messageService, never()).updateChatMessage(any(), any());
        assertThat(hasCall("createAssistantMessage")).isFalse();
        verify(f.dispatcher, never()).dispatch(any());
        verify(f.completionPublisher, never()).publishCompletedTurn(any(), any());
        verify(f.sseService, never()).publish(any(), any());
        verify(f.preparationService, never()).finalizeClarificationDispatch(any(), any());
        assertThat(transactions.executions()).isEqualTo(1);
        assertThat(transactions.depth()).isZero();
    }

    private void stubTurnBootstrap(Fixture f) {
        when(f.sessionService.getChatSession(SESSION_ID)).thenAnswer(invocation -> {
            mark("getChatSession");
            return ChatSessionVO.builder().id(SESSION_ID).agentId("agent-1").build();
        });
        when(f.sessionRepository.findById(SESSION_ID)).thenAnswer(invocation -> {
            mark("resolveSessionUser");
            return ChatSessionDTO.builder().id(SESSION_ID).userId("user-1").build();
        });
        when(f.sessionRepository.allocateNextTurnSeq(SESSION_ID)).thenAnswer(invocation -> {
            mark("allocateNextTurnSeq");
            return 1L;
        });
        when(f.messageService.getChatMessagesBySessionIdRecently(SESSION_ID, 12)).thenAnswer(invocation -> {
            mark("loadRecentHistory");
            return List.of(ChatMessageDTO.builder()
                    .id(USER_MESSAGE_ID).turnId(TURN_ID).turnSeq(1L)
                    .role(ChatMessageDTO.RoleType.USER).content("route this").turnCompleted(false)
                    .build());
        });
        when(f.assetResolver.resolveForSession(SESSION_ID, "agent-1")).thenAnswer(invocation -> {
            mark("resolveAssets");
            return "PDF";
        });
    }

    private void stubCreateChatMessage(Fixture f) {
        when(f.messageService.createChatMessage(any(CreateChatMessageRequest.class))).thenAnswer(invocation -> {
            CreateChatMessageRequest message = invocation.getArgument(0);
            if (message.getRole() == ChatMessageDTO.RoleType.USER) {
                mark("createUserMessage");
                return CreateChatMessageResponse.builder()
                        .chatMessageId(USER_MESSAGE_ID).turnId(TURN_ID).turnSeq(1L).build();
            }
            mark("createAssistantMessage");
            return CreateChatMessageResponse.builder()
                    .chatMessageId("assistant-1").turnId(TURN_ID).turnSeq(1L).build();
        });
    }

    private CreateChatMessageRequest request() {
        return CreateChatMessageRequest.builder()
                .sessionId(SESSION_ID)
                .turnId(TURN_ID)
                .role(ChatMessageDTO.RoleType.USER)
                .content("route this")
                .build();
    }

    private void mark(String label) {
        observed.add(new ObservedCall(label, transactions.depth()));
    }

    private int depthOf(String label) {
        return observed.stream()
                .filter(call -> call.label().equals(label))
                .map(ObservedCall::depth)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No observed call: " + label));
    }

    private int indexOf(String label) {
        int index = labels().indexOf(label);
        assertThat(index).as("observed call %s", label).isGreaterThanOrEqualTo(0);
        return index;
    }

    private boolean hasCall(String label) {
        return observed.stream().anyMatch(call -> call.label().equals(label));
    }

    private List<String> labels() {
        return observed.stream().map(ObservedCall::label).toList();
    }

    private record ObservedCall(String label, int depth) {
    }

    private static final class RecordingTransactionOperations implements TransactionOperations {
        private final AtomicInteger depth = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            executions.incrementAndGet();
            depth.incrementAndGet();
            try {
                return action.doInTransaction(new SimpleTransactionStatus());
            } finally {
                depth.decrementAndGet();
            }
        }

        int depth() {
            return depth.get();
        }

        int executions() {
            return executions.get();
        }
    }

    private static final class Fixture {
        private final ChatSessionFacadeService sessionService = mock(ChatSessionFacadeService.class);
        private final ChatSessionRepository sessionRepository = mock(ChatSessionRepository.class);
        private final ChatMessageFacadeService messageService = mock(ChatMessageFacadeService.class);
        private final ConversationTurnPreparationService preparationService =
                mock(ConversationTurnPreparationService.class);
        private final ChatEventDispatcher dispatcher = mock(ChatEventDispatcher.class);
        private final ConversationTurnCompletionPublisher completionPublisher =
                mock(ConversationTurnCompletionPublisher.class);
        private final SseService sseService = mock(SseService.class);
        private final AgentSessionFileSummaryResolver assetResolver =
                mock(AgentSessionFileSummaryResolver.class);
        private final ConversationOrchestratorService subject;

        private Fixture(RecordingTransactionOperations transactions) {
            this.subject = new ConversationOrchestratorService(
                    sessionService, sessionRepository, messageService, preparationService, dispatcher,
                    completionPublisher, sseService, assetResolver,
                    new TurnPreparationContextAssembler(new IntentOperationalProperties()),
                    transactions);
        }
    }
}