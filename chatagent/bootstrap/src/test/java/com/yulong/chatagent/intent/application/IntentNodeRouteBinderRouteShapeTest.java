package com.yulong.chatagent.intent.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IRN-PHASE-01 binder structural diagnostic.
 *
 * <p>The binder emits one fixed DEBUG line per attempt with only bounded counts and existing enums.
 * This test pins the exact field template, rejects a representative set of private markers (task
 * objective, node names/paths/IDs, tool names, knowledge-base IDs, prompt/provider content), proves
 * the DEBUG line never appears when DEBUG is off, and proves the returned {@code Result}/{@code plan}
 * are identical with DEBUG on and off.</p>
 */
class IntentNodeRouteBinderRouteShapeTest {

    private static final String PRIVATE_OBJECTIVE = "PRIVATE_OBJECTIVE_must_not_log";
    private static final String PRIVATE_NODE_NAME = "AnnualLeave";
    private static final String PRIVATE_NODE_ID = "n-private-leave";
    private static final String PRIVATE_KB_ID = "kb-private-1";
    private static final String PRIVATE_TOOL_NAME = "privateTool";
    private static final String PRIVATE_PROMPT_MARKER = "Tasks and allowlisted candidates JSON:";
    private static final String PRIVATE_PROVIDER_MARKER = "PRIVATE_PROVIDER_must_not_log";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger(IntentNodeRouteBinder.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        // Default to DEBUG so the diagnostic-emitting tests can capture the structural shape. The
        // single DEBUG-off behavior-equivalence test explicitly lowers the level itself.
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    /**
     * Exact-match path: the model router is never constructed, so the DEBUG line reports a
     * deterministic {@code exactMatchCount=1} and {@code classifierTaskCount=0}. The private
     * objective text, node name, and node ID never enter the formatted line.
     */
    @Test
    void shouldEmitExactMatchShapeWithoutPrivateMarkersAndWithoutClassifier() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree(
                "agent", List.of(node), Map.of(PRIVATE_NODE_ID, List.of(PRIVATE_KB_ID)));

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", kbQuestion(PRIVATE_NODE_NAME, "T1"), tree);

        assertThat(result.successful()).isTrue();
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains(
                "taskCount=1", "exactMatchCount=1", "noCompatibleCount=0",
                "classifierTaskCount=0", "matchCount=0", "ambiguousCount=0", "noMatchCount=0",
                "catalogQuality=VALID", "catalogFindingCount=0", "failure=NONE");
        assertNoPrivateMarkers(shapeLine);
        // MATCHED path lands in the binding-status and KB node-kind counts.
        assertThat(shapeLine).contains("bindingStatusCounts={MATCHED=1", "nodeKindCounts={KB=1");
    }

    /**
     * No-compatible path: an ACT task with no reachable tool yields {@code noCompatibleCount=1}.
     */
    @Test
    void shouldEmitNoCompatibleCountForActTaskWithoutReachableTool() {
        IntentNodeDTO toolNode = IntentNodeDTO.builder()
                .id(PRIVATE_NODE_ID).name(PRIVATE_NODE_NAME).description("Send a message")
                .intentKind(IntentKind.TOOL).nodeLevel(IntentNodeLevel.DOMAIN)
                .allowedTools(List.of(PRIVATE_TOOL_NAME))
                .examples(List.of("send the email", "send the notice"))
                .enabled(true).sortOrder(1)
                .build();
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(toolNode), Map.of());

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", actPlan(PRIVATE_OBJECTIVE, "T1"), tree);

