package com.yulong.chatagent.intent.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.ClarificationPlan;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.IntentNodeBinding;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.ToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Turn structural diagnostic delegated by {@link ConversationTurnPreparationService} to the shared
 * {@link IntentStructuralDiagnostics} owner.
 *
 * <p>The service emits one fixed DEBUG planner/tree shape after a successful plan and before route
 * binding, plus one fixed DEBUG final-turn branch from the closed vocabulary
 * {@code ROUTE_BINDING_FAILED, CLARIFICATION, ALL_FAILED, SYSTEM_DIRECT, DISPATCH}. This test pins
 * the exact field templates, rejects representative private markers (objective/query text, node
 * names/IDs, tool names, knowledge-base IDs, user/session/agent identity), proves the DEBUG lines
 * are absent when DEBUG is off, and proves the returned {@code TurnPreparationResult} is identical
 * with DEBUG on and off.</p>
 */
class ConversationTurnPreparationServiceRouteShapeTest {

    private static final String PRIVATE_OBJECTIVE = "PRIVATE_OBJECTIVE_must_not_log";
    private static final String PRIVATE_QUERY = "PRIVATE_QUERY_must_not_log";
    private static final String PRIVATE_NODE_NAME = "AnnualLeave";
    private static final String PRIVATE_NODE_ID = "n-private-leave";
    private static final String PRIVATE_KB_ID = "kb-private-1";
    private static final String PRIVATE_TOOL_NAME = "privateTool";
    private static final String PRIVATE_AGENT_ID = "agent-private";
    private static final String PRIVATE_SESSION_ID = "session-private";

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;
    private Logger turnLogger;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger(IntentStructuralDiagnostics.class);
        turnLogger = (Logger) LoggerFactory.getLogger(ConversationTurnPreparationService.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        turnLogger.addAppender(appender);
        // Default to DEBUG so diagnostic-emitting tests can capture the structural shape and final
        // branch; the single DEBUG-off behavior-equivalence test lowers the level itself.
        logger.setLevel(Level.DEBUG);
        turnLogger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
        turnLogger.detachAppender(appender);
    }

    /**
     * The structural shape is emitted once after a successful plan and before binding. Even when
     * binding fails closed, the planner/tree shape still appears with the closed-enum fields, and
     * the private markers (objective text, node name/ID, KB ID, agent/session ID) never enter it.
     * The final-turn branch is {@code ROUTE_BINDING_FAILED}.
     */
    @Test
    void shouldEmitStructuralShapeAndFinalBranchWhenBindingFailsClosed() {
        setDebug(true);
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME);
        CurrentIntentTree tree = new CurrentIntentTree(
                PRIVATE_AGENT_ID, List.of(node), Map.of(PRIVATE_NODE_ID, List.of(PRIVATE_KB_ID)));
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        when(cacheManager.loadCurrentTree(anyString())).thenReturn(tree);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(IntentNodeRouteBinder.Result.failure(
                RouteBindingFailure.CATALOG_INVALID));

        ConversationTurnPreparationService service = service(planningSuccess(), routeBinder, cacheManager);

        TurnPreparationResult result = service.prepare(
                PRIVATE_AGENT_ID, PRIVATE_SESSION_ID,
                PRIVATE_OBJECTIVE + " " + PRIVATE_QUERY);

        assertThat(result.failureCode()).isEqualTo("ROUTE_BINDING_FAILED");

        List<String> shapeLines = capturedStructuralShapeEvents();
        assertThat(shapeLines).hasSize(1);
        String shapeLine = shapeLines.get(0);
        assertThat(shapeLine).contains(
                "taskCount=1",
                "operationCounts={QA=1", "evidenceSourceCounts={KNOWLEDGE_BASE=1",
                "evidenceRequestCount=1", "missingDimensionCount=0",
                "nodeCount=1", "enabledNodeCount=1", "rootCount=1", "leafCount=1",
                "leafKindCounts={KB=1", "kbBoundLeafCount=1", "toolConfiguredLeafCount=0");
        assertNoPrivateMarkers(shapeLine);

