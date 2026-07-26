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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Owns the single structured model call that identifies ordered User Tasks. */
@Component
public class StructuredUserTaskPlanner {

    static final int MAX_TOKENS = 1536;
    private static final Set<String> ROOT_FIELDS = Set.of("tasks");
    private static final Set<String> TASK_FIELDS = Set.of(
            "taskId", "objective", "operation", "evidenceRequests", "missingDimensions");
    private static final Set<String> REQUEST_FIELDS = Set.of(
            "evidenceRequestId", "source", "query");
    private static final Pattern NUMBERED_TASK =
            Pattern.compile("(?m)^\\s*\\d+[.)、]\\s*(.+)$");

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
            ChatOptions options = plannerOptions();
            ChatClient client = chatModelRouter.route(plannerModel);
            return parseResponse(
                    client.prompt(prompt).options(options).call().content(),
                    context.userInput());
        } catch (Exception exception) {
            TaskPlanningFailure failure = isTimeout(exception)
                    ? TaskPlanningFailure.TIMEOUT : TaskPlanningFailure.PROVIDER_FAILURE;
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

    Result parseResponse(String content, String userInput) {
        return alignExplicitSources(parseResponse(content), userInput);
    }

    ChatOptions plannerOptions() {
        ChatOptions neutral = ChatOptions.builder()
                .temperature(0.0d)
                .maxTokens(MAX_TOKENS)
                .build();
        return chatModelRouter.adaptOptions(
                plannerModel, neutral, ChatModelRouter.OutputIntent.JSON_OBJECT);
    }

    private Result alignExplicitSources(Result parsed, String userInput) {
        if (!parsed.successful() || !StringUtils.hasText(userInput)) {
            return parsed;
        }
        List<String> numberedTasks = new ArrayList<>();
        Matcher matcher = NUMBERED_TASK.matcher(userInput);
        while (matcher.find()) {
            numberedTasks.add(matcher.group(1));
        }
        if (numberedTasks.size() != parsed.plan().tasks().size()) {
            return parsed;
        }

        boolean changed = false;
        List<TurnTask> alignedTasks = new ArrayList<>();
        for (int index = 0; index < parsed.plan().tasks().size(); index++) {
            TurnTask task = parsed.plan().tasks().get(index);
            EvidenceSource explicitSource = explicitSource(numberedTasks.get(index));
            if (explicitSource == null || task.evidenceRequests().isEmpty()
                    || task.evidenceRequests().stream()
                    .allMatch(request -> request.source() == explicitSource)) {
                alignedTasks.add(task);
                continue;
            }
            List<EvidenceRequest> requests = task.evidenceRequests().stream()
                    .map(request -> new EvidenceRequest(
                            request.evidenceRequestId(),
                            explicitSource,
                            request.query(),
                            request.intentNodeBinding(),
                            request.initialStatus(),
                            request.safeReasonCode()))
                    .toList();
            alignedTasks.add(new TurnTask(
                    task.taskId(),
                    task.objective(),
                    task.operation(),
                    task.executionKind(),
                    task.governanceBinding(),
                    requests,
                    task.toolPolicy(),
                    task.missingDimensions()));
            changed = true;
        }
        return changed
                ? new Result(
                new TurnTaskPlan(parsed.plan().version(), alignedTasks),
                TaskPlanningFailure.NONE)
                : parsed;
    }

    private EvidenceSource explicitSource(String taskText) {
        String normalized = taskText.toLowerCase(java.util.Locale.ROOT);
        Set<EvidenceSource> sources = new LinkedHashSet<>();
        if (normalized.contains("knowledge base")
                || normalized.contains("知识库")) {
            sources.add(EvidenceSource.KNOWLEDGE_BASE);
        }
        if (normalized.contains("uploaded")
                || normalized.contains("attachment")
                || normalized.contains("attached file")
                || normalized.contains("session file")
                || normalized.contains("session note")
                || normalized.contains("上传")
                || normalized.contains("附件")
                || normalized.contains("会话文件")) {
            sources.add(EvidenceSource.SESSION_FILE);
        }
        if (normalized.contains("public web")
                || normalized.contains("search the web")
                || normalized.contains("internet")
                || normalized.contains("online source")
                || normalized.contains("公网")
                || normalized.contains("互联网")
                || normalized.contains("网页搜索")) {
            sources.add(EvidenceSource.WEB);
        }
        return sources.size() == 1 ? sources.iterator().next() : null;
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
