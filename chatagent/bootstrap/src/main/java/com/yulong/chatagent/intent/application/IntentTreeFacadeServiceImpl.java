package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.model.request.SetIntentNodeKnowledgeBasesRequest;
import com.yulong.chatagent.intent.model.request.UpsertIntentNodeRequest;
import com.yulong.chatagent.intent.model.response.CreateIntentNodeResponse;
import com.yulong.chatagent.intent.model.response.GetIntentTreeResponse;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;
import com.yulong.chatagent.intent.model.vo.IntentNodeVO;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.AgentDTO;
import com.yulong.chatagent.support.dto.IntentKnowledgeBaseDTO;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 当前意图树的后台编辑服务。
 *
 * <p>意图树只有一个当前状态：管理员的增删改在短事务提交后即对下一轮生效，
 * 没有草稿、发布或版本激活步骤。事务成功后失效本 JVM 的当前树缓存。</p>
 */
@Service
@RequiredArgsConstructor
public class IntentTreeFacadeServiceImpl implements IntentTreeFacadeService {

    private final InternalAssistantService internalAssistantService;
    private final IntentNodeRepository intentNodeRepository;
    private final IntentKnowledgeBaseRepository intentKnowledgeBaseRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final IntentTreeCacheManager intentTreeCacheManager;
    private final IntentNodeRouteBinder routeBinder;
    private final IntentTreeQualityValidator qualityValidator;
    private final StructuredUserTaskPlanner taskPlanner;
    private final IntentMetricsRecorder metricsRecorder;
    private final IntentStructuralDiagnostics structuralDiagnostics;

    @Override
    public GetIntentTreeResponse getIntentTree() {
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        List<IntentNodeDTO> nodes = intentNodeRepository.findByAgentId(assistant.getId());
        Map<String, List<String>> knowledgeBaseIdsByNodeId = loadKnowledgeBaseIdsByNodeId(nodes);
        return new GetIntentTreeResponse(nodes.stream()
                .map(node -> toNodeVO(node, knowledgeBaseIdsByNodeId.getOrDefault(node.getId(), List.of())))
                .toList());
    }

    @Override
    @Transactional
    public CreateIntentNodeResponse createIntentNode(UpsertIntentNodeRequest request) {
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        List<IntentNodeDTO> currentNodes = intentNodeRepository.findByAgentId(assistant.getId());
        IntentNodeDTO parent = resolveParent(request.getParentId(), currentNodes);
        // 先校验层级关系，避免保存出运行时无法逐层路由的结构。
        validateNodePlacement(null, parent, request.getNodeLevel(), currentNodes);

        LocalDateTime now = LocalDateTime.now();
        IntentNodeDTO node = IntentNodeDTO.builder()
                .id(UUID.randomUUID().toString())
                .agentId(assistant.getId())
                .parentId(emptyToNull(request.getParentId()))
                .nodeLevel(requireNodeLevel(request.getNodeLevel()))
                .name(requireName(request.getName()))
                .description(normalizeNullableText(request.getDescription()))
                .aliases(normalizeList(request.getAliases()))
                .examples(normalizeList(request.getExamples()))
                .negativeExamples(normalizeList(request.getNegativeExamples()))
                .intentKind(resolveIntentKind(request.getNodeLevel(), request.getIntentKind()))
                .scopePolicy(resolveScopePolicy(request.getNodeLevel(), request.getIntentKind(), request.getScopePolicy()))
                .allowedTools(resolveAllowedTools(request.getNodeLevel(), request.getIntentKind(), request.getAllowedTools()))
                .systemPromptOverride(resolveSystemPromptOverride(request.getNodeLevel(), request.getIntentKind(), request.getSystemPromptOverride()))
                .enabled(request.getEnabled() == null ? Boolean.TRUE : request.getEnabled())
                .sortOrder(request.getSortOrder() == null ? currentNodes.size() : request.getSortOrder())
                .createdAt(now)
                .updatedAt(now)
                .build();
        List<IntentNodeDTO> projected = new ArrayList<>(currentNodes);
        projected.add(node);
        Map<String, List<String>> bindings = loadKnowledgeBaseIdsByNodeId(currentNodes);
        requireNoNewQualityFinding(
                assistant.getId(), currentNodes, bindings, projected, bindings);

        if (!intentNodeRepository.save(node)) {
            throw new BizException("Failed to create intent node");
        }
        evictCurrentTreeAfterCommit(assistant.getId());
        return new CreateIntentNodeResponse(node.getId());
    }

