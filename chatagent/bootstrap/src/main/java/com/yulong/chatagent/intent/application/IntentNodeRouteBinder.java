package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Adds governance bindings without changing the planner-owned task semantics. */
@Component
public class IntentNodeRouteBinder {

    public static final String PROMPT_VERSION = "v1";
    public static final double TEMPERATURE = 0.0d;
    public static final int MAX_TOKENS = 384;
    private static final Logger log = LoggerFactory.getLogger(IntentNodeRouteBinder.class);

    private final IntentCandidateGenerator candidateGenerator;
    private final IntentPolicyProfileLoader profileLoader;
    private final IntentTreeQualityValidator qualityValidator;
    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ObjectMapper objectMapper;
    private final AgentKnowledgeBaseScopeResolver knowledgeBaseScopeResolver;
    private final String binderModel;
    private final boolean kbInheritanceEnabled;

    public IntentNodeRouteBinder(IntentCandidateGenerator candidateGenerator,
                                 IntentPolicyProfileLoader profileLoader,
                                 IntentTreeQualityValidator qualityValidator,
                                 PromptLoader promptLoader,
                                 ChatModelRouter chatModelRouter,
                                 ObjectMapper objectMapper,
                                 AgentKnowledgeBaseScopeResolver knowledgeBaseScopeResolver,
                                 @Value("${chatagent.intent.classifier-model:}") String binderModel,
                                 @Value("${chatagent.turn-contract.intent-kb-inheritance-enabled:false}")
                                 boolean kbInheritanceEnabled) {
        this.candidateGenerator = candidateGenerator;
        this.profileLoader = profileLoader;
        this.qualityValidator = qualityValidator;
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.objectMapper = objectMapper;
        this.knowledgeBaseScopeResolver = knowledgeBaseScopeResolver;
        this.binderModel = binderModel;
        this.kbInheritanceEnabled = kbInheritanceEnabled;
    }

    public Result bind(String agentId, TurnTaskPlan plan, IntentTreeSnapshot snapshot) {
        if (plan == null || plan.tasks().isEmpty()) {
            return Result.failure(RouteBindingFailure.MALFORMED);
        }
        List<String> defaultKbIds = resolveDefaultKnowledgeBases(agentId);
        if (snapshot == null || snapshot.isEmpty()) {
            return new Result(bindWithoutTree(plan, defaultKbIds), RouteBindingFailure.NONE);
        }

        IntentPolicyProfile profile = profileLoader.loadConfigured();
        IntentTreeQualityValidator.IntentTreeQualityReport quality =
                qualityValidator.validate(snapshot, profile.minimumReviewedExamples());
        Map<String, List<IntentCandidate>> unresolved = new LinkedHashMap<>();
        Map<String, IntentNodeBinding> bindings = new HashMap<>();
        for (TurnTask task : plan.tasks()) {
            List<IntentCandidate> candidates = compatibleCandidates(
                    task,
                    candidateGenerator.limit(
                            candidateGenerator.generate(snapshot, task.objective()),
                            profile.maxClassifierCandidates()));
            IntentCandidate exact = candidates.stream()
                    .filter(candidate -> quality.isAutoRouteEligible(candidate.node().getId()))
                    .filter(candidate -> candidate.exactNameMatch() || candidate.exactExampleMatch())
                    .findFirst().orElse(null);
            if (exact != null) {
                bindings.put(task.taskId(), matchedBinding(snapshot, exact.node().getId()));
            } else if (candidates.isEmpty()) {
                bindings.put(task.taskId(), unmatchedBinding(task, defaultKbIds));
            } else {
                unresolved.put(task.taskId(), candidates);
            }
        }

        if (!unresolved.isEmpty()) {
            BatchResult classified = classify(plan, unresolved);
            if (!classified.successful()) {
                return new Result(applyFailureBindings(plan, bindings, classified.failure()),
                        classified.failure());
            }
            for (Map.Entry<String, List<IntentCandidate>> entry : unresolved.entrySet()) {
                String nodeId = classified.nodeIds().get(entry.getKey());
                bindings.put(entry.getKey(), nodeId == null
                        ? unmatchedBinding(findTask(plan, entry.getKey()), defaultKbIds)
                        : matchedBinding(snapshot, nodeId));
            }
        }
        return new Result(applyBindings(plan, bindings), RouteBindingFailure.NONE);
    }

