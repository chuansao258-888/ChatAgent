package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationTurnClarificationContractTest {
    private final StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
    private final TaskClarificationStore store = mock(TaskClarificationStore.class);
    private final TaskClarificationCoordinator coordinator = mock(TaskClarificationCoordinator.class);
    private final RouteChoiceReplyInterpreter routeInterpreter = mock(RouteChoiceReplyInterpreter.class);
    private final TaskClarificationControlInterpreter control = mock(TaskClarificationControlInterpreter.class);
    private final IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
    private final TaskQueryFinalizer queryFinalizer = mock(TaskQueryFinalizer.class);
    private ConversationTurnPreparationService service;

    @BeforeEach
    void setUp() {
        when(control.interpret(any())).thenReturn(new TaskClarificationControlInterpreter.Result(
                TaskClarificationControlInterpreter.Outcome.CONTINUE, null));
        when(routeBinder.bind(eq("agent"), any(), any())).thenAnswer(invocation ->
                new IntentNodeRouteBinder.Result(invocation.getArgument(1), RouteBindingFailure.NONE));
        when(queryFinalizer.finalizeQueries(any())).thenAnswer(invocation -> invocation.getArgument(0));
        service = new ConversationTurnPreparationService(
                planner, routeBinder, queryFinalizer,
                new TurnExecutionContractBuilder(), mock(IntentTreeCacheManager.class), store,
                coordinator, routeInterpreter, control, mock(PendingToolApprovalStore.class),
                mock(ToolApprovalReplyInterpreter.class), mock(SystemIntentResponseRenderer.class),
                new AgentRunPolicyProperties(), new WebSearchProperties(), new ObjectMapper(),
                new IntentStructuralDiagnostics());
    }

    @Test
    void buttonChoiceShouldUseOnlyThePersistedOpaqueChoiceAndNoModel() {
        PendingTaskClarification pending = routePending();
        when(store.findCurrent("session")).thenReturn(pending);
        when(coordinator.apply(any(), eq(pending),
                eq(TaskClarificationCoordinator.ReplyKind.CHOICE), eq("c2")))
                .thenReturn(TaskClarificationCoordinator.Outcome.of(
                        TaskClarificationCoordinator.Status.REJECTED));
        ChatMessageDTO.MetaData metadata = ChatMessageDTO.MetaData.builder()
                .taskClarification(new ChatMessageDTO.TaskClarificationMetadata(
                        true, "clarification", "ROUTE_CHOICE", "REPLIED", List.of(), "c2"))
                .build();

        TurnPreparationResult result = service.prepare(context("Inventory", metadata));

        assertThat(result.failureCode()).isEqualTo("TASK_CLARIFICATION_REJECTED");
        verify(routeInterpreter, never()).interpret(any(), any(), any());
        verify(planner, never()).plan(any());
        verify(planner, never()).patchTask(any(), any());
    }

    @Test
    void routeFreeTextShouldUseExactlyOneConstrainedInterpretationAndNeverThePlanner() {
        PendingTaskClarification pending = routePending();
        when(store.findCurrent("session")).thenReturn(pending);
        when(routeInterpreter.interpret(any(), any(), eq("the inventory option")))
                .thenReturn(new RouteChoiceReplyInterpreter.Result(
                        RouteChoiceReplyInterpreter.Outcome.MATCH, "c2",
                        RouteChoiceReplyInterpreter.Failure.NONE));
        when(coordinator.apply(any(), eq(pending),
                eq(TaskClarificationCoordinator.ReplyKind.CHOICE), eq("c2")))
                .thenReturn(TaskClarificationCoordinator.Outcome.of(
                        TaskClarificationCoordinator.Status.REJECTED));

        service.prepare(context("the inventory option", null));

        verify(routeInterpreter).interpret(any(), eq(pending.choices()), eq("the inventory option"));
        verify(planner, never()).plan(any());
        verify(planner, never()).patchTask(any(), any());
    }

    @Test
    void missingDetailShouldPatchExactlyOneTaskAndNeverUseRouteInterpretationOrWholeTurnPlan() {
        TurnTask original = new TurnTask(
                "T1", "check the release", TaskOperation.QA, null, null, List.of(), null,
                List.of(MissingDimension.TIME_OR_VERSION));
        PendingTaskClarification pending = new PendingTaskClarification(
                "clarification", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(original)), "T1", null,
                List.of(), List.of(MissingDimension.TIME_OR_VERSION), 0, null,
                "check the release", List.of(), null, null);
        TurnTask patched = new TurnTask(
                "T1", "check release 2.4", TaskOperation.QA, null, null, List.of(), null, List.of());
        when(store.findCurrent("session")).thenReturn(pending);
        when(planner.patchTask(original, "version 2.4"))
                .thenReturn(StructuredUserTaskPlanner.PatchResult.success(patched));
        when(coordinator.resolvePlan(eq(context("version 2.4", null)), eq(pending), any()))
                .thenReturn(TaskClarificationCoordinator.Outcome.of(
                        TaskClarificationCoordinator.Status.REJECTED));

        service.prepare(context("version 2.4", null));

        verify(planner).patchTask(original, "version 2.4");
        verify(routeInterpreter, never()).interpret(any(), any(), any());
        verify(planner, never()).plan(any());
    }

    @ParameterizedTest
    @EnumSource(value = RouteChoiceReplyInterpreter.Failure.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
    void routeInterpretationFailureShouldKeepTheCurrentClarificationUnchanged(
            RouteChoiceReplyInterpreter.Failure failure) {
        PendingTaskClarification pending = routePending();
        when(store.findCurrent("session")).thenReturn(pending);
        when(routeInterpreter.interpret(any(), eq(pending.choices()), eq("unclear")))
                .thenReturn(new RouteChoiceReplyInterpreter.Result(null, null, failure));

        TurnPreparationResult result = service.prepare(context("unclear", null));

        assertThat(result.failureCode()).isEqualTo("TASK_CLARIFICATION_INTERPRETATION_FAILED");
        assertThat(result.directReply()).contains("interpret");
        assertThat(result.userReplyMetadata().getTaskClarification().protocolMessage()).isTrue();
        assertThat(result.userReplyMetadata().getTaskClarification().status()).isEqualTo("PENDING");
        assertThat(pending.state()).isEqualTo(TaskClarificationState.PENDING);
        assertThat(pending.attemptCount()).isZero();
        verify(coordinator, never()).followUp(any(), any(), any(), any(), any());
        verify(coordinator, never()).apply(any(), any(), any(), any());
        verify(store, never()).discard(any(), any());
        verify(store, never()).discardCurrent(any());
    }

    @Test
    void plannerPatchFailureShouldKeepTheCurrentClarificationUnchanged() {
        TurnTask original = new TurnTask(
                "T1", "check the release", TaskOperation.QA, null, null, List.of(), null,
                List.of(MissingDimension.TIME_OR_VERSION));
        PendingTaskClarification pending = new PendingTaskClarification(
                "clarification", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(original)), "T1", null,
                List.of(), List.of(MissingDimension.TIME_OR_VERSION), 0, null,
                "check the release", List.of(), null, null);
        when(store.findCurrent("session")).thenReturn(pending);
        when(planner.patchTask(original, "version unknown")).thenReturn(
                StructuredUserTaskPlanner.PatchResult.failure(
                        TaskPlanningFailure.PROVIDER_FAILURE,
                        StructuredUserTaskPlanner.TaskPlanningStage.PROVIDER_FAILURE));

        TurnPreparationResult result = service.prepare(context("version unknown", null));

        assertThat(result.failureCode()).isEqualTo("TASK_CLARIFICATION_INTERPRETATION_FAILED");
        assertThat(result.directReply()).contains("apply");
        assertThat(result.userReplyMetadata().getTaskClarification().protocolMessage()).isTrue();
        assertThat(result.userReplyMetadata().getTaskClarification().status()).isEqualTo("PENDING");
        assertThat(pending.state()).isEqualTo(TaskClarificationState.PENDING);
        assertThat(pending.attemptCount()).isZero();
        verify(coordinator, never()).followUp(any(), any(), any(), any(), any());
        verify(coordinator, never()).apply(any(), any(), any(), any());
        verify(store, never()).discard(any(), any());
        verify(store, never()).discardCurrent(any());
    }

    @Test
    void stillAmbiguousShouldCreateExactlyOneFollowUp() {
        PendingTaskClarification pending = routePending();
        PendingTaskClarification followUp = new PendingTaskClarification(
                "follow-up", "session", "user", TaskClarificationState.PENDING,
                pending.plan(), "T1", null, pending.choices(), List.of(), 1, null,
                pending.originalInput(), List.of(), null, null);
        when(store.findCurrent("session")).thenReturn(pending);
        when(routeInterpreter.interpret(any(), eq(pending.choices()), eq("still unclear")))
                .thenReturn(new RouteChoiceReplyInterpreter.Result(
                        RouteChoiceReplyInterpreter.Outcome.STILL_AMBIGUOUS, null,
                        RouteChoiceReplyInterpreter.Failure.NONE));
        when(coordinator.followUp(any(), eq(pending), eq(pending.plan()), eq(List.of()), eq(List.of())))
                .thenReturn(new TaskClarificationCoordinator.Outcome(
                        TaskClarificationCoordinator.Status.ASK_AGAIN, pending.plan(), followUp,
                        null, 1));

        TurnPreparationResult result = service.prepare(context("still unclear", null));

        assertThat(result.isDirectReply()).isTrue();
        verify(coordinator).followUp(any(), eq(pending), eq(pending.plan()), eq(List.of()), eq(List.of()));
    }

    @Test
    void remainingMissingDimensionShouldCreateExactlyOneFollowUp() {
        TurnTask original = new TurnTask(
                "T1", "check the release", TaskOperation.QA, null, null, List.of(), null,
                List.of(MissingDimension.TIME_OR_VERSION, MissingDimension.OBJECT));
        PendingTaskClarification pending = new PendingTaskClarification(
                "clarification", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(original)), "T1", null,
                List.of(), original.missingDimensions(), 0, null, original.objective(),
                List.of(), null, null);
        TurnTask patched = new TurnTask(
                "T1", "check release 2.4", TaskOperation.QA, null, null, List.of(), null,
                List.of(MissingDimension.OBJECT));
        PendingTaskClarification followUp = new PendingTaskClarification(
                "follow-up", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(patched)), "T1", null,
                List.of(), patched.missingDimensions(), 1, null, original.objective(),
                List.of("version 2.4"), null, null);
        when(store.findCurrent("session")).thenReturn(pending);
        when(planner.patchTask(original, "version 2.4"))
                .thenReturn(StructuredUserTaskPlanner.PatchResult.success(patched));
        when(coordinator.mergeTaskPatch(pending.plan(), "T1", patched))
                .thenReturn(followUp.plan());
        when(coordinator.followUp(any(), eq(pending), eq(followUp.plan()),
                eq(patched.missingDimensions()), eq(List.of("version 2.4"))))
                .thenReturn(new TaskClarificationCoordinator.Outcome(
                        TaskClarificationCoordinator.Status.ASK_AGAIN, followUp.plan(), followUp,
                        null, 1));

        TurnPreparationResult result = service.prepare(context("version 2.4", null));

        assertThat(result.isDirectReply()).isTrue();
        verify(coordinator).followUp(any(), eq(pending), eq(followUp.plan()),
                eq(patched.missingDimensions()), eq(List.of("version 2.4")));
    }

    @Test
    void sameReplyShouldRecoverTheStoredPlanAndDispatchIdentity() {
        TurnPreparationContext retry = context("same reply", null);
        PendingTaskClarification pending = resolvedPending(
                TaskClarificationCoordinator.replyIdentity(context(" Same   Reply ", null), null));
        when(store.findCurrent("session")).thenReturn(pending);

        TurnPreparationResult result = service.prepare(retry);

        assertThat(result.failureCode()).isNull();
        assertThat(result.executionContract()).isNotNull();
        assertThat(result.dispatchIdempotencyKey()).isEqualTo("dispatch-stable");
        assertThat(result.resolvedClarificationId()).isEqualTo("clarification");
    }

    @Test
    void sameOpaqueChoiceShouldRecoverEvenWhenRenderedTextDiffers() {
        ChatMessageDTO.MetaData metadata = ChatMessageDTO.MetaData.builder()
                .taskClarification(new ChatMessageDTO.TaskClarificationMetadata(
                        true, "clarification", "ROUTE_CHOICE", "REPLIED", List.of(), "c2"))
                .build();
        PendingTaskClarification pending = resolvedPending("choice:c2");
        when(store.findCurrent("session")).thenReturn(pending);

        TurnPreparationResult result = service.prepare(context("Inventory label changed", metadata));

        assertThat(result.failureCode()).isNull();
        assertThat(result.dispatchIdempotencyKey()).isEqualTo("dispatch-stable");
    }

    @Test
    void differentReplyShouldFailBeforeBindingOrDispatchingRecoveredPlan() {
        PendingTaskClarification pending = resolvedPending(
                TaskClarificationCoordinator.replyIdentity(context("winning reply", null), null));
        when(store.findCurrent("session")).thenReturn(pending);

        TurnPreparationResult result = service.prepare(context("a new task", null));

        assertThat(result.failureCode()).isEqualTo("TASK_CLARIFICATION_CONFLICT_OR_STALE");
        assertThat(result.executionContract()).isNull();
        assertThat(result.dispatchIdempotencyKey()).isNull();
        verify(routeBinder, never()).bind(any(), any(), any());
        verify(store, never()).finalizeDispatch(any(), any());
    }

    @Test
    void legacyResolvedRecordWithoutReplyIdentityShouldFailClosed() {
        PendingTaskClarification pending = resolvedPending(null);
        when(store.findCurrent("session")).thenReturn(pending);

        TurnPreparationResult result = service.prepare(context("same reply", null));

        assertThat(result.failureCode()).isEqualTo("TASK_CLARIFICATION_CONFLICT_OR_STALE");
        verify(routeBinder, never()).bind(any(), any(), any());
    }

    private TurnPreparationContext context(String reply, ChatMessageDTO.MetaData metadata) {
        return new TurnPreparationContext(
                "agent", "session", "user", reply, List.of(), false, false, null, metadata);
    }

    private PendingTaskClarification routePending() {
        TurnTask task = new TurnTask(
                "T1", "route me", TaskOperation.QA, null, null, List.of(), null, List.of());
        return new PendingTaskClarification(
                "clarification", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)), "T1", null,
                List.of(new ClarificationChoice("c1", "Orders", "node-a"),
                        new ClarificationChoice("c2", "Inventory", "node-b")),
                List.of(), 0, null, "route me", List.of(), null, null);
    }

    private PendingTaskClarification resolvedPending(String replyIdentity) {
        PendingTaskClarification pending = routePending();
        return new PendingTaskClarification(
                pending.clarificationId(), pending.sessionId(), pending.userId(),
                TaskClarificationState.RESOLVED, pending.plan(), pending.currentTaskId(),
                pending.currentEvidenceRequestId(), pending.choices(), pending.missingDimensions(),
                1, null, pending.originalInput(), pending.confirmedAnswers(), "dispatch-stable",
                replyIdentity);
    }
}
