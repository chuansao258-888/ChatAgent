package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.IntentNodeBinding;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import com.yulong.chatagent.support.text.TextBudgetEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Attaches governance to planner-owned tasks without changing their semantics.
 *
 * <p>Order matters and is fixed: hard compatibility filtering runs before anything else, a unique
 * exact name/alias/reviewed-example match may resolve deterministically, and everything still
 * unresolved goes to one structured classifier call that sees <em>every</em> compatible node. No
 * lexical score decides which candidates the model may consider.</p>
 */
@Component
public class IntentNodeRouteBinder {

    /**
     * Conservative bound on the fully rendered classifier prompt, in
     * {@link TextBudgetEstimator} units. This is a code-level contract, not an operational knob:
     * exceeding it fails closed rather than silently truncating candidates.
     */
    public static final int MAX_ROUTE_INPUT_UNITS = 16_384;
    public static final int MAX_ROUTE_OUTPUT_TOKENS = 2_048;
    /** Ambiguity choices a single task may return; matches what the clarification UI can present. */
    public static final int MAX_AMBIGUOUS_CHOICES = 3;
    public static final double TEMPERATURE = 0.0d;

    private static final Logger log = LoggerFactory.getLogger(IntentNodeRouteBinder.class);

    private final IntentTreeQualityValidator qualityValidator;
    private final AgentToolCatalogService toolCatalogService;
    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ObjectMapper objectMapper;
    private final AgentKnowledgeBaseScopeResolver knowledgeBaseScopeResolver;
    private final IntentMetricsRecorder metricsRecorder;
    private final String binderModel;
    private final boolean kbInheritanceEnabled;

    public IntentNodeRouteBinder(IntentTreeQualityValidator qualityValidator,
                                 AgentToolCatalogService toolCatalogService,
                                 PromptLoader promptLoader,
                                 ChatModelRouter chatModelRouter,
                                 ObjectMapper objectMapper,
                                 AgentKnowledgeBaseScopeResolver knowledgeBaseScopeResolver,
                                 IntentMetricsRecorder metricsRecorder,
                                 @Value("${chatagent.intent.classifier-model:}") String binderModel,
                                 @Value("${chatagent.turn-contract.intent-kb-inheritance-enabled:false}")
                                 boolean kbInheritanceEnabled) {
        this.qualityValidator = qualityValidator;
        this.toolCatalogService = toolCatalogService;
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.objectMapper = objectMapper;
        this.knowledgeBaseScopeResolver = knowledgeBaseScopeResolver;
        this.metricsRecorder = metricsRecorder;
        this.binderModel = binderModel;
        this.kbInheritanceEnabled = kbInheritanceEnabled;
    }

    /**
     * Binds one plan and records one {@code route.total} counter per bound task, plus exactly one
     * latency and one candidate-count sample for the attempt as a whole.
     *
     * <p>The metrics are recorded in a finally block so a thrown exception still leaves one
     * observation per task rather than a silent gap between attempts and outcomes. Latency and
     * candidate count stay per attempt because that is what was measured once; repeating them per
     * task would oversample.</p>
     */
    public Result bind(String agentId, TurnTaskPlan plan, CurrentIntentTree tree) {
        long startedAtNanos = System.nanoTime();
        int[] candidateCount = {0};
        Result result = null;
        try {
            result = doBind(agentId, plan, tree, candidateCount);
            return result;
        } finally {
            metricsRecorder.recordRouteAttempt(
                    taskOutcomes(result),
                    candidateCount[0],
                    Duration.ofNanos(System.nanoTime() - startedAtNanos).toMillis());
        }
    }