        List<String> branchLines = capturedFinalBranchEvents();
        assertThat(branchLines).containsExactly("Turn route final branch: branch=ROUTE_BINDING_FAILED");
        assertThat(branchLines.get(0)).doesNotContain(PRIVATE_AGENT_ID, PRIVATE_SESSION_ID);
    }

    /**
     * The {@code DISPATCH} branch is emitted when binding succeeds and no clarification/failure/
     * system-direct path applies.
     */
    @Test
    void shouldEmitDispatchBranchWhenBindingSucceeds() {
        setDebug(true);
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME);
        CurrentIntentTree tree = new CurrentIntentTree(
                PRIVATE_AGENT_ID, List.of(node), Map.of(PRIVATE_NODE_ID, List.of(PRIVATE_KB_ID)));
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        when(cacheManager.loadCurrentTree(anyString())).thenReturn(tree);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        TurnTaskPlan boundPlan = boundDispatchPlan();
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(
                new IntentNodeRouteBinder.Result(boundPlan, RouteBindingFailure.NONE));
        TurnExecutionContractBuilder contractBuilder = mock(TurnExecutionContractBuilder.class);
        // Build the contract mock fully before stubbing the builder so Mockito does not see a
        // nested when() inside another when()'s argument evaluation.
        TurnExecutionContract dispatchContract = contractOf(boundPlan);
        when(contractBuilder.build(any())).thenReturn(dispatchContract);

        ConversationTurnPreparationService service = service(planningSuccess(), routeBinder, cacheManager, contractBuilder);

        TurnPreparationResult result = service.prepare(
                PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);

        assertThat(result.failureCode()).isNull();
        assertThat(result.isDirectReply()).isFalse();
        assertThat(result.executionContract()).isNotNull();
        assertThat(capturedFinalBranchEvents())
                .containsExactly("Turn route final branch: branch=DISPATCH");
    }

    /**
     * {@code IRN-AC-005}: with DEBUG disabled, neither the structural-shape line nor the final-branch
     * line appears, and the returned result is identical to the DEBUG-enabled run.
     */
    @Test
    void shouldNotEmitDebugLinesWhenDebugIsOffAndReturnSameResult() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME);
        CurrentIntentTree tree = new CurrentIntentTree(
                PRIVATE_AGENT_ID, List.of(node), Map.of(PRIVATE_NODE_ID, List.of(PRIVATE_KB_ID)));

        IntentTreeCacheManager cacheManagerOn = mock(IntentTreeCacheManager.class);
        when(cacheManagerOn.loadCurrentTree(anyString())).thenReturn(tree);
        IntentNodeRouteBinder routeBinderOn = mock(IntentNodeRouteBinder.class);
        when(routeBinderOn.bind(anyString(), any(), any())).thenReturn(IntentNodeRouteBinder.Result.failure(
                RouteBindingFailure.CATALOG_INVALID));
        setDebug(true);
        TurnPreparationResult withDebug = service(planningSuccess(), routeBinderOn, cacheManagerOn)
                .prepare(PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);
        assertThat(capturedStructuralShapeEvents()).hasSize(1);
        assertThat(capturedFinalBranchEvents()).hasSize(1);

        IntentTreeCacheManager cacheManagerOff = mock(IntentTreeCacheManager.class);
        when(cacheManagerOff.loadCurrentTree(anyString())).thenReturn(tree);
        IntentNodeRouteBinder routeBinderOff = mock(IntentNodeRouteBinder.class);
        when(routeBinderOff.bind(anyString(), any(), any())).thenReturn(IntentNodeRouteBinder.Result.failure(
                RouteBindingFailure.CATALOG_INVALID));
        setDebug(false);
        appender.list.clear();
        TurnPreparationResult withoutDebug = service(planningSuccess(), routeBinderOff, cacheManagerOff)
                .prepare(PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);

        assertThat(capturedStructuralShapeEvents()).isEmpty();
        assertThat(capturedFinalBranchEvents()).isEmpty();
        assertThat(withoutDebug.failureCode()).isEqualTo(withDebug.failureCode());
        assertThat(withoutDebug.isDirectReply()).isEqualTo(withDebug.isDirectReply());
        assertThat(withoutDebug.executionContract()).isEqualTo(withDebug.executionContract());
    }

    /**
     * {@code ERR-01}: the diagnostic helper must be null-safe. A {@code null} current tree (returned
     * by the cache manager under an exceptional path) must not throw and must emit a zero-node
     * structural shape.
     */
    @Test
    void diagnosticMustBeNullSafeWhenCurrentTreeIsNull() {
        setDebug(true);
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        when(cacheManager.loadCurrentTree(anyString())).thenReturn(null);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(IntentNodeRouteBinder.Result.failure(
                RouteBindingFailure.CATALOG_INVALID));

        ConversationTurnPreparationService service = service(planningSuccess(), routeBinder, cacheManager);

        TurnPreparationResult result = service.prepare(
                PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);

        assertThat(result.failureCode()).isEqualTo("ROUTE_BINDING_FAILED");
        String shapeLine = singleStructuralShape();
        assertThat(shapeLine).contains(
                "nodeCount=0", "enabledNodeCount=0", "rootCount=0", "leafCount=0",
                "leafKindCounts={KB=0, TOOL=0, SYSTEM=0, CLARIFY=0}",
                "kbBoundLeafCount=0", "toolConfiguredLeafCount=0");
        assertNoPrivateMarkers(shapeLine);
    }

    /**
     * {@code ARC-03}/{@code SIMP-02}: the diagnostic must not be consumed by routing. The planner is
     * called exactly once and the binder is given the same plan; no diagnostic value is passed into
     * the binder. Captured binder arguments must equal the planner result plan.
     */
    @Test
    void diagnosticMustNotBeConsumedByRouting() {
        setDebug(true);
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        when(cacheManager.loadCurrentTree(anyString())).thenReturn(CurrentIntentTree.empty(PRIVATE_AGENT_ID));
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(IntentNodeRouteBinder.Result.failure(
                RouteBindingFailure.CATALOG_INVALID));

        TurnTaskPlan plannerPlan = planningSuccess().plan();
        ConversationTurnPreparationService service = service(
                StructuredUserTaskPlanner.Result.success(plannerPlan), routeBinder, cacheManager);

        service.prepare(PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);

        ArgumentCaptor<TurnTaskPlan> planCaptor = ArgumentCaptor.forClass(TurnTaskPlan.class);
        verify(routeBinder).bind(anyString(), planCaptor.capture(), any());
        assertThat(planCaptor.getValue()).isEqualTo(plannerPlan);
    }

    /**
     * Planning failure path must still emit no structural-shape or final-branch DEBUG line (those are
     * owned by the routing path, not the planning-failure warn). This protects the closed-vocabulary
     * scope of the diagnostic.
     */
    @Test
    void shouldNotEmitRouteDiagnosticWhenPlanningFails() {
        setDebug(true);
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        IntentNodeRouteBinder routeBinder = mock(IntentNodeRouteBinder.class);

        ConversationTurnPreparationService service = service(
                StructuredUserTaskPlanner.Result.failure(
                        TaskPlanningFailure.MALFORMED_RESPONSE,
                        StructuredUserTaskPlanner.TaskPlanningStage.JSON_SYNTAX),
                routeBinder, cacheManager);

        TurnPreparationResult result = service.prepare(
                PRIVATE_AGENT_ID, PRIVATE_SESSION_ID, PRIVATE_OBJECTIVE);

        assertThat(result.failureCode()).isEqualTo("TASK_PLAN_FAILED");
        assertThat(capturedStructuralShapeEvents()).isEmpty();
        assertThat(capturedFinalBranchEvents()).isEmpty();
        verify(routeBinder, never()).bind(anyString(), any(), any());
    }

    // ---- helpers -----------------------------------------------------------------

    private List<String> capturedStructuralShapeEvents() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.DEBUG
                        && event.getFormattedMessage().startsWith("Turn route structural shape:"))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private List<String> capturedFinalBranchEvents() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.DEBUG
                        && event.getFormattedMessage().startsWith("Turn route final branch:"))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private String singleStructuralShape() {
        List<String> shapes = capturedStructuralShapeEvents();
        assertThat(shapes).as("exactly one structural-shape DEBUG line").hasSize(1);
        return shapes.get(0);
    }

    private void assertNoPrivateMarkers(String line) {
        assertThat(line)
                .as("DEBUG line must not carry objective/query text, node names/IDs, tool names, "
                        + "KB IDs, or agent/session identity")
                .doesNotContain(PRIVATE_OBJECTIVE, PRIVATE_QUERY, PRIVATE_NODE_NAME, PRIVATE_NODE_ID,
                        PRIVATE_KB_ID, PRIVATE_TOOL_NAME, PRIVATE_AGENT_ID, PRIVATE_SESSION_ID)
                .doesNotContain("[L", "@");
        assertThat(line.toLowerCase(Locale.ROOT)).doesNotContain("private");
    }

    private StructuredUserTaskPlanner.Result planningSuccess() {
        TurnTask task = new TurnTask(
                "T1", PRIVATE_OBJECTIVE, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, PRIVATE_QUERY,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return StructuredUserTaskPlanner.Result.success(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)));
    }

    private TurnTaskPlan boundDispatchPlan() {
        // A MATCHED binding with no missing dimensions and a single ANSWER task reaches DISPATCH.
        IntentNodeBinding matched = new IntentNodeBinding(
                IntentBindingStatus.MATCHED, PRIVATE_NODE_ID, IntentKind.KB, null,
                List.of(PRIVATE_KB_ID), ScopePolicy.STRICT, List.of(), null, "MATCHED_INTENT_NODE");
        TurnTask task = new TurnTask(
                "T1", PRIVATE_OBJECTIVE, TaskOperation.QA, TaskExecutionKind.ANSWER,
                matched,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, PRIVATE_QUERY,
                        matched, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    private TurnExecutionContract contractOf(TurnTaskPlan plan) {
        TurnExecutionContract contract = mock(TurnExecutionContract.class);
        when(contract.taskPlan()).thenReturn(plan);
        when(contract.clarification()).thenReturn(ClarificationPlan.none());
        return contract;
    }

    private ConversationTurnPreparationService service(StructuredUserTaskPlanner.Result plannerResult,
                                                       IntentNodeRouteBinder routeBinder,
                                                       IntentTreeCacheManager cacheManager) {
        return service(plannerResult, routeBinder, cacheManager, mock(TurnExecutionContractBuilder.class));
    }

    private ConversationTurnPreparationService service(StructuredUserTaskPlanner.Result plannerResult,
                                                       IntentNodeRouteBinder routeBinder,
                                                       IntentTreeCacheManager cacheManager,
                                                       TurnExecutionContractBuilder contractBuilder) {
        StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
        when(planner.plan(any())).thenReturn(plannerResult);
        TaskQueryFinalizer queryFinalizer = mock(TaskQueryFinalizer.class);
        // Pass the bound plan through verbatim: the diagnostic must observe the planner/tree shape
        // regardless of query finalization, and the test only asserts routing-branch identity.
        when(queryFinalizer.finalizeQueries(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return new ConversationTurnPreparationService(
                planner, routeBinder, queryFinalizer, contractBuilder, cacheManager,
                mock(TaskClarificationStore.class), mock(TaskClarificationCoordinator.class),
                mock(RouteChoiceReplyInterpreter.class), mock(TaskClarificationControlInterpreter.class),
                mock(PendingToolApprovalStore.class), mock(ToolApprovalReplyInterpreter.class),
                mock(SystemIntentResponseRenderer.class), new AgentRunPolicyProperties(),
                new WebSearchProperties(), new ObjectMapper(), new IntentStructuralDiagnostics());
    }

    private IntentNodeDTO leaf(String id, String name) {
        return IntentNodeDTO.builder().id(id).name(name).description("desc " + name)
                .examples(List.of("example one " + name, "example two " + name))
                .intentKind(IntentKind.KB).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(1)
                .build();
    }

    private void setDebug(boolean enabled) {
        logger.setLevel(enabled ? Level.DEBUG : Level.INFO);
        turnLogger.setLevel(enabled ? Level.DEBUG : Level.INFO);
    }
}
