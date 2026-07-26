package com.yulong.chatagent.intent.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConversationTurnPreparationServiceLogTest {

    private static final String PRIVATE_USER_TEXT = "PRIVATE_USER_TEXT_must_not_log";
    private static final String PRIVATE_PROMPT = "PRIVATE_PROMPT_must_not_log";
    private static final String PRIVATE_PROVIDER_PAYLOAD = "PRIVATE_PROVIDER_PAYLOAD_must_not_log";
    private static final String PRIVATE_CREDENTIAL = "PRIVATE_CREDENTIAL_must_not_log";

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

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
    @EnumSource(value = TaskPlanningFailure.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
    void shouldLogOnlyPlannerFailureEnumAndPreservePublicFailure(TaskPlanningFailure failure) {
        StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        TurnExecutionContractBuilder contractBuilder = mock(TurnExecutionContractBuilder.class);
        IntentTreeCacheManager intentTreeCacheManager = mock(IntentTreeCacheManager.class);
        PendingTaskClarificationStore clarificationStore = mock(PendingTaskClarificationStore.class);
        PendingToolApprovalStore approvalStore = mock(PendingToolApprovalStore.class);
        when(planner.plan(any())).thenReturn(new StructuredUserTaskPlanner.Result(null, failure));
        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                planner, routeBinder, null, contractBuilder, intentTreeCacheManager,
                clarificationStore, approvalStore, null, null,
                new IntentOperationalProperties(), new AgentRunPolicyProperties(),
                new WebSearchProperties(), new ObjectMapper());

        TurnPreparationResult result = service.prepare(
                "agent-1", "session-1",
                String.join(" ", PRIVATE_USER_TEXT, PRIVATE_PROMPT,
                        PRIVATE_PROVIDER_PAYLOAD, PRIVATE_CREDENTIAL));

        assertThat(result.failureCode()).isEqualTo("TASK_PLAN_FAILED");
        List<String> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(warnings).containsExactly("Turn task planning failed: failure=" + failure);
        assertThat(warnings).allSatisfy(message -> assertThat(message)
                .doesNotContain(PRIVATE_USER_TEXT, PRIVATE_PROMPT,
                        PRIVATE_PROVIDER_PAYLOAD, PRIVATE_CREDENTIAL));
        verifyNoInteractions(routeBinder, contractBuilder, intentTreeCacheManager);
    }
}