    private Result doBind(String agentId, TurnTaskPlan plan, CurrentIntentTree tree,
                          int[] candidateCount) {
        if (plan == null || plan.tasks().isEmpty()) {
            int taskCount = plan == null || plan.tasks() == null ? 0 : plan.tasks().size();
            Result result = Result.failure(RouteBindingFailure.MALFORMED);
            logBindShape(new BindShape(
                    taskCount, 0, 0, 0, 0, outcomeCounts(Map.of()),
                    CatalogQuality.NOT_EVALUATED, 0),
                    result);
            return result;
        }
        List<String> defaultKbIds = resolveDefaultKnowledgeBases(agentId);
        if (tree == null || tree.isEmpty()) {
            Result result = new Result(bindWithoutTree(plan, defaultKbIds), RouteBindingFailure.NONE);
            logBindShape(new BindShape(
                    plan.tasks().size(), 0, 0, 0, 0,
                    outcomeCounts(Map.of()), CatalogQuality.NOT_EVALUATED, 0),
                    result);
            return result;
        }

        IntentTreeQualityValidator.IntentTreeQualityReport quality = qualityValidator.validate(tree);
        metricsRecorder.recordCatalogQuality(quality.treeUnsafeToRoute() ? "invalid" : "valid");
        if (quality.treeUnsafeToRoute()) {
            // Rows written around the admin API must not route; skipping only the bad node and
            // claiming success would hide a structurally unsafe tree.
            log.warn("Current intent tree is unsafe to route: findingCount={}", quality.findings().size());
            Result result = new Result(
                    applyFailureBindings(plan, Map.of(), RouteBindingFailure.CATALOG_INVALID),
                    RouteBindingFailure.CATALOG_INVALID);
            logBindShape(
                    new BindShape(plan.tasks().size(), 0, 0, 0, 0,
                            outcomeCounts(Map.of()), CatalogQuality.INVALID, quality.findings().size()),
                    result);
            return result;
        }

        Set<String> currentToolNames = toolCatalogService.currentToolNames(agentId);
        List<String> authorizedKbIds = defaultKbIds;
        Map<String, List<IntentNodeDTO>> unresolved = new LinkedHashMap<>();
        Map<String, IntentNodeBinding> bindings = new HashMap<>();
        int exactMatchCount = 0;
        int noCompatibleCount = 0;

        for (TurnTask task : plan.tasks()) {
            List<IntentNodeDTO> compatible =
                    compatibleNodes(task, tree, quality, currentToolNames, authorizedKbIds);
            candidateCount[0] += compatible.size();

            // A task the user already answered carries a resolution marker: status MATCHED plus the
            // chosen node ID and no governance. Re-classifying it would ask the same question again,
            // so the node is honoured here — but the binding is still derived from the tree, so the
            // binder stays the sole governance authority. The node must still be compatible: one
            // that was deleted, disabled or lost its capability since the question was asked falls
            // back to unmatched rather than dispatching against stale scope.
            String resolvedNodeId = userResolvedNodeId(task);
            if (resolvedNodeId != null) {
                boolean stillOffered = compatible.stream()
                        .anyMatch(node -> resolvedNodeId.equals(node.getId()));
                bindings.put(task.taskId(), stillOffered
                        ? matchedBinding(tree, resolvedNodeId)
                        : unmatchedBinding(task, defaultKbIds));
                continue;
            }

            IntentNodeDTO exact = uniqueExactMatch(task.objective(), compatible);
            if (exact != null) {
                exactMatchCount++;
                bindings.put(task.taskId(), matchedBinding(tree, exact.getId()));
            } else if (compatible.isEmpty()) {
                noCompatibleCount++;
                bindings.put(task.taskId(), unmatchedBinding(task, defaultKbIds));
            } else {
                unresolved.put(task.taskId(), compatible);
            }
        }

        Map<String, Integer> classifierOutcomeCounts = new LinkedHashMap<>();
        if (!unresolved.isEmpty()) {
            BatchResult classified = classify(plan, unresolved,
                    new CandidateContext(tree, currentToolNames, authorizedKbIds));
            if (!classified.successful()) {
                Result result = new Result(
                        applyFailureBindings(plan, bindings, classified.failure()),
                        classified.failure());
                logBindShape(new BindShape(
                        plan.tasks().size(), candidateCount[0], exactMatchCount,
                        noCompatibleCount, unresolved.size(), outcomeCounts(classifierOutcomeCounts),
                        CatalogQuality.VALID, quality.findings().size()),
                        result);
                return result;
            }
            for (Map.Entry<String, List<IntentNodeDTO>> entry : unresolved.entrySet()) {
                RouteDecision decision = classified.decisions().get(entry.getKey());
                classifierOutcomeCounts.merge(decision.outcome().name(), 1, Integer::sum);
                bindings.put(entry.getKey(), switch (decision.outcome()) {
                    case MATCH -> matchedBinding(tree, decision.nodeIds().get(0));
                    case AMBIGUOUS -> ambiguousBinding(decision.nodeIds());
                    case NO_MATCH -> unmatchedBinding(findTask(plan, entry.getKey()), defaultKbIds);
                });
            }
        }
        Result result = new Result(applyBindings(plan, bindings), RouteBindingFailure.NONE);
        logBindShape(new BindShape(
                plan.tasks().size(), candidateCount[0], exactMatchCount, noCompatibleCount,
                unresolved.size(), outcomeCounts(classifierOutcomeCounts),
                CatalogQuality.VALID, quality.findings().size()),
                result);
        return result;
    }

