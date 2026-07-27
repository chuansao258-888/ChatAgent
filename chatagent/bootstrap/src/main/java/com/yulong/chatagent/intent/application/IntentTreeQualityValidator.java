package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Produces a content-free quality report for one current intent tree.
 *
 * <p>The same report serves the administrator write path (early feedback) and every routed turn
 * (defence against rows written around the admin API). Severity has one fixed meaning so that
 * exact matching and the classifier cannot disagree about what a finding implies:</p>
 *
 * <ul>
 *   <li>{@code HIGH} — the tree is unsafe to route at all this turn.</li>
 *   <li>{@code MEDIUM} — only the named node loses auto-route eligibility; healthy siblings still route.</li>
 * </ul>
 *
 * <p>An unmapped or unknown code is treated as {@code HIGH} so a new finding cannot default to
 * being ignored.</p>
 */
@Component
public class IntentTreeQualityValidator {

    /** Reviewed positive examples a leaf needs before it may be matched deterministically. */
    public static final int MIN_REVIEWED_EXAMPLES = 2;

    private final AgentToolCatalogService toolCatalogService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;

    public IntentTreeQualityValidator(AgentToolCatalogService toolCatalogService,
                                      KnowledgeBaseRepository knowledgeBaseRepository) {
        this.toolCatalogService = toolCatalogService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
    }

    public IntentTreeQualityReport validate(CurrentIntentTree tree) {
        if (tree == null || tree.isEmpty()) {
            return new IntentTreeQualityReport(List.of(), Set.of());
        }
        List<QualityFinding> findings = new ArrayList<>();
        Set<String> eligible = new LinkedHashSet<>();
        for (IntentNodeDTO node : routableNodes(tree)) {
            if (StringUtils.hasText(node.getId())) {
                eligible.add(node.getId());
            }
        }
        checkStructure(tree, findings, eligible);
        checkCapabilityReferences(tree, findings, eligible);
        checkDuplicateSiblingNamesAndAliases(tree, findings, eligible);
        checkLeafDescriptions(tree, findings, eligible);
        checkDuplicateExamples(tree, findings, eligible);
        checkPositiveNegativeConflicts(tree, findings, eligible);
        return new IntentTreeQualityReport(findings, eligible);
    }

    /**
     * Structural integrity of the parent chain and the fixed DOMAIN → CATEGORY → TOPIC levels.
     *
     * <p>These are HIGH because a dangling parent, a parent cycle or a wrong level makes every
     * path-based decision meaningless, not just the offending node's own decision. Rows written
     * around the admin API are exactly the case this defends against.</p>
     */
    private void checkStructure(CurrentIntentTree tree,
                                List<QualityFinding> findings,
                                Set<String> eligible) {
        for (IntentNodeDTO node : tree.getNodes()) {
            if (node == null || !StringUtils.hasText(node.getId())) {
                continue;
            }
            String parentId = emptyToNull(node.getParentId());
            IntentNodeDTO parent = parentId == null ? null : tree.findNode(parentId);
            if (parentId != null && parent == null) {
                addHigh(findings, eligible, "unknown_parent_reference", node.getId());
                continue;
            }
            if (parentId != null && tree.pathTo(node.getId()).isEmpty()) {
                // pathTo returns empty only when the parent chain revisits a node.
                addHigh(findings, eligible, "parent_cycle", node.getId());
                continue;
            }
            if (!validLevel(node.getNodeLevel(), parent)) {
                addHigh(findings, eligible, "invalid_node_level", node.getId());
                continue;
            }
            if (node.getNodeLevel() == IntentNodeLevel.TOPIC
                    && !tree.childrenOf(node.getId()).isEmpty()) {
                addHigh(findings, eligible, "invalid_node_level", node.getId());
            }
        }
    }

    private boolean validLevel(IntentNodeLevel level, IntentNodeDTO parent) {
        if (level == null) {
            return false;
        }
        if (parent == null) {
            return level == IntentNodeLevel.DOMAIN;
        }
        if (parent.getNodeLevel() == IntentNodeLevel.DOMAIN) {
            return level == IntentNodeLevel.CATEGORY;
        }
        // A TOPIC parent, or a parent with no level at all, cannot legitimately have children.
        return parent.getNodeLevel() == IntentNodeLevel.CATEGORY && level == IntentNodeLevel.TOPIC;
    }