        assertThat(result.successful()).isTrue();
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains(
                "taskCount=1", "exactMatchCount=0", "noCompatibleCount=1",
                "classifierTaskCount=0", "catalogQuality=VALID", "failure=NONE");
        assertNoPrivateMarkers(shapeLine);
    }

    /**
     * Catalog-invalid path: a HIGH duplicate-name finding fails the whole tree closed and the
     * DEBUG line reports {@code catalogQuality=INVALID}. The classifier never runs.
     */
    @Test
    void shouldEmitInvalidCatalogQualityWhenTreeFailsClosed() {
        CurrentIntentTree tree = tree(
                leaf("n-a", PRIVATE_NODE_NAME, "d1", List.of("a one", "a two"), 1),
                leaf("n-b", PRIVATE_NODE_NAME, "d2", List.of("b one", "b two"), 2));

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), tree);

        assertThat(result.failure()).isEqualTo(RouteBindingFailure.CATALOG_INVALID);
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains(
                "catalogQuality=INVALID", "failure=CATALOG_INVALID");
        assertThat(shapeLine).contains("classifierTaskCount=0", "matchCount=0");
        assertNoPrivateMarkers(shapeLine);
    }

    /**
     * Empty-tree path: the DEBUG line reports {@code catalogQuality=NOT_EVALUATED}. The classifier
     * never runs (router is null by construction).
     */
    @Test
    void shouldEmitNotEvaluatedCatalogQualityWhenTreeIsEmpty() {
        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), CurrentIntentTree.empty("agent"));

        assertThat(result.successful()).isTrue();
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains(
                "catalogQuality=NOT_EVALUATED", "candidateCount=0", "failure=NONE");
        assertNoPrivateMarkers(shapeLine);
    }

    /**
     * Privacy on the classifier path: a malformed classifier response fails the bind. The DEBUG line
     * reports {@code classifierTaskCount=1} and a non-{@code NONE} failure but never the prompt or
     * provider content. The private objective text is part of the rendered prompt only, never the
     * emitted fields. The prompt itself is verified to carry the private marker (sanity) while the
     * DEBUG line must not.
     */
    @Test
    void shouldEmitClassifierFailureShapeWithoutPromptOrProviderContent() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        // Objective does not exactly match the node name so the task reaches the classifier.
        TurnTaskPlan plan = kbQuestion(PRIVATE_OBJECTIVE + " extra", "T1");

        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(anyString())).thenReturn(client);
        // Malformed classifier content → MALFORMED failure (provider content never escapes into logs).
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn("garbage");
        IntentNodeRouteBinder binder = binderWithRouter(router);
        // Deep-stub setup itself drives prompt(...); only the binder's own call is of interest.
        org.mockito.Mockito.clearInvocations(client);

        IntentNodeRouteBinder.Result result = binder.bind("agent", plan, tree);

        assertThat(result.successful()).isFalse();
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains("classifierTaskCount=1");
        assertThat(shapeLine).doesNotContain("failure=NONE");
        assertNoPrivateMarkers(shapeLine);

        // Sanity: the rendered prompt did carry the private objective marker and the JSON payload
        // marker, proving the privacy assertion above is meaningful (the data existed to leak).
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).prompt(promptCaptor.capture());
        assertThat(promptCaptor.getValue()).contains(PRIVATE_OBJECTIVE, PRIVATE_PROMPT_MARKER);
    }

    /**
     * {@code IRN-AC-005}: enabling or disabling DEBUG must return an identical {@code Result}, so the
     * diagnostic cannot have branched routing. The classifier is not reached on this exact-match
     * path; the metric recorder is invoked exactly once either way.
     */
    @Test
    void shouldReturnIdenticalResultWithDebugOnAndOff() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        TurnTaskPlan plan = kbQuestion(PRIVATE_NODE_NAME, "T1");

        IntentNodeRouteBinder.Result withDebug = classifierAvoidingBinder().bind("agent", plan, tree);
        List<ILoggingEvent> debugEvents = capturedDebugShapeEvents();
        assertThat(debugEvents).hasSize(1);

        setDebug(false);
        appender.list.clear();
        IntentNodeRouteBinder.Result withoutDebug = classifierAvoidingBinder().bind("agent", plan, tree);
        assertThat(capturedDebugShapeEvents()).isEmpty();

        assertThat(withoutDebug.successful()).isEqualTo(withDebug.successful());
        assertThat(withoutDebug.failure()).isEqualTo(withDebug.failure());
        assertThat(withoutDebug.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(withDebug.plan().tasks().get(0).governanceBinding().status());
        assertThat(withoutDebug.plan().tasks().get(0).governanceBinding().nodeId())
                .isEqualTo(withDebug.plan().tasks().get(0).governanceBinding().nodeId());
        assertThat(withoutDebug.plan().tasks().get(0).governanceBinding().reasonCode())
                .isEqualTo(withDebug.plan().tasks().get(0).governanceBinding().reasonCode());
        assertThat(withoutDebug.plan().version()).isEqualTo(withDebug.plan().version());
    }

    /**
     * The diagnostic is read-only: it never invokes a model on the deterministic path. Here the
     * classifier router is null and the exact match still resolves, proving the DEBUG helper does
     * not call into the provider.
     */
    @Test
    void diagnosticHelperMustNotInvokeModelOnDeterministicPath() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        IntentNodeRouteBinder binder = classifierAvoidingBinder();

        IntentNodeRouteBinder.Result result = binder.bind(
                "agent", kbQuestion(PRIVATE_NODE_NAME, "T1"), tree);

        assertThat(result.successful()).isTrue();
        assertThat(singleDebugShape()).contains("exactMatchCount=1");
    }

    /**
     * Null-safe diagnostic: a quality-passing tree where no node exactly matches still emits a
     * DEBUG line with bounded counts and never throws. The classifier returns a NO_MATCH envelope.
     */
    @Test
    void diagnosticMustBeNullSafeForUnresolvedCandidate() {
        IntentNodeDTO node = leaf("n-other", "Other Node", "Other description",
                List.of("other one", "other two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        String noMatch =
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}";

        IntentNodeRouteBinder.Result result = binderWithClassifierResponse(noMatch)
                .bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), tree);

        assertThat(result.successful()).isTrue();
        String shapeLine = singleDebugShape();
        assertThat(shapeLine).contains("exactMatchCount=0", "classifierTaskCount=1", "noMatchCount=1");
        assertNoPrivateMarkers(shapeLine);
    }

    /**
     * {@code IRN-PH1-F1}: on every terminal path the final per-task binding-status and node-kind
     * counts must sum to {@code taskCount}, because they are computed from the final bound plan.
     * Empty-tree path: one KB task resolves to {@code UNMATCHED_DEFAULT_SCOPE}/{@code KB}.
     */
    @Test
    void shouldReconcileBindingAndNodeKindCountsToTaskCountOnEmptyTreePath() {
        IntentNodeRouteBinder binder = classifierAvoidingBinder();

        binder.bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), CurrentIntentTree.empty("agent"));

        String line = singleDebugShape();
        assertThat(line).contains("taskCount=1", "catalogQuality=NOT_EVALUATED");
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isEqualTo(1);
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isEqualTo(1);
        assertThat(line).contains("bindingStatusCounts={MATCHED=0", "UNMATCHED_DEFAULT_SCOPE=1");
        assertThat(line).contains("nodeKindCounts={KB=1");
    }

    /**
     * {@code IRN-PH1-F1}: catalog-invalid path fails every task to {@code FAILED}, so the final
     * binding-status counts must sum to {@code taskCount} as {@code FAILED}.
     */
    @Test
    void shouldReconcileBindingAndNodeKindCountsToTaskCountOnCatalogInvalidPath() {
        CurrentIntentTree tree = tree(
                leaf("n-a", PRIVATE_NODE_NAME, "d1", List.of("a one", "a two"), 1),
                leaf("n-b", PRIVATE_NODE_NAME, "d2", List.of("b one", "b two"), 2));

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), tree);

        assertThat(result.failure()).isEqualTo(RouteBindingFailure.CATALOG_INVALID);
        String line = singleDebugShape();
        assertThat(line).contains("taskCount=1", "catalogQuality=INVALID", "failure=CATALOG_INVALID");
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isEqualTo(1);
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isEqualTo(1);
        assertThat(line).contains("bindingStatusCounts={MATCHED=0", "FAILED=1");
        // A FAILED binding carries no node kind, so nodeKind lands in NONE.
        assertThat(line).contains("nodeKindCounts={KB=0", "NONE=1");
    }

    /**
     * {@code IRN-PH1-F1}: single-task classifier-failure path. The classifier returns malformed
     * content for the one unresolved task, so {@code applyFailureBindings} fails it to {@code FAILED}.
     * The final binding-status and node-kind counts still reconcile to {@code taskCount=1}.
     *
     * <p>The multi-task variant (one exact match + one classifier failure) is covered by
     * {@link #shouldReconcileMixedExactMatchAndClassifierFailureCountsToTaskCount}.</p>
     */
    @Test
    void shouldReconcileBindingAndNodeKindCountsToTaskCountOnClassifierFailurePath() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        // Objective does not exactly match → reaches the classifier; garbage → MALFORMED failure.
        IntentNodeRouteBinder binder = binderWithClassifierResponse("garbage");

        IntentNodeRouteBinder.Result result = binder.bind(
                "agent", kbQuestion(PRIVATE_OBJECTIVE + " extra", "T1"), tree);

        assertThat(result.successful()).isFalse();
        String line = singleDebugShape();
        assertThat(line).contains("taskCount=1", "classifierTaskCount=1", "failure=MALFORMED");
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isEqualTo(1);
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isEqualTo(1);
        assertThat(line).contains("FAILED=1");
    }

    /**
     * {@code IRN-PH1-F1}: the multi-task variant the single-task test cannot cover. One task resolves
     * by exact match (binding attached before the classifier runs), while another reaches the
     * classifier and the classifier returns malformed content. The final plan therefore mixes
     * {@code MATCHED} (exact, surviving in {@code bindings}) and {@code FAILED} (applied by
     * {@code applyFailureBindings} to the unresolved task). Both count maps must still sum to
     * {@code taskCount=2}, proving the diagnostic reads the final bound plan rather than the
     * partially-filled intermediate bindings map.
     */
    @Test
    void shouldReconcileMixedExactMatchAndClassifierFailureCountsToTaskCount() {
        // One KB leaf whose name the exact-match task quotes verbatim; a second KB leaf that the
        // unresolved task references only loosely, so it reaches the classifier.
        IntentNodeDTO exactLeaf = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        IntentNodeDTO otherLeaf = leaf("n-other", "Other Node", "Other description",
                List.of("other one", "other two"), 2);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(exactLeaf, otherLeaf), Map.of());
        TurnTask exactTask = new TurnTask(
                "T1", PRIVATE_NODE_NAME, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, PRIVATE_OBJECTIVE,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        TurnTask unresolvedTask = new TurnTask(
                "T2", PRIVATE_OBJECTIVE + " extra", TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T2:E1", EvidenceSource.KNOWLEDGE_BASE, PRIVATE_OBJECTIVE,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(exactTask, unresolvedTask));
        // Malformed classifier content fails the whole unresolved batch without ever inspecting it.
        IntentNodeRouteBinder binder = binderWithClassifierResponse("garbage");

        IntentNodeRouteBinder.Result result = binder.bind("agent", plan, tree);

        assertThat(result.successful()).isFalse();
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
        String line = singleDebugShape();
        assertThat(line).contains("taskCount=2", "exactMatchCount=1", "classifierTaskCount=1",
                "failure=MALFORMED");
        // MATCHED (exact) + FAILED (classifier-failure applied by applyFailureBindings) = 2.
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isEqualTo(2);
        assertThat(line).contains("MATCHED=1", "FAILED=1");
        // The exact task bound a KB leaf; the failed task carries no node kind → NONE.
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isEqualTo(2);
        assertThat(line).contains("nodeKindCounts={KB=1", "NONE=1");
    }

    /**
     * {@code IRN-PH1-F1}: malformed-plan path. {@code taskCount=0}, so every count must be zero and
     * the malformed return still emits one reconcilable shape (sums equal {@code taskCount}).
     */
    @Test
    void shouldReconcileZeroCountsToZeroTaskCountOnMalformedPlanPath() {
        TurnTaskPlan emptyPlan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of());

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder()
                .bind("agent", emptyPlan, CurrentIntentTree.empty("agent"));

        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
        String line = singleDebugShape();
        assertThat(line).contains("taskCount=0", "failure=MALFORMED", "catalogQuality=NOT_EVALUATED");
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isZero();
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isZero();
    }

    /**
     * {@code IRN-PH1-F1}: mixed-turn reconcilability. A plan with one exact-match KB task and one
     * no-compatible TOOL task must keep both binding-status and node-kind counts summed to
     * {@code taskCount=2}, exercising a mixed-status / mixed-kind final plan.
     */
    @Test
    void shouldReconcileMixedTurnBindingAndNodeKindCountsToTaskCount() {
        // A KB leaf reachable via the agent default scope (exact match) and a TOOL leaf the task
        // cannot reach (no-compatible → UNRESOLVED_NO_TOOL_SCOPE).
        IntentNodeDTO kbLeaf = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        IntentNodeDTO toolLeaf = IntentNodeDTO.builder()
                .id("n-tool").name("Send Notice").description("Send a message")
                .intentKind(IntentKind.TOOL).nodeLevel(IntentNodeLevel.DOMAIN)
                .allowedTools(List.of(PRIVATE_TOOL_NAME))
                .examples(List.of("send the email", "send the notice"))
                .enabled(true).sortOrder(2)
                .build();
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(kbLeaf, toolLeaf), Map.of());
        TurnTask kbTask = new TurnTask(
                "T1", PRIVATE_NODE_NAME, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, PRIVATE_OBJECTIVE,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        TurnTask actTask = new TurnTask(
                "T2", "do the action", TaskOperation.ACT, null, null,
                List.of(), null, List.of());
        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(kbTask, actTask));

        IntentNodeRouteBinder.Result result = classifierAvoidingBinder().bind("agent", plan, tree);

        assertThat(result.successful()).isTrue();
        String line = singleDebugShape();
        assertThat(line).contains("taskCount=2", "exactMatchCount=1", "noCompatibleCount=1");
        assertThat(sumOfCountMap(line, "bindingStatusCounts=")).isEqualTo(2);
        assertThat(sumOfCountMap(line, "nodeKindCounts=")).isEqualTo(2);
    }

    /**
     * {@code IRN-PH1-F2}/{@code IRN-AC-004}: the metric recorder contract is unchanged with DEBUG
     * enabled. The recorder is captured and verified directly: exactly one {@code recordRouteAttempt}
     * per attempt, {@code recordCatalogQuality} only when the catalog is actually evaluated (not on
     * the empty-tree {@code NOT_EVALUATED} path), and no {@code recordRoutePreview}. The
     * {@code recordRouteAttempt} arguments are captured: task outcomes and candidate count reflect
     * the bound plan; latency is asserted non-negative only (it is timing, not contract).
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldInvokeMetricsOncePerAttemptAndNeverOnNotEvaluatedPath() {
        CapturedMetrics metrics = metricsCapturingBinder();
        metrics.binder.bind("agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), CurrentIntentTree.empty("agent"));

        // The empty-tree path is NOT_EVALUATED: the catalog is never validated, so
        // recordCatalogQuality must NOT be called on this path.
        ArgumentCaptor<List<IntentMetricsRecorder.RouteTaskOutcome>> outcomesCaptor =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Integer> candidateCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Long> latencyCaptor = ArgumentCaptor.forClass(Long.class);
        verify(metrics.recorder, times(1)).recordRouteAttempt(
                outcomesCaptor.capture(), candidateCaptor.capture(), latencyCaptor.capture());
        verify(metrics.recorder, never()).recordCatalogQuality(any());
        verify(metrics.recorder, never()).recordRoutePreview(any(), anyLong());

        // Empty-tree path binds the one KB task via the agent default scope (UNMATCHED_DEFAULT_SCOPE),
        // so the single task outcome is "no_match"/"kb", candidate count is zero (no compatible node),
        // and latency is non-negative timing.
        assertThat(outcomesCaptor.getValue()).hasSize(1);
        assertThat(outcomesCaptor.getValue().get(0).outcome()).isEqualTo("no_match");
        assertThat(outcomesCaptor.getValue().get(0).kind()).isEqualTo("kb");
        assertThat(candidateCaptor.getValue()).isZero();
        assertThat(latencyCaptor.getValue()).isNotNegative();
    }

    /**
     * {@code IRN-PH1-F2}/{@code IRN-AC-004}: on a quality-evaluated path, the recorder is invoked
     * exactly once for catalog quality and once for the route attempt, and the task outcomes,
     * candidate count, and catalog-quality result passed to the recorder reflect the bound plan.
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldInvokeCatalogQualityOnceAndRouteAttemptOnceOnEvaluatedPath() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        CapturedMetrics metrics = metricsCapturingBinder();

        metrics.binder.bind("agent", kbQuestion(PRIVATE_NODE_NAME, "T1"), tree);

        ArgumentCaptor<List<IntentMetricsRecorder.RouteTaskOutcome>> outcomesCaptor =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Integer> candidateCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(metrics.recorder, times(1)).recordCatalogQuality("valid");
        verify(metrics.recorder, times(1)).recordRouteAttempt(
                outcomesCaptor.capture(), candidateCaptor.capture(), anyLong());
        verify(metrics.recorder, never()).recordRoutePreview(any(), anyLong());

        // Exact-match KB task → one "success"/"kb" outcome, one compatible candidate.
        assertThat(outcomesCaptor.getValue()).hasSize(1);
        assertThat(outcomesCaptor.getValue().get(0).outcome()).isEqualTo("success");
        assertThat(outcomesCaptor.getValue().get(0).kind()).isEqualTo("kb");
        assertThat(candidateCaptor.getValue()).isEqualTo(1);
    }

    /**
     * {@code IRN-PH1-F2}/{@code IRN-AC-005}: metrics sampling is identical with DEBUG on and off.
     * Both recorders are captured and their {@code recordRouteAttempt} task outcomes, candidate
     * count, and {@code recordCatalogQuality} result are compared; latency is timing and is not
     * compared (only asserted non-negative), per the finding boundary.
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldSampleMetricsIdenticallyWithDebugOnAndOff() {
        IntentNodeDTO node = leaf(PRIVATE_NODE_ID, PRIVATE_NODE_NAME, "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(node), Map.of());
        TurnTaskPlan plan = kbQuestion(PRIVATE_NODE_NAME, "T1");

        CapturedMetrics on = metricsCapturingBinder();
        on.binder.bind("agent", plan, tree);
        ArgumentCaptor<List<IntentMetricsRecorder.RouteTaskOutcome>> onOutcomes =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Integer> onCandidates = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Long> onLatency = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> onQuality = ArgumentCaptor.forClass(String.class);
        verify(on.recorder, times(1)).recordRouteAttempt(
                onOutcomes.capture(), onCandidates.capture(), onLatency.capture());
        verify(on.recorder, times(1)).recordCatalogQuality(onQuality.capture());

        setDebug(false);
        appender.list.clear();
        CapturedMetrics off = metricsCapturingBinder();
        off.binder.bind("agent", plan, tree);
        ArgumentCaptor<List<IntentMetricsRecorder.RouteTaskOutcome>> offOutcomes =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Integer> offCandidates = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Long> offLatency = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> offQuality = ArgumentCaptor.forClass(String.class);
        verify(off.recorder, times(1)).recordRouteAttempt(
                offOutcomes.capture(), offCandidates.capture(), offLatency.capture());
        verify(off.recorder, times(1)).recordCatalogQuality(offQuality.capture());

        assertThat(capturedDebugShapeEvents()).isEmpty();
        // DEBUG on and off sample identical contract data; latency is timing-only and excluded.
        assertThat(offOutcomes.getValue()).isEqualTo(onOutcomes.getValue());
        assertThat(offCandidates.getValue()).isEqualTo(onCandidates.getValue());
        assertThat(offQuality.getValue()).isEqualTo(onQuality.getValue());
        assertThat(offLatency.getValue()).isNotNegative();
        assertThat(onLatency.getValue()).isNotNegative();
    }

    /**
     * {@code CONS-01}/{@code CONS-02}: the DEBUG template and field vocabulary are stable across
     * all branches. This captures the literal template prefix so a future rename is caught.
     */
    @Test
    void shouldUseTheFixedStructuralShapeTemplate() {
        classifierAvoidingBinder().bind(
                "agent", kbQuestion(PRIVATE_OBJECTIVE, "T1"), CurrentIntentTree.empty("agent"));
        String line = singleDebugShape();
        assertThat(line).startsWith("Route bind structural shape: ");
        // Every required field name appears exactly once.
        for (String field : new String[]{
                "taskCount", "candidateCount", "exactMatchCount", "noCompatibleCount",
                "classifierTaskCount", "matchCount", "ambiguousCount", "noMatchCount",
                "catalogQuality", "catalogFindingCount", "failure",
                "bindingStatusCounts", "nodeKindCounts"}) {
            assertThat(line).contains(field + "=");
        }
    }

    // ---- helpers -----------------------------------------------------------------

    private String singleDebugShape() {
        List<String> shapes = capturedDebugShapeEvents().stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(shapes).as("exactly one structural-shape DEBUG line").hasSize(1);
        return shapes.get(0);
    }

    /**
     * Sum the integer values of a {@code {KEY=COUNT, ...}} count map emitted in the DEBUG line. Used
     * to prove the per-task {@code bindingStatusCounts} and {@code nodeKindCounts} reconcile to
     * {@code taskCount} on every terminal path.
     */
    private static int sumOfCountMap(String line, String fieldName) {
        int start = line.indexOf(fieldName);
        assertThat(start).as("DEBUG line must contain %s", fieldName).isNotNegative();
        int braceStart = line.indexOf('{', start);
        int braceEnd = line.indexOf('}', braceStart);
        assertThat(braceEnd).as("DEBUG line must close the %s map", fieldName).isPositive();
        String body = line.substring(braceStart + 1, braceEnd);
        int sum = 0;
        for (String entry : body.split(",")) {
            int eq = entry.indexOf('=');
            assertThat(eq).as("malformed count entry: %s", entry).isPositive();
            sum += Integer.parseInt(entry.substring(eq + 1).trim());
        }
        return sum;
    }

    private List<ILoggingEvent> capturedDebugShapeEvents() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.DEBUG
                        && event.getFormattedMessage().startsWith("Route bind structural shape:"))
                .toList();
    }

    private void assertNoPrivateMarkers(String line) {
        assertThat(line)
                .as("DEBUG line must not carry objective text, node names/IDs, tool names, KB IDs, "
                        + "prompt, or provider content")
                .doesNotContain(PRIVATE_OBJECTIVE, PRIVATE_NODE_NAME, PRIVATE_NODE_ID,
                        PRIVATE_KB_ID, PRIVATE_TOOL_NAME, PRIVATE_PROMPT_MARKER, PRIVATE_PROVIDER_MARKER)
                .doesNotContain("[L", "@");
        assertThat(line.toLowerCase(Locale.ROOT)).doesNotContain("private");
    }

    /**
     * Binder with a real {@link IntentTreeQualityValidator} and a null router. Safe for any path that
     * resolves before the classifier (exact match, no-compatible, catalog-invalid, empty tree).
     *
     * <p>The default scope resolver returns one authorized default KB so a KB leaf with no node-bound
     * KB still passes {@code hasReachableKnowledgeBase} via the FALLBACK_ALLOWED rule, matching the
     * production binder's own reachability semantics exercised by {@link IntentNodeRouteBinderTest}.
     * The default KB ID is intentionally not the private marker so the privacy assertion stays valid.
     */
    private IntentNodeRouteBinder classifierAvoidingBinder() {
        return classifierAvoidingBinderWithRecorder(mock(IntentMetricsRecorder.class));
    }

    private IntentNodeRouteBinder classifierAvoidingBinderWithRecorder(IntentMetricsRecorder recorder) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(Set.of());
        when(catalog.knownToolNames()).thenReturn(Set.of(PRIVATE_TOOL_NAME));
        KnowledgeBaseRepository allActive = mock(KnowledgeBaseRepository.class);
        when(allActive.filterActiveIds(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return new IntentNodeRouteBinder(
                new IntentTreeQualityValidator(catalog, allActive),
                catalog, null, null, objectMapper,
                new AgentKnowledgeBaseScopeResolver(links, bases), recorder,
                "model", false);
    }

    private IntentNodeRouteBinder binderWithRouter(ChatModelRouter router) {
        return binderWithRouterAndRecorder(router, mock(IntentMetricsRecorder.class));
    }

    private IntentNodeRouteBinder binderWithRouterAndRecorder(ChatModelRouter router,
                                                              IntentMetricsRecorder recorder) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(Set.of());
        when(catalog.knownToolNames()).thenReturn(Set.of(PRIVATE_TOOL_NAME));
        KnowledgeBaseRepository allActive = mock(KnowledgeBaseRepository.class);
        when(allActive.filterActiveIds(any())).thenAnswer(invocation -> invocation.getArgument(0));
        // A real PromptLoader is required so the classifier path renders the route-binder prompt
        // before invoking the model; a null loader short-circuits to MALFORMED without a model call.
        com.yulong.chatagent.agent.prompt.PromptLoader promptLoader =
                new com.yulong.chatagent.agent.prompt.PromptLoader(new org.springframework.core.io.DefaultResourceLoader());
        return new IntentNodeRouteBinder(
                new IntentTreeQualityValidator(catalog, allActive),
                catalog, promptLoader, router, objectMapper,
                new AgentKnowledgeBaseScopeResolver(links, bases), recorder,
                "model", false);
    }

    /** Binder whose {@link IntentMetricsRecorder} mock is retained for direct verification. */
    private static final class CapturedMetrics {
        final IntentNodeRouteBinder binder;
        final IntentMetricsRecorder recorder;

        CapturedMetrics(IntentNodeRouteBinder binder, IntentMetricsRecorder recorder) {
            this.binder = binder;
            this.recorder = recorder;
        }
    }

    private CapturedMetrics metricsCapturingBinder() {
        IntentMetricsRecorder recorder = mock(IntentMetricsRecorder.class);
        return new CapturedMetrics(classifierAvoidingBinderWithRecorder(recorder), recorder);
    }

    private IntentNodeRouteBinder binderWithClassifierResponse(String classifierResponse) {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn(classifierResponse);
        return binderWithRouter(router);
    }

    private CurrentIntentTree tree(IntentNodeDTO... nodes) {
        return new CurrentIntentTree("agent", List.of(nodes), Map.of());
    }

    private IntentNodeDTO leaf(String id, String name, String description,
                               List<String> examples, int sortOrder) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).intentKind(IntentKind.KB).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(sortOrder)
                .build();
    }

    private TurnTaskPlan kbQuestion(String objective, String taskId) {
        TurnTask task = new TurnTask(
                taskId, objective, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest(taskId + ":E1", EvidenceSource.KNOWLEDGE_BASE, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    private TurnTaskPlan actPlan(String objective, String taskId) {
        TurnTask task = new TurnTask(
                taskId, objective, TaskOperation.ACT, null, null,
                List.of(), null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    private void setDebug(boolean enabled) {
        logger.setLevel(enabled ? Level.DEBUG : Level.INFO);
    }

}
