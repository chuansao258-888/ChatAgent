package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Owns the privacy-safe planner/current-tree structural diagnostic shared by turn and preview paths. */
@Component
final class IntentStructuralDiagnostics {

    private static final Logger log = LoggerFactory.getLogger(IntentStructuralDiagnostics.class);

    void logStructuralShape(TurnTaskPlan planned, CurrentIntentTree currentTree) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug(
                "Turn route structural shape: taskCount={}, operationCounts={}, evidenceSourceCounts={}, "
                        + "evidenceRequestCount={}, missingDimensionCount={}, nodeCount={}, enabledNodeCount={}, "
                        + "rootCount={}, leafCount={}, leafKindCounts={}, kbBoundLeafCount={}, toolConfiguredLeafCount={}",
                countTasks(planned), operationCounts(planned), evidenceSourceCounts(planned),
                evidenceRequestCount(planned), missingDimensionCount(planned), countNodes(currentTree),
                enabledNodeCount(currentTree), rootCount(currentTree), leafCount(currentTree),
                leafKindCounts(currentTree), kbBoundLeafCount(currentTree), toolConfiguredLeafCount(currentTree));
    }

    private int countTasks(TurnTaskPlan plan) {
        return plan == null || plan.tasks() == null ? 0 : Math.max(0, plan.tasks().size());
    }

    private Map<String, Integer> operationCounts(TurnTaskPlan plan) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (TaskOperation operation : TaskOperation.values()) {
            counts.put(operation.name(), 0);
        }
        counts.put("UNKNOWN", 0);
        if (plan != null && plan.tasks() != null) {
            for (TurnTask task : plan.tasks()) {
                counts.merge(task.operation() == null ? "UNKNOWN" : task.operation().name(), 1, Integer::sum);
            }
        }
        return counts;
    }

    private Map<String, Integer> evidenceSourceCounts(TurnTaskPlan plan) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (EvidenceSource source : EvidenceSource.values()) {
            counts.put(source.name(), 0);
        }
        counts.put("UNKNOWN", 0);
        if (plan != null && plan.tasks() != null) {
            for (TurnTask task : plan.tasks()) {
                if (task.evidenceRequests() == null) {
                    continue;
                }
                for (EvidenceRequest request : task.evidenceRequests()) {
                    counts.merge(request.source() == null ? "UNKNOWN" : request.source().name(), 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private int evidenceRequestCount(TurnTaskPlan plan) {
        if (plan == null || plan.tasks() == null) {
            return 0;
        }
        int total = 0;
        for (TurnTask task : plan.tasks()) {
            total += task.evidenceRequests() == null ? 0 : task.evidenceRequests().size();
        }
        return Math.max(0, total);
    }

    private int missingDimensionCount(TurnTaskPlan plan) {
        if (plan == null || plan.tasks() == null) {
            return 0;
        }
        int total = 0;
        for (TurnTask task : plan.tasks()) {
            total += task.missingDimensions() == null ? 0 : task.missingDimensions().size();
        }
        return Math.max(0, total);
    }

    private int countNodes(CurrentIntentTree tree) {
        return tree == null || tree.getNodes() == null ? 0 : Math.max(0, tree.getNodes().size());
    }

    private int enabledNodeCount(CurrentIntentTree tree) {
        if (tree == null || tree.getNodes() == null) {
            return 0;
        }
        return (int) tree.getNodes().stream()
                .filter(node -> node != null && !Boolean.FALSE.equals(node.getEnabled()))
                .count();
    }

    private int rootCount(CurrentIntentTree tree) {
        return tree == null ? 0 : Math.max(0, tree.rootNodes().size());
    }

    private int leafCount(CurrentIntentTree tree) {
        if (tree == null) {
            return 0;
        }
        return (int) tree.getNodes().stream()
                .filter(node -> node != null && tree.childrenOf(node.getId()).isEmpty())
                .count();
    }

    private Map<String, Integer> leafKindCounts(CurrentIntentTree tree) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (IntentKind kind : IntentKind.values()) {
            counts.put(kind.name(), 0);
        }
        if (tree == null) {
            return counts;
        }
        for (IntentNodeDTO node : tree.getNodes()) {
            if (node == null || !tree.childrenOf(node.getId()).isEmpty()) {
                continue;
            }
            IntentKind kind = node.getIntentKind() == null ? IntentKind.KB : node.getIntentKind();
            counts.merge(kind.name(), 1, Integer::sum);
        }
        return counts;
    }

    private int kbBoundLeafCount(CurrentIntentTree tree) {
        if (tree == null) {
            return 0;
        }
        return (int) tree.getNodes().stream()
                .filter(node -> node != null && tree.childrenOf(node.getId()).isEmpty())
                .filter(node -> !tree.knowledgeBaseIdsForNode(node.getId()).isEmpty())
                .count();
    }

    private int toolConfiguredLeafCount(CurrentIntentTree tree) {
        if (tree == null) {
            return 0;
        }
        return (int) tree.getNodes().stream()
                .filter(node -> node != null && tree.childrenOf(node.getId()).isEmpty())
                .filter(node -> node.getAllowedTools() != null && !node.getAllowedTools().isEmpty())
                .count();
    }
}
