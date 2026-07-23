package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Owns the single structured model call that identifies ordered User Tasks. */
@Component
public class StructuredUserTaskPlanner {

    static final int MAX_TOKENS = 1536;
    private static final Logger log = LoggerFactory.getLogger(StructuredUserTaskPlanner.class);
    private static final Set<String> ROOT_FIELDS = Set.of("tasks");
    private static final Set<String> TASK_FIELDS = Set.of(
            "taskId", "objective", "operation", "evidenceRequests", "missingDimensions");
    private static final Set<String> REQUEST_FIELDS = Set.of(
            "evidenceRequestId", "source", "query");

    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ObjectMapper objectMapper;
    private final String plannerModel;

    public StructuredUserTaskPlanner(PromptLoader promptLoader,
                                     ChatModelRouter chatModelRouter,
                                     ObjectMapper objectMapper,
                                     @Value("${chatagent.intent.planner-model:${chatagent.intent.classifier-model:}}")
                                     String plannerModel) {
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.objectMapper = objectMapper;
        this.plannerModel = plannerModel;
    }

    public Result plan(TurnPreparationContext context) {
        if (context == null || !StringUtils.hasText(context.userInput())) {
            return Result.failure(TaskPlanningFailure.INVALID_SCHEMA);
        }
        try {
            String prompt = promptLoader.render(PromptConstants.INTENT_TASK_PLANNER, Map.of(
                    "userInputJson", objectMapper.writeValueAsString(context.userInput()),
                    "recentContextJson", objectMapper.writeValueAsString(context.recentVisibleTurns()),
                    "sessionAssetsJson", objectMapper.writeValueAsString(
                            context.sessionAssetSummary() == null ? "" : context.sessionAssetSummary())
            ));
            ChatOptions options = ChatOptions.builder().temperature(0.0d).maxTokens(MAX_TOKENS).build();
            ChatClient client = chatModelRouter.route(plannerModel);
            return parseResponse(client.prompt(prompt).options(options).call().content());
        } catch (Exception exception) {
            TaskPlanningFailure failure = isTimeout(exception)
                    ? TaskPlanningFailure.TIMEOUT : TaskPlanningFailure.PROVIDER_FAILURE;
            log.warn("Structured User Task planning failed: failure={}", failure);
            return Result.failure(failure);
        }
    }

    Result parseResponse(String content) {
        if (!StringUtils.hasText(content)) {
            return Result.failure(TaskPlanningFailure.BLANK_RESPONSE);
        }
        try {
            JsonNode root = objectMapper.readTree(content.trim());
            if (!exactFields(root, ROOT_FIELDS) || !root.get("tasks").isArray()
                    || root.get("tasks").isEmpty()) {
                return Result.failure(TaskPlanningFailure.INVALID_SCHEMA);
            }
            List<TurnTask> tasks = new ArrayList<>();
            Set<String> ids = new LinkedHashSet<>();
            int taskIndex = 1;
            for (JsonNode taskNode : root.get("tasks")) {
                if (!exactFields(taskNode, TASK_FIELDS)
                        || !taskNode.get("evidenceRequests").isArray()
                        || !taskNode.get("missingDimensions").isArray()) {
                    return Result.failure(TaskPlanningFailure.INVALID_SCHEMA);
                }
                String taskId = requiredText(taskNode, "taskId");
                if (!taskId.equals("T" + taskIndex) || !ids.add(taskId)) {
                    return Result.failure(TaskPlanningFailure.DUPLICATE_ID);
                }
                String objective = requiredText(taskNode, "objective");
                TaskOperation operation = TaskOperation.valueOf(requiredText(taskNode, "operation"));
                List<EvidenceRequest> requests = parseRequests(taskNode.get("evidenceRequests"), taskId, ids);
                if (requests == null) {
                    return Result.failure(TaskPlanningFailure.DUPLICATE_ID);
                }
                List<MissingDimension> missing = parseEnumArray(
                        taskNode.get("missingDimensions"), MissingDimension.class);
                tasks.add(new TurnTask(
                        taskId, objective, operation, null, null, requests, null, missing));
                taskIndex++;
            }
            return new Result(new TurnTaskPlan(TurnTaskPlan.VERSION, tasks), TaskPlanningFailure.NONE);
        } catch (Exception exception) {
            return Result.failure(TaskPlanningFailure.MALFORMED_RESPONSE);
        }
    }

    private List<EvidenceRequest> parseRequests(JsonNode array, String taskId, Set<String> ids) {
        List<EvidenceRequest> requests = new ArrayList<>();
        int index = 1;
        for (JsonNode node : array) {
            if (!exactFields(node, REQUEST_FIELDS)) {
                throw new IllegalArgumentException("Invalid evidence request schema");
            }
            String requestId = requiredText(node, "evidenceRequestId");
            if (!requestId.equals(taskId + ":E" + index) || !ids.add(requestId)) {
                return null;
            }
            requests.add(new EvidenceRequest(
                    requestId,
                    EvidenceSource.valueOf(requiredText(node, "source")),
                    requiredText(node, "query"),
                    null,
                    EvidenceRequestStatus.PENDING,
                    null));
            index++;
        }
        return List.copyOf(requests);
    }

    private <E extends Enum<E>> List<E> parseEnumArray(JsonNode array, Class<E> type) {
        List<E> result = new ArrayList<>();
        for (JsonNode node : array) {
            if (!node.isTextual()) {
                throw new IllegalArgumentException("Enum array contains non-text value");
            }
            result.add(Enum.valueOf(type, node.asText()));
        }
        return List.copyOf(result);
    }

    private boolean exactFields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject()) {
            return false;
        }
        Set<String> actual = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        return actual.equals(fields);
    }

    private String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || !StringUtils.hasText(value.asText())) {
            throw new IllegalArgumentException("Missing field: " + field);
        }
        return value.asText().trim();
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

    public record Result(TurnTaskPlan plan, TaskPlanningFailure failure) {
        public boolean successful() {
            return plan != null && failure == TaskPlanningFailure.NONE;
        }

        static Result failure(TaskPlanningFailure failure) {
            return new Result(null, failure);
        }
    }
}
