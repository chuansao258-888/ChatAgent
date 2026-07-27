package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.support.dto.IntentNodeDTO;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The single current intent tree for one assistant.
 *
 * <p>This is an ordinary in-memory value assembled per read. It has no version,
 * activation lifecycle or persisted snapshot identity: the database rows are the
 * only current state. Traversal lives here so that the route binder, candidate
 * matching and quality validation never re-derive parent/child or knowledge-base
 * relations on their own.</p>
 */
public final class CurrentIntentTree {

    private final String agentId;
    private final List<IntentNodeDTO> nodes;
    private final Map<String, List<String>> knowledgeBaseIdsByNodeId;
    private final Map<String, IntentNodeDTO> nodeById;
    private final Map<String, List<IntentNodeDTO>> childrenByParentId;

    public CurrentIntentTree(String agentId,
                             List<IntentNodeDTO> nodes,
                             Map<String, List<String>> knowledgeBaseIdsByNodeId) {
        this.agentId = agentId;
        this.nodes = nodes == null ? List.of() : List.copyOf(nodes);
        this.knowledgeBaseIdsByNodeId = knowledgeBaseIdsByNodeId == null
                ? Map.of() : Map.copyOf(knowledgeBaseIdsByNodeId);
        // Indexes are built once here because the tree is no longer deserialized
        // from a cache payload; there is no construction path that could bypass them.
        Map<String, IntentNodeDTO> byId = new LinkedHashMap<>();
        Map<String, List<IntentNodeDTO>> children = new LinkedHashMap<>();
        for (IntentNodeDTO node : this.nodes) {
            if (node == null) {
                continue;
            }
            if (node.getId() != null) {
                byId.put(node.getId(), node);
            }
            children.computeIfAbsent(emptyToNull(node.getParentId()), ignored -> new ArrayList<>())
                    .add(node);
        }
        children.replaceAll((ignored, childNodes) -> childNodes.stream()
                .sorted(Comparator
                        .comparing((IntentNodeDTO node) -> node.getSortOrder() == null ? 0 : node.getSortOrder())
                        .thenComparing(IntentNodeDTO::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList());
        this.nodeById = Collections.unmodifiableMap(byId);
        // Root nodes are grouped under a null parent key, which Map.copyOf would reject.
        this.childrenByParentId = Collections.unmodifiableMap(children);
    }

    public static CurrentIntentTree empty(String agentId) {
        return new CurrentIntentTree(agentId, List.of(), Map.of());
    }

    public String getAgentId() {
        return agentId;
    }

    public List<IntentNodeDTO> getNodes() {
        return nodes;
    }

    public boolean isEmpty() {
        return nodes.isEmpty();
    }

    public List<IntentNodeDTO> rootNodes() {
        return childrenOf(null);
    }

    public List<IntentNodeDTO> childrenOf(String parentId) {
        return childrenByParentId.getOrDefault(emptyToNull(parentId), List.of());
    }

    public IntentNodeDTO findNode(String nodeId) {
        return nodeId == null ? null : nodeById.get(nodeId);
    }

    /**
     * Root-to-leaf path for one node, or an empty list when the node is unknown or its parent
     * chain contains a cycle.
     *
     * <p>Rows written around the admin API can contain a parent cycle, so traversal is bounded by
     * the set of already-visited IDs. A cyclic node has no meaningful path; the quality validator
     * reports the cycle as HIGH and the whole tree fails closed for that turn.</p>
     */
    public List<IntentNodeDTO> pathTo(String nodeId) {
        IntentNodeDTO target = findNode(nodeId);
        if (target == null) {
            return List.of();
        }
        List<IntentNodeDTO> path = new ArrayList<>();
        LinkedHashSet<String> visited = new LinkedHashSet<>();
        for (IntentNodeDTO cursor = target; cursor != null; cursor = nodeById.get(cursor.getParentId())) {
            if (!visited.add(cursor.getId())) {
                return List.of();
            }
            path.add(0, cursor);
        }
        return List.copyOf(path);
    }

    /** Every knowledge-base ID bound anywhere in this tree, deduplicated. */
    public List<String> allKnowledgeBaseIds() {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        knowledgeBaseIdsByNodeId.values().forEach(ids::addAll);
        return List.copyOf(ids);
    }

    public List<String> knowledgeBaseIdsForNode(String nodeId) {
        if (nodeId == null) {
            return List.of();
        }
        List<String> ids = knowledgeBaseIdsByNodeId.get(nodeId);
        return ids == null ? List.of() : List.copyOf(ids);
    }

    /**
     * Collects knowledge-base IDs along the root-to-leaf path. When
     * {@code inheritanceEnabled=true}, non-empty ancestor bindings are inherited by
     * descendant leaves, root-first and deduplicated. The data model cannot
     * distinguish "unset" from "explicit empty", so an explicit-empty override is
     * not supported (documented limitation).
     */
    public List<String> knowledgeBaseIdsForPath(List<IntentNodeDTO> path, boolean inheritanceEnabled) {
        if (path == null || path.isEmpty()) {
            return List.of();
        }
        if (!inheritanceEnabled) {
            return knowledgeBaseIdsForNode(path.get(path.size() - 1).getId());
        }
        LinkedHashSet<String> collected = new LinkedHashSet<>();
        for (IntentNodeDTO node : path) {
            collected.addAll(knowledgeBaseIdsForNode(node.getId()));
        }
        return List.copyOf(collected);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