    // ---- IRN-PHASE-01 structural diagnostics -------------------------------------
    //
    // The diagnostic is a read-only observer of one bind attempt. It is emitted from the binder,
    // which is the only owner that can report exact/no-compatible/classifier path counts and
    // classifier outcome counts. It never changes the returned plan/failure, never adds a tag or
    // high-cardinality meter, and never persists anything. Field names are fixed lower-camel and
    // values are bounded counts or existing enums. Task/node IDs, objective text, candidate names,
    // tool names, knowledge-base IDs, prompts, provider content, and exception messages are
    // forbidden by contract.

    /** Closed catalog-quality vocabulary emitted alongside a bind diagnostic. */
    enum CatalogQuality { NOT_EVALUATED, VALID, INVALID }

    /** One bind attempt's fixed structural fields. */
    record BindShape(int taskCount,
                     int candidateCount,
                     int exactMatchCount,
                     int noCompatibleCount,
                     int classifierTaskCount,
                     Map<String, Integer> classifierOutcomeCounts,
                     CatalogQuality catalogQuality,
                     int catalogFindingCount) {
        BindShape {
            classifierOutcomeCounts = outcomeCounts(classifierOutcomeCounts);
        }
    }

    /**
     * Emit the binder DEBUG shape once per attempt. The per-task counts are computed from the
     * {@code result}'s final plan, which is the authoritative binding state after
     * {@code applyBindings}/{@code applyFailureBindings} has attached a binding to every task. This
     * keeps {@code bindingStatusCounts} and {@code nodeKindCounts} reconcilable to {@code taskCount}
     * on every terminal path, including the catalog-invalid and classifier-failure early returns.
     *
     * <p>Existing {@link RouteOutcome} keys are always present (zero when the classifier did not run),
     * sorted by enum-declared order for a stable line.</p>
     */
    private void logBindShape(BindShape shape, Result result) {
        if (!log.isDebugEnabled()) {
            return;
        }
        RouteBindingFailure failure = result == null ? RouteBindingFailure.NONE : result.failure();
        log.debug(
                "Route bind structural shape: taskCount={}, candidateCount={}, exactMatchCount={}, "
                        + "noCompatibleCount={}, classifierTaskCount={}, matchCount={}, ambiguousCount={}, "
                        + "noMatchCount={}, catalogQuality={}, catalogFindingCount={}, failure={}, "
                        + "bindingStatusCounts={}, nodeKindCounts={}",
                shape.taskCount(),
                shape.candidateCount(),
                shape.exactMatchCount(),
                shape.noCompatibleCount(),
                shape.classifierTaskCount(),
                shape.classifierOutcomeCounts().getOrDefault(RouteOutcome.MATCH.name(), 0),
                shape.classifierOutcomeCounts().getOrDefault(RouteOutcome.AMBIGUOUS.name(), 0),
                shape.classifierOutcomeCounts().getOrDefault(RouteOutcome.NO_MATCH.name(), 0),
                shape.catalogQuality(),
                shape.catalogFindingCount(),
                failure,
                bindingStatusCounts(result),
                nodeKindCounts(result));
    }

    /**
     * Final per-task binding-status counts over the {@code result}'s final plan. Closed vocabulary
     * over {@link IntentBindingStatus} plus a synthetic {@code NONE} for the malformed-plan case
     * where no plan exists. The sum always equals {@code taskCount} because the final plan carries
     * one governance binding per task.
     */
    private Map<String, Integer> bindingStatusCounts(Result result) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (IntentBindingStatus status : IntentBindingStatus.values()) {
            counts.put(status.name(), 0);
        }
        counts.put("NONE", 0);
        if (result == null || result.plan() == null) {
            return counts;
        }
        for (TurnTask task : result.plan().tasks()) {
            IntentNodeBinding binding = task.governanceBinding();
            String key = binding == null || binding.status() == null ? "NONE" : binding.status().name();
            counts.merge(key, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * Final per-task node-kind counts over the {@code result}'s final plan. Closed vocabulary over
     * {@link IntentKind} plus a synthetic {@code NONE} for tasks whose binding has no node kind
     * (unmatched/failed/malformed-plan). The sum always equals {@code taskCount}.
     */
    private Map<String, Integer> nodeKindCounts(Result result) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (IntentKind kind : IntentKind.values()) {
            counts.put(kind.name(), 0);
        }
        counts.put("NONE", 0);
        if (result == null || result.plan() == null) {
            return counts;
        }
        for (TurnTask task : result.plan().tasks()) {
            IntentNodeBinding binding = task.governanceBinding();
            String key = binding == null || binding.nodeKind() == null ? "NONE" : binding.nodeKind().name();
            counts.merge(key, 1, Integer::sum);
        }
        return counts;
    }

    /** Stable, closed over {@link RouteOutcome}, never null. */
    private static Map<String, Integer> outcomeCounts(Map<String, Integer> raw) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (RouteOutcome outcome : RouteOutcome.values()) {
            counts.put(outcome.name(), 0);
        }
        if (raw != null) {
            raw.forEach((key, value) -> counts.merge(key, value == null ? 0 : value, Integer::sum));
        }
        return counts;
    }