    /**
     * Tool and knowledge-base references a leaf declares must still exist.
     *
     * <p>"Unknown" here means the registry has no such tool at all, or the knowledge base is
     * missing/not ACTIVE — not merely that one assistant's current scope excludes it. Per-assistant
     * reachability stays a route-time compatibility decision so a narrower allowlist never
     * invalidates the whole catalog.</p>
     */
    private void checkCapabilityReferences(CurrentIntentTree tree,
                                           List<QualityFinding> findings,
                                           Set<String> eligible) {
        Set<String> knownToolNames = toolCatalogService.knownToolNames();
        for (IntentNodeDTO node : routableNodes(tree)) {
            if (node.getIntentKind() != IntentKind.TOOL || node.getAllowedTools() == null) {
                continue;
            }
            boolean unknown = node.getAllowedTools().stream()
                    .filter(StringUtils::hasText)
                    .anyMatch(name -> !knownToolNames.contains(name));
            if (unknown) {
                addHigh(findings, eligible, "unknown_tool_reference", node.getId());
            }
        }

        List<String> boundKnowledgeBaseIds = tree.allKnowledgeBaseIds();
        if (boundKnowledgeBaseIds.isEmpty()) {
            return;
        }
        Set<String> activeIds = Set.copyOf(knowledgeBaseRepository.filterActiveIds(boundKnowledgeBaseIds));
        for (IntentNodeDTO node : routableNodes(tree)) {
            boolean unknown = tree.knowledgeBaseIdsForNode(node.getId()).stream()
                    .anyMatch(id -> !activeIds.contains(id));
            if (unknown) {
                addHigh(findings, eligible, "unknown_knowledge_base_reference", node.getId());
            }
        }
    }

    private void addHigh(List<QualityFinding> findings, Set<String> eligible, String code, String nodeId) {
        eligible.remove(nodeId);
        findings.add(new QualityFinding(Severity.HIGH, code, List.of(nodeId), 1));
    }

    private String emptyToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    /**
     * Sibling collisions are HIGH: two nodes answering to the same name or alias make any
     * deterministic match ambiguous, and the tree cannot be routed safely until an administrator
     * resolves it.
     */
    private void checkDuplicateSiblingNamesAndAliases(CurrentIntentTree tree,
                                                      List<QualityFinding> findings,
                                                      Set<String> eligible) {
        for (List<IntentNodeDTO> siblings : groupByParent(tree).values()) {
            Map<String, List<String>> idsByLabel = new HashMap<>();
            for (IntentNodeDTO node : siblings) {
                if (!StringUtils.hasText(node.getId())) {
                    continue;
                }
                for (String label : labelsOf(node)) {
                    idsByLabel.computeIfAbsent(label, ignored -> new ArrayList<>()).add(node.getId());
                }
            }
            idsByLabel.values().stream()
                    .filter(ids -> new LinkedHashSet<>(ids).size() > 1)
                    .forEach(ids -> {
                        List<String> distinct = List.copyOf(new LinkedHashSet<>(ids));
                        eligible.removeAll(distinct);
                        findings.add(new QualityFinding(
                                Severity.HIGH, "duplicate_sibling_name_or_alias", distinct, distinct.size()));
                    });
        }
    }

    /** Thin leaves only lose their own eligibility; the rest of the tree stays routable. */
    private void checkLeafDescriptions(CurrentIntentTree tree,
                                       List<QualityFinding> findings,
                                       Set<String> eligible) {
        for (IntentNodeDTO node : routableNodes(tree)) {
            List<String> codes = new ArrayList<>();
            if (!StringUtils.hasText(node.getDescription())) {
                codes.add("blank_leaf_description");
            }
            long examples = node.getExamples() == null ? 0L : node.getExamples().stream()
                    .filter(StringUtils::hasText)
                    .map(this::normalize)
                    .distinct()
                    .count();
            if (examples < MIN_REVIEWED_EXAMPLES) {
                codes.add("insufficient_reviewed_examples");
            }
            for (String code : codes) {
                eligible.remove(node.getId());
                findings.add(new QualityFinding(Severity.MEDIUM, code, List.of(node.getId()), 1));
            }
        }
    }