    private TurnTaskPlan bindWithoutTree(TurnTaskPlan plan, List<String> defaultKbIds) {
        Map<String, IntentNodeBinding> bindings = new HashMap<>();
        plan.tasks().forEach(task -> bindings.put(task.taskId(), unmatchedBinding(task, defaultKbIds)));
        return applyBindings(plan, bindings);
    }

    private BatchResult classify(TurnTaskPlan plan, Map<String, List<IntentCandidate>> unresolved) {
        try {
            List<Map<String, Object>> payload = new ArrayList<>();
            for (TurnTask task : plan.tasks()) {
                List<IntentCandidate> candidates = unresolved.get(task.taskId());
                if (candidates == null) {
                    continue;
                }
                payload.add(Map.of(
                        "taskId", task.taskId(),
                        "objective", task.objective(),
                        "operation", task.operation().name(),
                        "sources", task.evidenceRequests().stream()
                                .map(request -> request.source().name()).toList(),
                        "candidates", candidates.stream().map(candidate -> Map.of(
                                "nodeId", candidate.node().getId(),
                                "path", candidate.path(),
                                "kind", effectiveKind(candidate.node()).name(),
                                "description", nullToEmpty(candidate.node().getDescription())
                        )).toList()
                ));
            }
            String prompt = promptLoader.render(PromptConstants.INTENT_ROUTE_BINDER, Map.of(
                    "taskCandidatesJson", objectMapper.writeValueAsString(payload)));
            String content = chatModelRouter.route(binderModel).prompt(prompt)
                    .options(ChatOptions.builder().temperature(TEMPERATURE).maxTokens(MAX_TOKENS).build())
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

    BatchResult parseBatch(String content, Map<String, List<IntentCandidate>> unresolved) {
        if (!StringUtils.hasText(content)) {
            return BatchResult.failure(RouteBindingFailure.MALFORMED);
        }
        try {
            JsonNode root = objectMapper.readTree(content.trim());
            if (root == null || !root.isObject() || root.size() != 1
                    || !root.has("bindings") || !root.get("bindings").isArray()) {
                return BatchResult.failure(RouteBindingFailure.MALFORMED);
            }
            Map<String, String> result = new LinkedHashMap<>();
            for (JsonNode binding : root.get("bindings")) {
                if (!binding.isObject() || binding.size() != 2
                        || !binding.has("taskId") || !binding.has("nodeId")
                        || !binding.get("taskId").isTextual()) {
                    return BatchResult.failure(RouteBindingFailure.MALFORMED);
                }
                String taskId = binding.get("taskId").asText();
                if (!unresolved.containsKey(taskId) || result.containsKey(taskId)) {
                    return BatchResult.failure(RouteBindingFailure.MALFORMED);
                }
                JsonNode node = binding.get("nodeId");
                String nodeId = node.isNull() ? null : node.isTextual() ? node.asText() : "\0";
                Set<String> allowlist = unresolved.get(taskId).stream()
                        .map(candidate -> candidate.node().getId())
                        .collect(java.util.stream.Collectors.toSet());
                if ("\0".equals(nodeId) || nodeId != null && !allowlist.contains(nodeId)) {
                    return BatchResult.failure(RouteBindingFailure.MALFORMED);
                }
                result.put(taskId, nodeId);
            }
            if (!result.keySet().equals(unresolved.keySet())) {
                return BatchResult.failure(RouteBindingFailure.MALFORMED);
            }
            return new BatchResult(Map.copyOf(result), RouteBindingFailure.NONE);
        } catch (Exception exception) {
            return BatchResult.failure(RouteBindingFailure.MALFORMED);
        }
    }

    private List<IntentCandidate> compatibleCandidates(TurnTask task, List<IntentCandidate> candidates) {
        boolean hasKb = task.evidenceRequests().stream()
                .anyMatch(request -> request.source() == EvidenceSource.KNOWLEDGE_BASE);
        boolean onlyWeb = !task.evidenceRequests().isEmpty() && task.evidenceRequests().stream()
                .allMatch(request -> request.source() == EvidenceSource.WEB);
        return candidates.stream().filter(candidate -> {
            IntentKind kind = effectiveKind(candidate.node());
            if (kind == IntentKind.TOOL) {
                return task.operation() == TaskOperation.ACT;
            }
            if (task.operation() == TaskOperation.ACT) {
                return kind == IntentKind.TOOL || kind == IntentKind.SYSTEM;
            }
            if (hasKb) {
                return kind == IntentKind.KB;
            }
            return !onlyWeb || kind == IntentKind.SYSTEM;
        }).toList();
    }

    private IntentNodeBinding matchedBinding(IntentTreeSnapshot snapshot, String nodeId) {
        List<IntentNodeDTO> path = snapshot.pathTo(nodeId);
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
                snapshot.knowledgeBaseIdsForPath(path, kbInheritanceEnabled),
                scope,
                leaf.getAllowedTools(),
                leaf.getSystemPromptOverride(),
                "MATCHED_INTENT_NODE");
    }

    private IntentNodeBinding unmatchedBinding(TurnTask task, List<String> defaultKbIds) {
        if (task != null && task.operation() == TaskOperation.ACT) {
            return new IntentNodeBinding(
                    IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE,
                    null,
                    IntentKind.TOOL,
                    null,
                    List.of(),
                    ScopePolicy.STRICT,
                    List.of(),
                    null,
                    "NO_AUTHORIZED_TOOL_SCOPE");
        }
        boolean needsKb = task != null && task.evidenceRequests().stream()
                .anyMatch(request -> request.source() == EvidenceSource.KNOWLEDGE_BASE);
        if (!needsKb) {
            return IntentNodeBinding.unmatched();
        }
        if (!defaultKbIds.isEmpty()) {
            return new IntentNodeBinding(
                    IntentBindingStatus.UNMATCHED_DEFAULT_SCOPE,
                    null,
                    IntentKind.KB,
                    null,
                    defaultKbIds,
                    ScopePolicy.STRICT,
                    List.of(),
                    null,
                    "UNMATCHED_AGENT_DEFAULT_KB");
        }
        return new IntentNodeBinding(
                IntentBindingStatus.UNRESOLVED_NO_SCOPE,
                null,
                IntentKind.KB,
                null,
                List.of(),
                ScopePolicy.STRICT,
                List.of(),
                null,
                "NO_AUTHORIZED_KB_SCOPE");
    }

    private TurnTaskPlan applyFailureBindings(TurnTaskPlan plan,
                                              Map<String, IntentNodeBinding> existing,
                                              RouteBindingFailure failure) {
        String reason = switch (failure) {
            case TIMEOUT -> "ROUTE_BINDING_TIMEOUT";
            case PROVIDER_FAILURE -> "ROUTE_BINDING_PROVIDER_FAILURE";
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

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private boolean isTimeout(Throwable throwable) {
        for (Throwable cursor = throwable; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof java.util.concurrent.TimeoutException
                    || cursor.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    public record Result(TurnTaskPlan plan, RouteBindingFailure failure) {
        public boolean successful() {
            return plan != null && failure == RouteBindingFailure.NONE;
        }

        static Result failure(RouteBindingFailure failure) {
            return new Result(null, failure);
        }
    }

    record BatchResult(Map<String, String> nodeIds, RouteBindingFailure failure) {
        boolean successful() {
            return nodeIds != null && failure == RouteBindingFailure.NONE;
        }

        static BatchResult failure(RouteBindingFailure failure) {
            return new BatchResult(null, failure);
        }
    }
}