    /**
     * One typed outcome per bound task, so a mixed turn stays reconcilable.
     *
     * <p>When the attempt produced no plan at all there is nothing to attribute per task, so a
     * single synthetic entry keeps attempts and observations in step.</p>
     */
    private List<IntentMetricsRecorder.RouteTaskOutcome> taskOutcomes(Result result) {
        if (result == null || result.plan() == null) {
            String outcome = result == null
                    ? "error" : result.failure().name().toLowerCase(Locale.ROOT);
            return List.of(new IntentMetricsRecorder.RouteTaskOutcome(outcome, "none"));
        }
        return result.plan().tasks().stream()
                .map(TurnTask::governanceBinding)
                .map(binding -> new IntentMetricsRecorder.RouteTaskOutcome(
                        taskOutcomeTag(binding, result.failure()), taskKindTag(binding)))
                .toList();
    }

    /** Low-cardinality per-task outcome drawn from a fixed vocabulary. */
    private String taskOutcomeTag(IntentNodeBinding binding, RouteBindingFailure failure) {
        if (binding == null) {
            return "unknown";
        }
        return switch (binding.status()) {
            case MATCHED -> "success";
            case AMBIGUOUS -> "ambiguous";
            case FAILED -> failure == RouteBindingFailure.NONE
                    ? "failed" : failure.name().toLowerCase(Locale.ROOT);
            default -> "no_match";
        };
    }

    /**
     * The node a user chose in a clarification, or null when this task still needs routing.
     *
     * <p>Only a MATCHED binding carrying a node ID counts. AMBIGUOUS and FAILED bindings from an
     * earlier pass are deliberately re-classified rather than short-circuited.</p>
     */
    private String userResolvedNodeId(TurnTask task) {
        IntentNodeBinding binding = task.governanceBinding();
        return binding != null
                && binding.status() == IntentBindingStatus.MATCHED
                && StringUtils.hasText(binding.nodeId())
                ? binding.nodeId() : null;
    }

    /** Bound node kind for one task; never a node ID or path. */
    private String taskKindTag(IntentNodeBinding binding) {
        return binding == null || binding.nodeKind() == null
                ? "none" : binding.nodeKind().name().toLowerCase(Locale.ROOT);
    }

    /**
     * Hard compatibility filter. This runs before any ordering or model call so a correct node can
     * never be excluded by lexical evidence or sort order.
     */
    private List<IntentNodeDTO> compatibleNodes(TurnTask task,
                                                CurrentIntentTree tree,
                                                IntentTreeQualityValidator.IntentTreeQualityReport quality,
                                                Set<String> currentToolNames,
                                                List<String> authorizedKbIds) {
        boolean hasKb = task.evidenceRequests().stream()
                .anyMatch(request -> request.source() == EvidenceSource.KNOWLEDGE_BASE);
        boolean onlyWeb = !task.evidenceRequests().isEmpty() && task.evidenceRequests().stream()
                .allMatch(request -> request.source() == EvidenceSource.WEB);

        List<IntentNodeDTO> compatible = new ArrayList<>();
        for (IntentNodeDTO node : tree.getNodes()) {
            if (node == null || !StringUtils.hasText(node.getId())
                    || Boolean.FALSE.equals(node.getEnabled())) {
                continue;
            }
            if (node.getIntentKind() == null && !tree.childrenOf(node.getId()).isEmpty()) {
                continue;
            }
            IntentKind kind = effectiveKind(node);
            if (!kindCompatible(task, kind, hasKb, onlyWeb)) {
                continue;
            }
            // Skipping here is per-assistant reachability only: this assistant's allowlist or
            // default knowledge-base scope does not currently cover the node. A reference to a
            // tool or knowledge base that does not exist at all is a HIGH quality finding and has
            // already failed the whole tree closed above; it never reaches this filter.
            if (kind == IntentKind.TOOL && !hasReachableTool(node, currentToolNames)) {
                continue;
            }
            if (kind == IntentKind.KB && !hasReachableKnowledgeBase(node, tree, authorizedKbIds)) {
                continue;
            }
            compatible.add(node);
        }
        // Only nodes the quality report still trusts may be routed automatically.
        return compatible.stream()
                .filter(node -> quality.isAutoRouteEligible(node.getId()))
                .toList();
    }