    private void checkDuplicateExamples(CurrentIntentTree tree,
                                        List<QualityFinding> findings,
                                        Set<String> eligible) {
        for (List<IntentNodeDTO> siblings : groupByParent(tree).values()) {
            Map<String, Set<String>> ownersByExample = new HashMap<>();
            for (IntentNodeDTO node : siblings) {
                if (!StringUtils.hasText(node.getId()) || node.getExamples() == null) {
                    continue;
                }
                for (String example : node.getExamples()) {
                    if (StringUtils.hasText(example)) {
                        ownersByExample.computeIfAbsent(normalize(example), ignored -> new LinkedHashSet<>())
                                .add(node.getId());
                    }
                }
            }
            ownersByExample.values().stream().filter(ids -> ids.size() > 1).forEach(ids -> {
                eligible.removeAll(ids);
                List<String> orderedIds = List.copyOf(ids);
                findings.add(new QualityFinding(Severity.HIGH, "duplicate_sibling_example",
                        orderedIds, orderedIds.size()));
            });
        }
    }

    /**
     * A node that both claims and rejects the same phrasing gives the classifier contradictory
     * supervision, so it is HIGH rather than a node-local warning.
     */
    private void checkPositiveNegativeConflicts(CurrentIntentTree tree,
                                                List<QualityFinding> findings,
                                                Set<String> eligible) {
        for (IntentNodeDTO node : routableNodes(tree)) {
            if (node.getExamples() == null || node.getNegativeExamples() == null) {
                continue;
            }
            Set<String> positives = new LinkedHashSet<>();
            node.getExamples().stream().filter(StringUtils::hasText)
                    .map(this::normalize).forEach(positives::add);
            boolean conflict = node.getNegativeExamples().stream()
                    .filter(StringUtils::hasText)
                    .map(this::normalize)
                    .anyMatch(positives::contains);
            if (conflict) {
                eligible.remove(node.getId());
                findings.add(new QualityFinding(
                        Severity.HIGH, "positive_negative_conflict", List.of(node.getId()), 1));
            }
        }
    }

    private List<String> labelsOf(IntentNodeDTO node) {
        Set<String> labels = new LinkedHashSet<>();
        if (StringUtils.hasText(node.getName())) {
            labels.add(normalize(node.getName()));
        }
        if (node.getAliases() != null) {
            node.getAliases().stream().filter(StringUtils::hasText)
                    .map(this::normalize).forEach(labels::add);
        }
        return List.copyOf(labels);
    }

    private List<IntentNodeDTO> routableNodes(CurrentIntentTree tree) {
        return tree.getNodes().stream()
                .filter(node -> node != null && StringUtils.hasText(node.getId()))
                .filter(node -> !Boolean.FALSE.equals(node.getEnabled()))
                .filter(node -> node.getIntentKind() != null || tree.childrenOf(node.getId()).isEmpty())
                .toList();
    }

    private Map<String, List<IntentNodeDTO>> groupByParent(CurrentIntentTree tree) {
        Map<String, List<IntentNodeDTO>> groups = new HashMap<>();
        for (IntentNodeDTO node : tree.getNodes()) {
            if (node != null && !Boolean.FALSE.equals(node.getEnabled())) {
                groups.computeIfAbsent(node.getParentId() == null ? "__root__" : node.getParentId(),
                        ignored -> new ArrayList<>()).add(node);
            }
        }
        return groups;
    }

    private String normalize(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    public enum Severity { LOW, MEDIUM, HIGH }

    public record QualityFinding(
            Severity severity,
            String code,
            List<String> nodeIds,
            int affectedCount
    ) {
        public QualityFinding {
            nodeIds = nodeIds == null ? List.of() : List.copyOf(nodeIds);
            affectedCount = Math.max(affectedCount, 0);
        }
    }

    public record IntentTreeQualityReport(
            List<QualityFinding> findings,
            Set<String> autoRouteEligibleNodeIds
    ) {
        /** Codes whose meaning is node-local. Anything else fails the whole tree closed. */
        private static final Set<String> NODE_LOCAL_CODES =
                Set.of("blank_leaf_description", "insufficient_reviewed_examples");

        public IntentTreeQualityReport {
            findings = findings == null ? List.of() : List.copyOf(findings);
            autoRouteEligibleNodeIds = autoRouteEligibleNodeIds == null
                    ? Set.of() : Set.copyOf(autoRouteEligibleNodeIds);
        }

        public boolean isAutoRouteEligible(String nodeId) {
            return nodeId != null && autoRouteEligibleNodeIds.contains(nodeId);
        }

        /**
         * Whether the whole tree must fail closed this turn. Only the explicitly node-local
         * MEDIUM codes are survivable; unknown codes fail closed by default.
         */
        public boolean treeUnsafeToRoute() {
            return findings.stream().anyMatch(finding ->
                    finding.severity() != Severity.MEDIUM || !NODE_LOCAL_CODES.contains(finding.code()));
        }
    }
}
