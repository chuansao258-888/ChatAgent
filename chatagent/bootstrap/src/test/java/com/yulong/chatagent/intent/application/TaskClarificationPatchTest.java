package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TaskClarificationPatchTest {
    private final StructuredUserTaskPlanner planner =
            new StructuredUserTaskPlanner(null, null, new ObjectMapper(), "model");

    @Test
    void shouldPatchSemanticsWhileKeepingTaskAndEvidenceIdentity() {
        TurnTask original = task();
        StructuredUserTaskPlanner.PatchResult result = planner.parsePatch("""
                {"objective":"compare the Q2 orders","operation":"COMPARE","evidenceRequests":[
                  {"evidenceRequestId":"T7:E1","source":"KNOWLEDGE_BASE","query":"Q2 orders"}
                ],"missingDimensions":[]}
                """, original);

        assertThat(result.successful()).isTrue();
        assertThat(result.task().taskId()).isEqualTo("T7");
        assertThat(result.task().evidenceRequests()).extracting(EvidenceRequest::evidenceRequestId)
                .containsExactly("T7:E1");
        assertThat(result.task().objective()).isEqualTo("compare the Q2 orders");
    }

    @Test
    void shouldRejectChangedRemovedOrInventedEvidenceIds() {
        assertThat(planner.parsePatch("""
                {"objective":"orders","operation":"QA","evidenceRequests":[
                  {"evidenceRequestId":"T7:E2","source":"KNOWLEDGE_BASE","query":"orders"}
                ],"missingDimensions":[]}
                """, task()).stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_ID);
        assertThat(planner.parsePatch("""
                {"objective":"orders","operation":"QA","evidenceRequests":[],"missingDimensions":[]}
                """, task()).stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_ID);
    }

    private TurnTask task() {
        return new TurnTask("T7", "compare orders", TaskOperation.COMPARE, null, null,
                List.of(new EvidenceRequest("T7:E1", EvidenceSource.KNOWLEDGE_BASE, "orders",
                        null, EvidenceRequestStatus.PENDING, null)), null,
                List.of(MissingDimension.TIME_OR_VERSION));
    }
}