    private boolean kindCompatible(TurnTask task, IntentKind kind, boolean hasKb, boolean onlyWeb) {
        if (kind == IntentKind.TOOL) {
            return task.operation() == TaskOperation.ACT;
        }
        if (task.operation() == TaskOperation.ACT) {
            return kind == IntentKind.SYSTEM;
        }
        if (hasKb) {
            return kind == IntentKind.KB;
        }
        return !onlyWeb || kind == IntentKind.SYSTEM;
    }

    private boolean hasReachableTool(IntentNodeDTO node, Set<String> currentToolNames) {
        List<String> allowed = node.getAllowedTools();
        return allowed != null && allowed.stream().anyMatch(currentToolNames::contains);
    }

    private boolean hasReachableKnowledgeBase(IntentNodeDTO node,
                                              CurrentIntentTree tree,
                                              List<String> authorizedKbIds) {
        List<String> bound = tree.knowledgeBaseIdsForPath(tree.pathTo(node.getId()), kbInheritanceEnabled);
        if (bound.stream().anyMatch(authorizedKbIds::contains)) {
            return true;
        }
        // A STRICT node with no reachable knowledge base cannot answer; a FALLBACK_ALLOWED one may
        // still use the assistant default scope.
        return node.getScopePolicy() != ScopePolicy.STRICT && !authorizedKbIds.isEmpty();
    }

    /**
     * Deterministic acceptance only for an exact, unique name/alias/reviewed-example match.
     * Containment, token overlap and sort order never auto-route.
     */
    private IntentNodeDTO uniqueExactMatch(String objective, List<IntentNodeDTO> compatible) {
        String normalized = normalize(objective);
        if (!StringUtils.hasText(normalized)) {
            return null;
        }
        List<IntentNodeDTO> hits = compatible.stream()
                .filter(node -> exactLabels(node).contains(normalized))
                .toList();
        // Two exact hits is genuine ambiguity, not a tie to break.
        return hits.size() == 1 ? hits.get(0) : null;
    }

    private Set<String> exactLabels(IntentNodeDTO node) {
        Set<String> labels = new LinkedHashSet<>();
        if (StringUtils.hasText(node.getName())) {
            labels.add(normalize(node.getName()));
        }
        if (node.getAliases() != null) {
            node.getAliases().stream().filter(StringUtils::hasText)
                    .map(this::normalize).forEach(labels::add);
        }
        if (node.getExamples() != null) {
            node.getExamples().stream().filter(StringUtils::hasText)
                    .map(this::normalize).forEach(labels::add);
        }
        return labels;
    }

    private BatchResult classify(TurnTaskPlan plan,
                                 Map<String, List<IntentNodeDTO>> unresolved,
                                 CandidateContext candidateContext) {
        String prompt;
        try {
            List<Map<String, Object>> payload = new ArrayList<>();
            for (TurnTask task : plan.tasks()) {
                List<IntentNodeDTO> candidates = unresolved.get(task.taskId());
                if (candidates == null) {
                    continue;
                }
                payload.add(Map.of(
                        "taskId", task.taskId(),
                        "objective", task.objective(),
                        "operation", task.operation().name(),
                        "sources", task.evidenceRequests().stream()
                                .map(request -> request.source().name()).toList(),
                        "candidates", candidates.stream()
                                .map(node -> candidatePayload(node, candidateContext)).toList()
                ));
            }
            prompt = promptLoader.render(PromptConstants.INTENT_ROUTE_BINDER, Map.of(
                    "taskCandidatesJson", objectMapper.writeValueAsString(payload)));
        } catch (Exception exception) {
            return BatchResult.failure(RouteBindingFailure.MALFORMED);
        }

        int renderedUnits = TextBudgetEstimator.estimateUnits(prompt);
        if (renderedUnits > MAX_ROUTE_INPUT_UNITS) {
            log.warn("Route classifier input exceeds the fixed budget: units={}, max={}, taskCount={}",
                    renderedUnits, MAX_ROUTE_INPUT_UNITS, unresolved.size());
            return BatchResult.failure(RouteBindingFailure.CATALOG_TOO_LARGE);
        }

        try {
            String content = chatModelRouter.route(binderModel).prompt(prompt)
                    .options(ChatOptions.builder()
                            .temperature(TEMPERATURE)
                            .maxTokens(MAX_ROUTE_OUTPUT_TOKENS)
                            .build())
                    .call().content();
            return parseBatch(content, unresolved);
        } catch (Exception exception) {
            RouteBindingFailure failure = isTimeout(exception)
                    ? RouteBindingFailure.TIMEOUT : RouteBindingFailure.PROVIDER_FAILURE;
            log.warn("Intent-node route binding failed: failure={}, taskCount={}",
                    failure, unresolved.size());
            return BatchResult.failure(failure);
        }
    }