    @Override
    @Transactional
    public void updateIntentNode(String nodeId, UpsertIntentNodeRequest request) {
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        List<IntentNodeDTO> currentNodes = intentNodeRepository.findByAgentId(assistant.getId());
        IntentNodeDTO existing = requireCurrentNode(nodeId, assistant.getId(), currentNodes);
        // PATCH 语义：请求里没传的字段沿用已有值；传了 parent/level 时才尝试移动节点。
        String targetParentId = request.getParentId() != null ? emptyToNull(request.getParentId()) : existing.getParentId();
        IntentNodeLevel targetNodeLevel = request.getNodeLevel() != null ? request.getNodeLevel() : existing.getNodeLevel();
        IntentNodeDTO parent = resolveParent(targetParentId, currentNodes, nodeId);
        validateNodePlacement(existing, parent, targetNodeLevel, currentNodes);

        IntentKind targetIntentKind = resolveIntentKind(
                targetNodeLevel,
                request.getIntentKind() != null ? request.getIntentKind() : existing.getIntentKind()
        );

        IntentNodeDTO updated = IntentNodeDTO.builder()
                .id(existing.getId())
                .agentId(existing.getAgentId())
                .parentId(targetParentId)
                .nodeLevel(targetNodeLevel)
                .name(request.getName() != null ? requireName(request.getName()) : existing.getName())
                .description(request.getDescription() != null ? normalizeNullableText(request.getDescription()) : existing.getDescription())
                .aliases(request.getAliases() != null ? normalizeList(request.getAliases()) : normalizeList(existing.getAliases()))
                .examples(request.getExamples() != null ? normalizeList(request.getExamples()) : normalizeList(existing.getExamples()))
                .negativeExamples(request.getNegativeExamples() != null
                        ? normalizeList(request.getNegativeExamples()) : normalizeList(existing.getNegativeExamples()))
                .intentKind(targetIntentKind)
                .scopePolicy(resolveScopePolicy(
                        targetNodeLevel,
                        targetIntentKind,
                        request.getScopePolicy() != null ? request.getScopePolicy() : existing.getScopePolicy()
                ))
                .allowedTools(resolveAllowedTools(
                        targetNodeLevel,
                        targetIntentKind,
                        request.getAllowedTools() != null ? request.getAllowedTools() : existing.getAllowedTools()
                ))
                .systemPromptOverride(resolveSystemPromptOverride(
                        targetNodeLevel,
                        targetIntentKind,
                        request.getSystemPromptOverride() != null ? request.getSystemPromptOverride() : existing.getSystemPromptOverride()
                ))
                .enabled(request.getEnabled() != null ? request.getEnabled() : existing.getEnabled())
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : existing.getSortOrder())
                .createdAt(existing.getCreatedAt())
                .updatedAt(LocalDateTime.now())
                .build();

        Map<String, List<String>> currentBindings = loadKnowledgeBaseIdsByNodeId(currentNodes);
        List<IntentNodeDTO> projected = currentNodes.stream()
                .map(candidate -> nodeId.equals(candidate.getId()) ? updated : candidate)
                .toList();
        Map<String, List<String>> projectedBindings = currentBindings;
        if (updated.getIntentKind() != IntentKind.KB) {
            // The projection must show the same tree the commit below will leave behind, including
            // the knowledge-base bindings this update drops.
            projectedBindings = new LinkedHashMap<>(currentBindings);
            projectedBindings.remove(nodeId);
        }
        requireNoNewQualityFinding(
                assistant.getId(), currentNodes, currentBindings, projected, projectedBindings);

        if (!intentNodeRepository.update(updated)) {
            throw new BizException("Failed to update intent node: " + nodeId);
        }

