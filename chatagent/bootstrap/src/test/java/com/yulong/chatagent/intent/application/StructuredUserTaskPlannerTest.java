package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StructuredUserTaskPlannerTest {

    private final StructuredUserTaskPlanner planner =
            new StructuredUserTaskPlanner(null, null, new ObjectMapper(), "model");

    @Test
    void shouldParseOrderedMultiTaskPlanWithStrictIds() {
        String json = """
                {"tasks":[
                  {"taskId":"T1","objective":"summarize the upload","operation":"SUMMARIZE",
                   "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"SESSION_FILE","query":"uploaded report"}],
                   "missingDimensions":[]},
                  {"taskId":"T2","objective":"compare policy","operation":"COMPARE",
                   "evidenceRequests":[{"evidenceRequestId":"T2:E1","source":"KNOWLEDGE_BASE","query":"travel policy"}],
                   "missingDimensions":[]}
                ]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(json);

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks()).extracting(task -> task.taskId())
                .containsExactly("T1", "T2");
        assertThat(result.plan().tasks().get(0).operation()).isEqualTo(TaskOperation.SUMMARIZE);
        assertThat(result.plan().tasks().get(1).evidenceRequests().get(0).source())
                .isEqualTo(EvidenceSource.KNOWLEDGE_BASE);
    }

    @Test
    void shouldRejectUnknownFieldsDuplicateIdsAndMalformedJson() {
        String unknown = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[],"extra":true}]}
                """;
        String duplicate = """
                {"tasks":[
                  {"taskId":"T1","objective":"x","operation":"QA","evidenceRequests":[],"missingDimensions":[]},
                  {"taskId":"T1","objective":"y","operation":"QA","evidenceRequests":[],"missingDimensions":[]}
                ]}
                """;

        assertThat(planner.parseResponse(unknown).failure())
                .isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(planner.parseResponse(duplicate).failure())
                .isEqualTo(TaskPlanningFailure.DUPLICATE_ID);
        assertThat(planner.parseResponse("{").failure())
                .isEqualTo(TaskPlanningFailure.MALFORMED_RESPONSE);
    }
}