    /**
     * The full semantic projection of one candidate.
     *
     * <p>Two leaves may share a name under different parents, and two TOOL leaves may differ only
     * in which tools they reach, so the path and a capability summary are as load-bearing as the
     * description. The summary states availability and scope shape only: never a secret, tool
     * argument, knowledge-base content or provider payload.</p>
     */
    private Map<String, Object> candidatePayload(IntentNodeDTO node, CandidateContext context) {
        IntentKind kind = effectiveKind(node);
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("nodeId", node.getId());
        candidate.put("name", nullToEmpty(node.getName()));
        candidate.put("path", context.tree().pathTo(node.getId()).stream()
                .map(IntentNodeDTO::getName)
                .filter(StringUtils::hasText)
                .toList());
        candidate.put("kind", kind.name());
        candidate.put("description", nullToEmpty(node.getDescription()));
        candidate.put("aliases", node.getAliases() == null ? List.of() : node.getAliases());
        candidate.put("examples", node.getExamples() == null ? List.of() : node.getExamples());
        candidate.put("negativeExamples",
                node.getNegativeExamples() == null ? List.of() : node.getNegativeExamples());
        candidate.put("capability", capabilitySummary(node, kind, context));
        return candidate;
    }

    private Map<String, Object> capabilitySummary(IntentNodeDTO node,
                                                  IntentKind kind,
                                                  CandidateContext context) {
        Map<String, Object> summary = new LinkedHashMap<>();
        switch (kind) {
            case TOOL -> {
                List<String> reachable = node.getAllowedTools() == null ? List.of()
                        : node.getAllowedTools().stream()
                        .filter(context.currentToolNames()::contains).toList();
                summary.put("available", !reachable.isEmpty());
                summary.put("tools", reachable);
            }
            case KB -> {
                List<String> scoped = context.tree()
                        .knowledgeBaseIdsForPath(context.tree().pathTo(node.getId()), kbInheritanceEnabled)
                        .stream().filter(context.authorizedKbIds()::contains).toList();
                boolean fallback = node.getScopePolicy() != ScopePolicy.STRICT
                        && !context.authorizedKbIds().isEmpty();
                summary.put("available", !scoped.isEmpty() || fallback);
                // Count and scope shape only: knowledge-base identifiers and content stay server-side.
                summary.put("boundKnowledgeBaseCount", scoped.size());
                summary.put("scope", scoped.isEmpty() ? "ASSISTANT_DEFAULT" : "NODE_BOUND");
            }
            default -> summary.put("available", true);
        }
        return summary;
    }

    /** The current facts a candidate's capability summary is rendered from. */
    private record CandidateContext(CurrentIntentTree tree,
                                    Set<String> currentToolNames,
                                    List<String> authorizedKbIds) {
    }

    BatchResult parseBatch(String content, Map<String, List<IntentNodeDTO>> unresolved) {
        if (!StringUtils.hasText(content)) {
            return BatchResult.failure(RouteBindingFailure.MALFORMED);
        }
        try {
            JsonNode root = objectMapper.readTree(content.trim());
            if (root == null || !root.isObject() || root.size() != 1
                    || !root.has("bindings") || !root.get("bindings").isArray()) {
                return BatchResult.failure(RouteBindingFailure.MALFORMED);
            }
            Map<String, RouteDecision> result = new LinkedHashMap<>();
            for (JsonNode binding : root.get("bindings")) {
                RouteDecision decision = parseDecision(binding, unresolved, result);
                if (decision == null) {
                    return BatchResult.failure(RouteBindingFailure.MALFORMED);
                }
            }
            if (!result.keySet().equals(unresolved.keySet())) {
                return BatchResult.failure(RouteBindingFailure.MALFORMED);
            }
            return new BatchResult(Map.copyOf(result), RouteBindingFailure.NONE);
        } catch (Exception exception) {
            return BatchResult.failure(RouteBindingFailure.MALFORMED);
        }
    }

