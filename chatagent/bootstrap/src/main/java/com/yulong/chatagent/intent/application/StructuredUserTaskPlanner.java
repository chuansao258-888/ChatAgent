package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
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
    private static final Set<String> PATCH_FIELDS = Set.of(
            "objective", "operation", "evidenceRequests", "missingDimensions");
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
            return Result.failure(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.INPUT_INVALID);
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
            TaskPlanningStage stage = failure == TaskPlanningFailure.TIMEOUT
                    ? TaskPlanningStage.PROVIDER_TIMEOUT : TaskPlanningStage.PROVIDER_FAILURE;
            return Result.failure(failure, stage);
        }
    }

    /**
     * One-call patch for one already-identified task. This entry cannot add/remove tasks or IDs and
     * never falls back to {@link #plan(TurnPreparationContext)}.
     */
    public PatchResult patchTask(TurnTask task, String reply) {
        if (task == null || !StringUtils.hasText(reply)) {
            return PatchResult.failure(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.INPUT_INVALID);
        }
        try {
            String prompt = promptLoader.render(PromptConstants.INTENT_TASK_CLARIFICATION_PATCH, Map.of(
                    "taskJson", objectMapper.writeValueAsString(task),
                    "replyJson", objectMapper.writeValueAsString(reply)));
            String content = chatModelRouter.route(plannerModel).prompt(prompt)
                    .options(plannerOptions()).call().content();
            return parsePatch(content, task);
        } catch (Exception exception) {
            TaskPlanningFailure failure = isTimeout(exception)
                    ? TaskPlanningFailure.TIMEOUT : TaskPlanningFailure.PROVIDER_FAILURE;
            TaskPlanningStage stage = failure == TaskPlanningFailure.TIMEOUT
                    ? TaskPlanningStage.PROVIDER_TIMEOUT : TaskPlanningStage.PROVIDER_FAILURE;
            return PatchResult.failure(failure, stage);
        }
    }

    PatchResult parsePatch(String content, TurnTask original) {
        if (!StringUtils.hasText(content)) {
            return PatchResult.failure(TaskPlanningFailure.BLANK_RESPONSE, TaskPlanningStage.BLANK_CONTENT);
        }
        try {
            JsonNode root = objectMapper.readTree(content.trim());
            if (!exactFields(root, PATCH_FIELDS) || !root.get("evidenceRequests").isArray()
                    || !root.get("missingDimensions").isArray()) {
                throw new SchemaException(TaskPlanningStage.TASK_SCHEMA);
            }
            String objective = requiredText(root, "objective", TaskPlanningStage.TASK_SCHEMA);
            TaskOperation operation = parseEnum(
                    requiredText(root, "operation", TaskPlanningStage.TASK_SCHEMA),
                    TaskOperation.class, TaskPlanningStage.TASK_ENUM);
            JsonNode requestsNode = root.get("evidenceRequests");
            if (requestsNode.size() != original.evidenceRequests().size()) {
                throw new IdFormatException(TaskPlanningStage.EVIDENCE_ID);
            }
            List<EvidenceRequest> requests = new ArrayList<>();
            for (int index = 0; index < requestsNode.size(); index++) {
                JsonNode requestNode = requestsNode.get(index);
                if (!exactFields(requestNode, REQUEST_FIELDS)) {
                    throw new SchemaException(TaskPlanningStage.EVIDENCE_SCHEMA);
                }
                EvidenceRequest existing = original.evidenceRequests().get(index);
                String id = requiredText(requestNode, "evidenceRequestId", TaskPlanningStage.EVIDENCE_SCHEMA);
                if (!id.equals(existing.evidenceRequestId())) {
                    throw new IdFormatException(TaskPlanningStage.EVIDENCE_ID);
                }
                EvidenceSource source = parseEnum(
                        requiredText(requestNode, "source", TaskPlanningStage.EVIDENCE_SCHEMA),
                        EvidenceSource.class, TaskPlanningStage.EVIDENCE_ENUM);
                String query = requiredText(requestNode, "query", TaskPlanningStage.EVIDENCE_SCHEMA);
                requests.add(new EvidenceRequest(id, source, query, null,
                        EvidenceRequestStatus.PENDING, null));
            }
            List<MissingDimension> missing = parseEnumArray(
                    root.get("missingDimensions"), MissingDimension.class,
                    TaskPlanningStage.MISSING_DIMENSION_ENUM);
            TurnTask patched = new TurnTask(original.taskId(), objective, operation, null, null,
                    requests, null, missing);
            return PatchResult.success(patched);
        } catch (JsonProcessingException exception) {
            return PatchResult.failure(TaskPlanningFailure.MALFORMED_RESPONSE, TaskPlanningStage.JSON_SYNTAX);
        } catch (SchemaException exception) {
            return PatchResult.failure(TaskPlanningFailure.INVALID_SCHEMA, exception.stage);
        } catch (IdFormatException exception) {
            return PatchResult.failure(TaskPlanningFailure.DUPLICATE_ID, exception.stage);
        } catch (RuntimeException exception) {
            return PatchResult.failure(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.UNKNOWN_VALIDATION);
        }
    }

    Result parseResponse(String content) {
        if (!StringUtils.hasText(content)) {
            return Result.failure(TaskPlanningFailure.BLANK_RESPONSE, TaskPlanningStage.BLANK_CONTENT);
        }
        JsonNode root;
        // Only Jackson's JSON-processing failure is caught at the readTree boundary as JSON_SYNTAX. Any
        // other runtime exception there is fail-closed UNKNOWN_VALIDATION rather than mislabeled syntax.
        try {
            root = objectMapper.readTree(content.trim());
        } catch (JsonProcessingException jsonException) {
            return Result.failure(TaskPlanningFailure.MALFORMED_RESPONSE, TaskPlanningStage.JSON_SYNTAX);
        } catch (RuntimeException nonJsonFailure) {
            return Result.failure(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.UNKNOWN_VALIDATION);
        }
        try {
            if (!exactFields(root, ROOT_FIELDS) || !root.get("tasks").isArray()
                    || root.get("tasks").isEmpty()) {
                throw new SchemaException(TaskPlanningStage.ROOT_SCHEMA);
            }
            List<TurnTask> tasks = new ArrayList<>();
            Set<String> ids = new LinkedHashSet<>();
            int taskIndex = 1;
            for (JsonNode taskNode : root.get("tasks")) {
                if (!exactFields(taskNode, TASK_FIELDS)
                        || !taskNode.get("evidenceRequests").isArray()
                        || !taskNode.get("missingDimensions").isArray()) {
                    throw new SchemaException(TaskPlanningStage.TASK_SCHEMA);
                }
                String taskId = requiredText(taskNode, "taskId", TaskPlanningStage.TASK_SCHEMA);
                if (!taskId.equals("T" + taskIndex)) {
                    return Result.failure(TaskPlanningFailure.DUPLICATE_ID, TaskPlanningStage.TASK_ID);
                }
                if (!ids.add(taskId)) {
                    return Result.failure(TaskPlanningFailure.DUPLICATE_ID, TaskPlanningStage.TASK_ID);
                }
                String objective = requiredText(taskNode, "objective", TaskPlanningStage.TASK_SCHEMA);
                TaskOperation operation = parseEnum(
                        requiredText(taskNode, "operation", TaskPlanningStage.TASK_SCHEMA),
                        TaskOperation.class, TaskPlanningStage.TASK_ENUM);
                List<EvidenceRequest> requests = parseRequests(taskNode.get("evidenceRequests"), taskId, ids);
                List<MissingDimension> missing = parseEnumArray(
                        taskNode.get("missingDimensions"), MissingDimension.class,
                        TaskPlanningStage.MISSING_DIMENSION_ENUM);
                tasks.add(new TurnTask(
                        taskId, objective, operation, null, null, requests, null, missing));
                taskIndex++;
            }
            return Result.success(new TurnTaskPlan(TurnTaskPlan.VERSION, tasks));
        } catch (SchemaException schemaException) {
            // Valid JSON rejected by a field-set, type, required-text, or enum rule surfaces its owning
            // schema stage, so a real provider response can be diagnosed precisely.
            return Result.failure(TaskPlanningFailure.INVALID_SCHEMA, schemaException.stage);
        } catch (IdFormatException idException) {
            // Ordered/duplicate ID violations keep DUPLICATE_ID and the ID-owned stage, distinct from
            // schema failures so an ID-contract rejection is never misdiagnosed as a schema problem.
            return Result.failure(TaskPlanningFailure.DUPLICATE_ID, idException.stage);
        } catch (RuntimeException unclassified) {
            // Any non-schema, non-ID runtime failure during validation is fail-closed UNKNOWN_VALIDATION:
            // it is evidence of an unclassified branch, never a default task or a fallback to valid JSON.
            return Result.failure(TaskPlanningFailure.INVALID_SCHEMA, TaskPlanningStage.UNKNOWN_VALIDATION);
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
                ? Result.success(new TurnTaskPlan(parsed.plan().version(), alignedTasks))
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
                throw new SchemaException(TaskPlanningStage.EVIDENCE_SCHEMA);
            }
            String requestId = requiredText(node, "evidenceRequestId", TaskPlanningStage.EVIDENCE_SCHEMA);
            if (!requestId.equals(taskId + ":E" + index)) {
                throw new IdFormatException(TaskPlanningStage.EVIDENCE_ID);
            }
            if (!ids.add(requestId)) {
                throw new IdFormatException(TaskPlanningStage.EVIDENCE_ID);
            }
            EvidenceSource source = parseEnum(
                    requiredText(node, "source", TaskPlanningStage.EVIDENCE_SCHEMA),
                    EvidenceSource.class, TaskPlanningStage.EVIDENCE_ENUM);
            String query = requiredText(node, "query", TaskPlanningStage.EVIDENCE_SCHEMA);
            requests.add(new EvidenceRequest(
                    requestId, source, query,
                    null, EvidenceRequestStatus.PENDING, null));
            index++;
        }
        return List.copyOf(requests);
    }

    private <E extends Enum<E>> List<E> parseEnumArray(JsonNode array, Class<E> type,
                                                       TaskPlanningStage stage) {
        List<E> result = new ArrayList<>();
        for (JsonNode node : array) {
            if (!node.isTextual()) {
                throw new SchemaException(stage);
            }
            result.add(parseEnum(node.asText(), type, stage));
        }
        return List.copyOf(result);
    }

    private <E extends Enum<E>> E parseEnum(String value, Class<E> type, TaskPlanningStage stage) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException unknownEnum) {
            throw new SchemaException(stage);
        }
    }

    private boolean exactFields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject()) {
            return false;
        }
        Set<String> actual = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        return actual.equals(fields);
    }

    private String requiredText(JsonNode node, String field, TaskPlanningStage stage) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || !StringUtils.hasText(value.asText())) {
            throw new SchemaException(stage);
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

    /**
     * Carries the diagnostic stage that owns a schema rejection. It never transports user text, field
     * names, enum tokens, JSON fragments, or exception messages — only the fixed closed stage value — so
     * the consumer warning stays content-free regardless of which validation branch rejected the response.
     */
    private static final class SchemaException extends RuntimeException {
        final TaskPlanningStage stage;

        SchemaException(TaskPlanningStage stage) {
            super(stage.name());
            this.stage = stage;
        }
    }

    /**
     * Carries the diagnostic stage that owns an ordered/duplicate ID violation. Kept distinct from
     * {@link SchemaException} so an ID-contract rejection maps to {@code DUPLICATE_ID} (never
     * {@code INVALID_SCHEMA}), matching the approved failure/stage matrix. It carries only the fixed
     * closed stage value, never the offending ID, task text, or exception message.
     */
    private static final class IdFormatException extends RuntimeException {
        final TaskPlanningStage stage;

        IdFormatException(TaskPlanningStage stage) {
            super(stage.name());
            this.stage = stage;
        }
    }

    /**
     * Fixed diagnostic stage carried by every planner result. Values come from a closed vocabulary:
     * they are never derived from exception text, response content, or caller input.
     */
    public enum TaskPlanningStage {
        NONE,
        INPUT_INVALID,
        PROVIDER_TIMEOUT,
        PROVIDER_FAILURE,
        BLANK_CONTENT,
        OVER_BUDGET,
        JSON_SYNTAX,
        ROOT_SCHEMA,
        TASK_SCHEMA,
        TASK_ID,
        TASK_ENUM,
        EVIDENCE_SCHEMA,
        EVIDENCE_ID,
        EVIDENCE_ENUM,
        MISSING_DIMENSION_ENUM,
        UNKNOWN_VALIDATION
    }

    public record Result(TurnTaskPlan plan, TaskPlanningFailure failure, TaskPlanningStage stage) {
        public boolean successful() {
            return plan != null && failure == TaskPlanningFailure.NONE;
        }

        static Result success(TurnTaskPlan plan) {
            return new Result(plan, TaskPlanningFailure.NONE, TaskPlanningStage.NONE);
        }

        static Result failure(TaskPlanningFailure failure, TaskPlanningStage stage) {
            return new Result(null, failure, stage);
        }
    }

    public record PatchResult(TurnTask task, TaskPlanningFailure failure, TaskPlanningStage stage) {
        public boolean successful() {
            return task != null && failure == TaskPlanningFailure.NONE;
        }

        static PatchResult success(TurnTask task) {
            return new PatchResult(task, TaskPlanningFailure.NONE, TaskPlanningStage.NONE);
        }

        static PatchResult failure(TaskPlanningFailure failure, TaskPlanningStage stage) {
            return new PatchResult(null, failure, stage);
        }
    }
}