        if (updated.getIntentKind() != IntentKind.KB) {
            // 节点从 KB 改成 TOOL/SYSTEM 后，原先的知识库绑定已经没有意义，需要清理。
            intentKnowledgeBaseRepository.deleteByIntentNodeIds(List.of(nodeId));
        }
        evictCurrentTreeAfterCommit(assistant.getId());
    }

    @Override
    @Transactional
    public void deleteIntentNode(String nodeId) {
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        List<IntentNodeDTO> currentNodes = intentNodeRepository.findByAgentId(assistant.getId());
        requireCurrentNode(nodeId, assistant.getId(), currentNodes);

        // 删除不是只删单个节点，而是按 parentId 关系收集整棵子树，连同绑定一起删。
        List<String> subtreeIds = collectSubtreeIds(nodeId, currentNodes);
        intentKnowledgeBaseRepository.deleteByIntentNodeIds(subtreeIds);
        if (!intentNodeRepository.deleteByIds(subtreeIds)) {
            throw new BizException("Failed to delete intent node: " + nodeId);
        }
        evictCurrentTreeAfterCommit(assistant.getId());
    }

    @Override
    @Transactional
    public void setIntentNodeKnowledgeBases(String nodeId, SetIntentNodeKnowledgeBasesRequest request) {
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        List<IntentNodeDTO> currentNodes = intentNodeRepository.findByAgentId(assistant.getId());
        IntentNodeDTO node = requireCurrentNode(nodeId, assistant.getId(), currentNodes);
        if (node.getIntentKind() != IntentKind.KB) {
            throw new BizException("Only KB intent nodes can bind knowledge bases");
        }

        // 绑定前要求知识库存在且 ACTIVE，避免运行时命中一个不可检索/已下线的知识库。
        List<String> requestedIds = normalizeList(request == null ? null : request.getKnowledgeBaseIds());
        List<String> activeIds = knowledgeBaseRepository.filterActiveIds(requestedIds);
        if (requestedIds.size() != activeIds.size()) {
            throw new BizException("Only existing ACTIVE knowledge bases can be bound to one intent node");
        }

        Map<String, List<String>> currentBindings = loadKnowledgeBaseIdsByNodeId(currentNodes);
        Map<String, List<String>> projectedBindings = new LinkedHashMap<>(currentBindings);
        projectedBindings.put(nodeId, activeIds);
        requireNoNewQualityFinding(
                assistant.getId(), currentNodes, currentBindings, currentNodes, projectedBindings);

        intentKnowledgeBaseRepository.deleteByIntentNodeIds(List.of(nodeId));
        if (!activeIds.isEmpty()) {
            LocalDateTime now = LocalDateTime.now();
            List<IntentKnowledgeBaseDTO> bindings = activeIds.stream()
                    .map(knowledgeBaseId -> IntentKnowledgeBaseDTO.builder()
                            .id(UUID.randomUUID().toString())
                            .intentNodeId(nodeId)
                            .knowledgeBaseId(knowledgeBaseId)
                            .createdAt(now)
                            .build())
                    .toList();
            if (!intentKnowledgeBaseRepository.saveAll(bindings)) {
                throw new BizException("Failed to update knowledge-base bindings for intent node: " + nodeId);
            }
        }
        evictCurrentTreeAfterCommit(assistant.getId());
    }

    @Override
    public RoutePreviewResponse routePreview(RoutePreviewRequest request) {
        long startedAtNanos = System.nanoTime();
        RoutePreviewResponse response = null;
        try {
            response = doRoutePreview(request);
            return response;
        } finally {
            // One outcome and one latency sample per admin preview, so its cost is attributable.
            // Neither the previewed text nor the rendered prompt is ever a tag.
            metricsRecorder.recordRoutePreview(
                    response == null ? "error" : previewOutcomeTag(response),
                    Duration.ofNanos(System.nanoTime() - startedAtNanos).toMillis());
        }
    }

    private String previewOutcomeTag(RoutePreviewResponse response) {
        return response.getStatus() == null
                ? "unknown" : response.getStatus().name().toLowerCase(java.util.Locale.ROOT);
    }

    private RoutePreviewResponse doRoutePreview(RoutePreviewRequest request) {
        if (request == null || !StringUtils.hasText(request.getTaskText())) {
            throw new BizException("taskText is required");
        }
        // Enforce the documented character bound here, in the service layer, alongside the
        // other intent-request validations. A bounded input keeps the rendered classifier prompt
        // inside the route input budget and avoids exercising the model on diagnostic overflow.
        String taskText = request.getTaskText().trim();
        if (taskText.length() > RoutePreviewRequest.MAX_TASK_TEXT_CHARS) {
            throw new BizException("taskText must not exceed " + RoutePreviewRequest.MAX_TASK_TEXT_CHARS + " characters");
        }
        // Read-only: no transaction, no cache mutation, no dispatch. The preview runs the same
        // production task planning the routed turn runs, then the same binder against the current
        // tree/catalog, so an administrator sees the decision a real turn would make. Planning is
        // what supplies the operation and evidence sources the binder filters on; fabricating them
        // here would make every tool action look like a knowledge-base question.
        AgentDTO assistant = internalAssistantService.getRequiredAssistant();
        StructuredUserTaskPlanner.Result planned = taskPlanner.plan(new TurnPreparationContext(
                assistant.getId(), null, null, taskText, List.of(), false, false, null));
        if (!planned.successful()) {
            return new RoutePreviewResponse(IntentBindingStatus.FAILED, null,
                    "PREVIEW_TASK_PLAN_FAILED", false);
        }
        if (planned.plan().tasks().size() != 1) {
            // Silently previewing only the first task would report a route the real turn never takes.
            return new RoutePreviewResponse(IntentBindingStatus.FAILED, null,
                    "PREVIEW_MULTIPLE_TASKS", false);
        }
        CurrentIntentTree currentTree = intentTreeCacheManager.loadCurrentTree(assistant.getId());
        structuralDiagnostics.logStructuralShape(planned.plan(), currentTree);
        IntentNodeRouteBinder.Result bound =
                routeBinder.bind(assistant.getId(), planned.plan(), currentTree);

        if (bound.plan() == null) {
            // CATALOG_INVALID / CATALOG_TOO_LARGE / provider failure: surface the typed failure
            // without leaking the rendered prompt or provider output.
            return new RoutePreviewResponse(IntentBindingStatus.FAILED, null, failureReason(bound.failure()),
                    false);
        }
        IntentBindingStatus status = bound.plan().tasks().get(0).governanceBinding().status();
        String nodeId = bound.plan().tasks().get(0).governanceBinding().nodeId();
        String reasonCode = bound.plan().tasks().get(0).governanceBinding().reasonCode();
        boolean treeRoutable = bound.failure() == RouteBindingFailure.NONE
                && status != IntentBindingStatus.FAILED;
        return new RoutePreviewResponse(status, nodeId, reasonCode, treeRoutable);
    }

    private String failureReason(RouteBindingFailure failure) {
        return switch (failure) {
            case CATALOG_INVALID -> "FAILED_CATALOG_INVALID";
            case CATALOG_TOO_LARGE -> "FAILED_CATALOG_TOO_LARGE";
            case TIMEOUT -> "ROUTE_BINDING_TIMEOUT";
            case PROVIDER_FAILURE -> "ROUTE_BINDING_PROVIDER_FAILURE";
            default -> "ROUTE_BINDING_MALFORMED";
        };
    }

    /**
     * Runs the shared runtime quality gate against the tree this write would leave behind.
     *
     * <p>The administrator write path and every routed turn use the same
     * {@link IntentTreeQualityValidator} and the same finding set, so a node can never be accepted
     * here and then refused automatic routing at runtime. That includes the node-local MEDIUM codes:
     * a leaf saved without a description or without enough reviewed examples would silently lose
     * auto-route eligibility, which is not what a successful admin write should mean.</p>
     *
     * <p>Only findings the edit <em>introduces</em> are rejected. A tree that is already unhealthy
     * must stay editable, otherwise an administrator could never repair it through the API.</p>
     *
     * <p>Consequence worth knowing when building a tree incrementally: a node with no children is a
     * routable leaf, so a DOMAIN or CATEGORY created before its children must already carry a
     * description and at least {@link IntentTreeQualityValidator#MIN_REVIEWED_EXAMPLES} reviewed
     * examples. The rejection names the exact finding codes so the caller can fix it.</p>
     */
    private void requireNoNewQualityFinding(String agentId,
                                            List<IntentNodeDTO> currentNodes,
                                            Map<String, List<String>> currentBindings,
                                            List<IntentNodeDTO> projectedNodes,
                                            Map<String, List<String>> projectedBindings) {
        Set<String> existing = qualityFindingKeys(agentId, currentNodes, currentBindings);
        Set<String> introduced = new LinkedHashSet<>(
                qualityFindingKeys(agentId, projectedNodes, projectedBindings));
        introduced.removeAll(existing);
        if (!introduced.isEmpty()) {
            throw new BizException("Intent tree change rejected by the catalog quality gate: " + introduced);
        }
    }

    private Set<String> qualityFindingKeys(String agentId,
                                           List<IntentNodeDTO> nodes,
                                           Map<String, List<String>> knowledgeBaseIdsByNodeId) {
        CurrentIntentTree tree = new CurrentIntentTree(agentId, nodes, knowledgeBaseIdsByNodeId);
        return qualityValidator.validate(tree).findings().stream()
                .map(finding -> finding.code() + ":" + finding.nodeIds())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 事务提交后才失效缓存，避免回滚的写入把旧树从缓存里挤掉。
     */
    private void evictCurrentTreeAfterCommit(String agentId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            intentTreeCacheManager.evictCurrentTree(agentId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                intentTreeCacheManager.evictCurrentTree(agentId);
            }
        });
    }

    private Map<String, List<String>> loadKnowledgeBaseIdsByNodeId(List<IntentNodeDTO> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> knowledgeBaseIdsByNodeId = new LinkedHashMap<>();
        for (IntentKnowledgeBaseDTO binding : intentKnowledgeBaseRepository.findByIntentNodeIds(
                nodes.stream().map(IntentNodeDTO::getId).toList()
        )) {
            // 一个 KB intent 可以绑定多个知识库，所以这里按 nodeId 聚合成 List。
            knowledgeBaseIdsByNodeId.computeIfAbsent(binding.getIntentNodeId(), ignored -> new ArrayList<>())
                    .add(binding.getKnowledgeBaseId());
        }
        return knowledgeBaseIdsByNodeId;
    }

    private IntentNodeVO toNodeVO(IntentNodeDTO node, List<String> knowledgeBaseIds) {
        return IntentNodeVO.builder()
                .id(node.getId())
                .parentId(node.getParentId())
                .nodeLevel(node.getNodeLevel())
                .name(node.getName())
                .description(node.getDescription())
                .aliases(normalizeList(node.getAliases()))
                .examples(normalizeList(node.getExamples()))
                .negativeExamples(normalizeList(node.getNegativeExamples()))
                .intentKind(node.getIntentKind())
                .scopePolicy(node.getScopePolicy())
                .allowedTools(normalizeList(node.getAllowedTools()))
                .systemPromptOverride(node.getSystemPromptOverride())
                .enabled(node.getEnabled())
                .sortOrder(node.getSortOrder())
                .knowledgeBaseIds(knowledgeBaseIds == null ? List.of() : List.copyOf(knowledgeBaseIds))
                .build();
    }

    private IntentNodeDTO requireCurrentNode(String nodeId, String agentId, List<IntentNodeDTO> currentNodes) {
        IntentNodeDTO node = currentNodes.stream()
                .filter(candidate -> nodeId.equals(candidate.getId()))
                .findFirst()
                .orElse(null);
        if (node == null || !agentId.equals(node.getAgentId())) {
            throw new BizException("Intent node not found: " + nodeId);
        }
        return node;
    }

    private IntentNodeDTO resolveParent(String parentId, List<IntentNodeDTO> currentNodes) {
        return resolveParent(parentId, currentNodes, null);
    }

    private IntentNodeDTO resolveParent(String parentId, List<IntentNodeDTO> currentNodes, String selfNodeId) {
        String normalizedParentId = emptyToNull(parentId);
        if (!StringUtils.hasText(normalizedParentId)) {
            return null;
        }
        IntentNodeDTO parent = currentNodes.stream()
                .filter(node -> normalizedParentId.equals(node.getId()))
                .findFirst()
                .orElseThrow(() -> new BizException("Parent intent node not found: " + normalizedParentId));
        if (selfNodeId != null && selfNodeId.equals(parent.getId())) {
            throw new BizException("Intent node cannot be its own parent");
        }
        return parent;
    }

    /**
     * 校验意图树的结构约束。
     *
     * <p>运行时按 DOMAIN -> CATEGORY -> TOPIC 逐层评估候选，
     * 所以后台必须保证层级清晰，否则 childrenOf/current path 会失去语义。</p>
     */
    private void validateNodePlacement(IntentNodeDTO existingNode,
                                       IntentNodeDTO parent,
                                       IntentNodeLevel targetLevel,
                                       List<IntentNodeDTO> currentNodes) {
        if (targetLevel == null) {
            throw new BizException("Intent node level is required");
        }
        if (parent == null) {
            if (targetLevel != IntentNodeLevel.DOMAIN) {
                throw new BizException("Root intent nodes must use DOMAIN level");
            }
        } else if (parent.getNodeLevel() == IntentNodeLevel.DOMAIN) {
            if (targetLevel != IntentNodeLevel.CATEGORY) {
                throw new BizException("Children of DOMAIN nodes must use CATEGORY level");
            }
        } else if (parent.getNodeLevel() == IntentNodeLevel.CATEGORY) {
            if (targetLevel != IntentNodeLevel.TOPIC) {
                throw new BizException("Children of CATEGORY nodes must use TOPIC level");
            }
        } else {
            throw new BizException("TOPIC nodes cannot have child nodes");
        }

        if (existingNode != null && parent != null) {
            // 移动节点时不能把它挂到自己的子孙节点下面，否则 parentId 链路会形成环。
            Set<String> descendantIds = new LinkedHashSet<>(collectSubtreeIds(existingNode.getId(), currentNodes));
            if (descendantIds.contains(parent.getId())) {
                throw new BizException("Intent node cannot be moved under its own descendant");
            }
        }
    }

    private List<String> collectSubtreeIds(String rootNodeId, List<IntentNodeDTO> currentNodes) {
        Map<String, List<String>> childrenByParentId = new LinkedHashMap<>();
        for (IntentNodeDTO node : currentNodes) {
            // 数据库存的是扁平 id + parent_id，这里临时聚合成 parent -> children 的索引。
            childrenByParentId.computeIfAbsent(emptyToNull(node.getParentId()), ignored -> new ArrayList<>())
                    .add(node.getId());
        }

        List<String> subtreeIds = new ArrayList<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(rootNodeId);
        while (!queue.isEmpty()) {
            String currentId = queue.removeFirst();
            subtreeIds.add(currentId);
            for (String childId : childrenByParentId.getOrDefault(currentId, List.of())) {
                queue.addLast(childId);
            }
        }
        // 这里返回 id 列表即可；真正的级联删除依赖 deleteByIds，不依赖顺序。
        subtreeIds.sort(Comparator.reverseOrder());
        return subtreeIds;
    }

    private String requireName(String name) {
        if (!StringUtils.hasText(name)) {
            throw new BizException("Intent node name is required");
        }
        return name.trim();
    }

    private IntentNodeLevel requireNodeLevel(IntentNodeLevel nodeLevel) {
        if (nodeLevel == null) {
            throw new BizException("Intent node level is required");
        }
        return nodeLevel;
    }

    private IntentKind resolveIntentKind(IntentNodeLevel nodeLevel, IntentKind intentKind) {
        if (nodeLevel != IntentNodeLevel.TOPIC) {
            // 非叶子节点只承担分类，不代表最终处理类型。
            return null;
        }
        if (intentKind == null) {
            throw new BizException("TOPIC nodes must declare an intent kind");
        }
        return intentKind;
    }

    private ScopePolicy resolveScopePolicy(IntentNodeLevel nodeLevel,
                                           IntentKind intentKind,
                                           ScopePolicy scopePolicy) {
        if (nodeLevel != IntentNodeLevel.TOPIC || intentKind == null) {
            return null;
        }
        if (intentKind == IntentKind.KB) {
            // KB 意图允许配置是否 fallback 到全局知识库；默认允许，避免绑定缺失时完全不可答。
            return scopePolicy == null ? ScopePolicy.FALLBACK_ALLOWED : scopePolicy;
        }
        // TOOL/SYSTEM 不走知识库检索，scopePolicy 固定为 STRICT，避免运行时误以为可以扩散检索范围。
        return ScopePolicy.STRICT;
    }

    private List<String> resolveAllowedTools(IntentNodeLevel nodeLevel, IntentKind intentKind, List<String> allowedTools) {
        if (nodeLevel != IntentNodeLevel.TOPIC || intentKind != IntentKind.TOOL) {
            return List.of();
        }
        return normalizeList(allowedTools);
    }

    private String resolveSystemPromptOverride(IntentNodeLevel nodeLevel, IntentKind intentKind, String systemPromptOverride) {
        if (nodeLevel != IntentNodeLevel.TOPIC || intentKind != IntentKind.SYSTEM) {
            return null;
        }
        return normalizeNullableText(systemPromptOverride);
    }

    private List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .toList();
    }

    private String normalizeNullableText(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    private String emptyToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
