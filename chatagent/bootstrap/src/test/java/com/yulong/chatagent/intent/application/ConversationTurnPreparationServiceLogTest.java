package com.yulong.chatagent.intent.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.intent.application.StructuredUserTaskPlanner.TaskPlanningStage;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The sole planner-failure warning must carry only the fixed failure and stage enums and must stop
 * before any binder/contract/cache/dispatch work.
 *
 * <p>Every allowed failure→stage pair in the Phase 01 contract table is exercised, including the
 * preserved but currently unproduced {@code OVER_BUDGET}/{@code OVER_BUDGET} pair constructed directly
 * (no production budget branch exists). User input, prompt, provider content, JSON fragments,
 * credentials, task/node IDs, and tool/exception text are never part of the warning.
 */
class ConversationTurnPreparationServiceLogTest {

    private static final String PRIVATE_USER_TEXT = "PRIVATE_USER_TEXT_must_not_log";
    private static final String PRIVATE_PROMPT = "PRIVATE_PROMPT_must_not_log";
    private static final String PRIVATE_PROVIDER_PAYLOAD = "PRIVATE_PROVIDER_PAYLOAD_must_not_log";
    private static final String PRIVATE_CREDENTIAL = "PRIVATE_CREDENTIAL_must_not_log";

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    /**
     * The exhaustive failure→stage contract from the Phase 01 plan. A failure may have more than one
     * owned stage; the warning surfaces whichever one the planner result actually carries. The
     * currently unproduced {@code OVER_BUDGET} failure is included directly so the closed enum and the
     * parameterized privacy/no-dispatch contract stay exhaustive without inventing a producer.
     *
     * <p>This matrix mirrors the approved table exactly: {@code DUPLICATE_ID} owns both {@code TASK_ID}
     * and {@code EVIDENCE_ID} (an ordered/duplicate ID violation is never mislabeled as schema);
     * {@code INPUT_INVALID} is the {@code INVALID_SCHEMA} stage the planner emits for blank context.
     */
    static Stream<Arguments> failureStagePairs() {
        return Stream.of(
                Arguments.of(TaskPlanningFailure.BLANK_RESPONSE, TaskPlanningStage.BLANK_CONTENT),
                Arguments.of(TaskPlanningFailure.MALFORMED_RESPONSE, TaskPlanningStage.JSON_SYNTAX),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.INPUT_INVALID),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.ROOT_SCHEMA),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.TASK_SCHEMA),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.TASK_ENUM),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.EVIDENCE_SCHEMA),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.EVIDENCE_ENUM),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.MISSING_DIMENSION_ENUM),
                Arguments.of(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.UNKNOWN_VALIDATION),
                Arguments.of(TaskPlanningFailure.DUPLICATE_ID, TaskPlanningStage.TASK_ID),
                Arguments.of(TaskPlanningFailure.DUPLICATE_ID, TaskPlanningStage.EVIDENCE_ID),
                Arguments.of(TaskPlanningFailure.OVER_BUDGET, TaskPlanningStage.OVER_BUDGET),
                Arguments.of(TaskPlanningFailure.TIMEOUT, TaskPlanningStage.PROVIDER_TIMEOUT),
                Arguments.of(TaskPlanningFailure.PROVIDER_FAILURE, TaskPlanningStage.PROVIDER_FAILURE)
        );
    }

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger(ConversationTurnPreparationService.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @ParameterizedTest
    @MethodSource("failureStagePairs")
    void shouldLogOnlyFailureAndStageEnumsAndStopBeforeDispatch(
            TaskPlanningFailure failure, TaskPlanningStage stage) {
        StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        TurnExecutionContractBuilder contractBuilder = mock(TurnExecutionContractBuilder.class);
        IntentTreeCacheManager intentTreeCacheManager = mock(IntentTreeCacheManager.class);
        TaskClarificationStore clarificationStore = mock(TaskClarificationStore.class);
        PendingToolApprovalStore approvalStore = mock(PendingToolApprovalStore.class);
        when(planner.plan(any())).thenReturn(
                StructuredUserTaskPlanner.Result.failure(failure, stage));
        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                planner, routeBinder, null, contractBuilder, intentTreeCacheManager,
                clarificationStore, mock(TaskClarificationCoordinator.class),
                mock(RouteChoiceReplyInterpreter.class), mock(TaskClarificationControlInterpreter.class),
                approvalStore, mock(ToolApprovalReplyInterpreter.class), null,
                new AgentRunPolicyProperties(),
                new WebSearchProperties(), new ObjectMapper(), new IntentStructuralDiagnostics());

        TurnPreparationResult result = service.prepare(
                "agent-1", "session-1",
                String.join(" ", PRIVATE_USER_TEXT, PRIVATE_PROMPT,
                        PRIVATE_PROVIDER_PAYLOAD, PRIVATE_CREDENTIAL));

        assertThat(result.failureCode()).isEqualTo("TASK_PLAN_FAILED");
        List<String> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(warnings)
                .containsExactly("Turn task planning failed: failure=" + failure + ", stage=" + stage);
        assertThat(warnings).allSatisfy(message -> assertThat(message)
                .doesNotContain(PRIVATE_USER_TEXT, PRIVATE_PROMPT,
                        PRIVATE_PROVIDER_PAYLOAD, PRIVATE_CREDENTIAL));
        verifyNoInteractions(routeBinder, contractBuilder, intentTreeCacheManager);
    }

    @Test
    void shouldConstructTheOverBudgetResultDirectlyWithoutAProducer() {
        // OVER_BUDGET has no production branch today; it must still be constructible as a closed-enum
        // result so the privacy/no-dispatch contract above is exhaustive over the whole failure table.
        StructuredUserTaskPlanner.Result result = StructuredUserTaskPlanner.Result.failure(
                TaskPlanningFailure.OVER_BUDGET, TaskPlanningStage.OVER_BUDGET);

        assertThat(result.successful()).isFalse();
        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.OVER_BUDGET);
        assertThat(result.stage()).isEqualTo(TaskPlanningStage.OVER_BUDGET);
    }
}