    private RouteDecision parseDecision(JsonNode binding,
                                        Map<String, List<IntentNodeDTO>> unresolved,
                                        Map<String, RouteDecision> result) {
        if (!binding.isObject() || binding.size() != 3
                || !binding.hasNonNull("taskId") || !binding.get("taskId").isTextual()
                || !binding.hasNonNull("outcome") || !binding.get("outcome").isTextual()
                || !binding.has("nodeIds") || !binding.get("nodeIds").isArray()) {
            return null;
        }
        String taskId = binding.get("taskId").asText();
        if (!unresolved.containsKey(taskId) || result.containsKey(taskId)) {
            return null;
        }
        RouteOutcome outcome;
        try {
            outcome = RouteOutcome.valueOf(binding.get("outcome").asText());
        } catch (IllegalArgumentException unknown) {
            return null;
        }
        Set<String> allowed = unresolved.get(taskId).stream()
                .map(IntentNodeDTO::getId).collect(java.util.stream.Collectors.toSet());
        List<String> nodeIds = new ArrayList<>();
        for (JsonNode id : binding.get("nodeIds")) {
            if (!id.isTextual() || !allowed.contains(id.asText()) || nodeIds.contains(id.asText())) {
                return null;
            }
            nodeIds.add(id.asText());
        }
        boolean validCardinality = switch (outcome) {
            case MATCH -> nodeIds.size() == 1;
            case AMBIGUOUS -> nodeIds.size() >= 2 && nodeIds.size() <= MAX_AMBIGUOUS_CHOICES;
            case NO_MATCH -> nodeIds.isEmpty();
        };
        if (!validCardinality) {
            return null;
        }
        RouteDecision decision = new RouteDecision(outcome, List.copyOf(nodeIds));
        result.put(taskId, decision);
        return decision;
    }

    private TurnTaskPlan bindWithoutTree(TurnTaskPlan plan, List<String> defaultKbIds) {
        Map<String, IntentNodeBinding> bindings = new HashMap<>();
        plan.tasks().forEach(task -> bindings.put(task.taskId(), unmatchedBinding(task, defaultKbIds)));
        return applyBindings(plan, bindings);
    }

    private IntentNodeBinding matchedBinding(CurrentIntentTree tree, String nodeId) {
        List<IntentNodeDTO> path = tree.pathTo(nodeId);
        IntentNodeDTO leaf = path.get(path.size() - 1);
        IntentKind kind = effectiveKind(leaf);
        ScopePolicy scope = leaf.getScopePolicy() == null
                ? kind == IntentKind.KB ? ScopePolicy.FALLBACK_ALLOWED : ScopePolicy.STRICT
                : leaf.getScopePolicy();
        String pathLabel = path.stream().map(IntentNodeDTO::getName)
                .filter(StringUtils::hasText).collect(java.util.stream.Collectors.joining(" > "));
        return new IntentNodeBinding(
                IntentBindingStatus.MATCHED,
                nodeId,
                kind,
                pathLabel,
                tree.knowledgeBaseIdsForPath(path, kbInheritanceEnabled),
                scope,
                leaf.getAllowedTools(),
                leaf.getSystemPromptOverride(),
                "MATCHED_INTENT_NODE");
    }

    /**
     * Genuine ambiguity blocks execution and hands the task to clarification. It never collapses
     * into an arbitrary pick, and it keeps the competing candidates so clarification can offer
     * exactly the nodes the classifier could not separate.
     */
    private IntentNodeBinding ambiguousBinding(List<String> candidateNodeIds) {
        return new IntentNodeBinding(
                IntentBindingStatus.AMBIGUOUS, null, null, null,
                List.of(), null, List.of(), null, "AMBIGUOUS_INTENT_CANDIDATES",
                candidateNodeIds);
    }

    private IntentNodeBinding unmatchedBinding(TurnTask task, List<String> defaultKbIds) {
        if (task != null && task.operation() == TaskOperation.ACT) {
            return new IntentNodeBinding(
                    IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE, null, IntentKind.TOOL, null,
                    List.of(), ScopePolicy.STRICT, List.of(), null, "NO_AUTHORIZED_TOOL_SCOPE");
        }
        boolean needsKb = task != null && task.evidenceRequests().stream()
                .anyMatch(request -> request.source() == EvidenceSource.KNOWLEDGE_BASE);
        if (!needsKb) {
            return IntentNodeBinding.unmatched();
        }
        if (!defaultKbIds.isEmpty()) {
            return new IntentNodeBinding(
                    IntentBindingStatus.UNMATCHED_DEFAULT_SCOPE, null, IntentKind.KB, null,
                    defaultKbIds, ScopePolicy.STRICT, List.of(), null, "UNMATCHED_AGENT_DEFAULT_KB");
        }
        return new IntentNodeBinding(
                IntentBindingStatus.UNRESOLVED_NO_SCOPE, null, IntentKind.KB, null,
                List.of(), ScopePolicy.STRICT, List.of(), null, "NO_AUTHORIZED_KB_SCOPE");
    }

    private TurnTaskPlan applyFailureBindings(TurnTaskPlan plan,
                                              Map<String, IntentNodeBinding> existing,
                                              RouteBindingFailure failure) {
        String reason = switch (failure) {
            case TIMEOUT -> "ROUTE_BINDING_TIMEOUT";
            case PROVIDER_FAILURE -> "ROUTE_BINDING_PROVIDER_FAILURE";
            case CATALOG_TOO_LARGE -> "FAILED_CATALOG_TOO_LARGE";
            case CATALOG_INVALID -> "FAILED_CATALOG_INVALID";
            default -> "ROUTE_BINDING_MALFORMED";
        };
        Map<String, IntentNodeBinding> bindings = new HashMap<>(existing);
        plan.tasks().forEach(task -> bindings.putIfAbsent(task.taskId(), new IntentNodeBinding(
                IntentBindingStatus.FAILED, null, null, null,
                List.of(), null, List.of(), null, reason)));
        return applyBindings(plan, bindings);
    }

    private TurnTaskPlan applyBindings(TurnTaskPlan plan, Map<String, IntentNodeBinding> bindings) {
        List<TurnTask> tasks = new ArrayList<>();
        for (TurnTask task : plan.tasks()) {
            IntentNodeBinding binding = bindings.getOrDefault(task.taskId(), IntentNodeBinding.unmatched());
            List<EvidenceRequest> requests = task.evidenceRequests().stream().map(request -> {
                if (request.source() != EvidenceSource.KNOWLEDGE_BASE) {
                    return request;
                }
                EvidenceRequestStatus status = request.initialStatus();
                String reason = request.safeReasonCode();
                if (binding.status() == IntentBindingStatus.UNRESOLVED_NO_SCOPE) {
                    status = EvidenceRequestStatus.NO_AUTHORIZED_SCOPE;
                    reason = binding.reasonCode();
                } else if (binding.status() == IntentBindingStatus.FAILED) {
                    status = EvidenceRequestStatus.FAILED;
                    reason = binding.reasonCode();
                }
                return new EvidenceRequest(
                        request.evidenceRequestId(), request.source(), request.query(),
                        binding, status, reason);
            }).toList();
            tasks.add(new TurnTask(
                    task.taskId(), task.objective(), task.operation(), task.executionKind(),
                    binding, requests, task.toolPolicy(), task.missingDimensions()));
        }
        return new TurnTaskPlan(plan.version(), tasks);
    }

    private TurnTask findTask(TurnTaskPlan plan, String taskId) {
        return plan.tasks().stream().filter(task -> task.taskId().equals(taskId)).findFirst().orElse(null);
    }

    private List<String> resolveDefaultKnowledgeBases(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return List.of();
        }
        return knowledgeBaseScopeResolver.resolveActiveIds(agentId);
    }

    private IntentKind effectiveKind(IntentNodeDTO node) {
        return node.getIntentKind() == null ? IntentKind.KB : node.getIntentKind();
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private boolean isTimeout(Throwable throwable) {
        for (Throwable cursor = throwable; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof java.util.concurrent.TimeoutException
                    || cursor.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    public enum RouteOutcome { MATCH, AMBIGUOUS, NO_MATCH }

    public record RouteDecision(RouteOutcome outcome, List<String> nodeIds) {
    }

    public record Result(TurnTaskPlan plan, RouteBindingFailure failure) {
        public boolean successful() {
            return plan != null && failure == RouteBindingFailure.NONE;
        }

        static Result failure(RouteBindingFailure failure) {
            return new Result(null, failure);
        }
    }

    record BatchResult(Map<String, RouteDecision> decisions, RouteBindingFailure failure) {
        boolean successful() {
            return decisions != null && failure == RouteBindingFailure.NONE;
        }

        static BatchResult failure(RouteBindingFailure failure) {
            return new BatchResult(null, failure);
        }
    }
}
