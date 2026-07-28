package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.chat.ChatModelRouter;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** One-call semantic interpreter constrained to the choices already persisted for one task. */
@Component
public class RouteChoiceReplyInterpreter {
    static final int MAX_OUTPUT_TOKENS = 128;
    private static final Set<String> ROOT_FIELDS = Set.of("outcome", "choiceId");

    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ObjectMapper objectMapper;
    private final String model;

    public RouteChoiceReplyInterpreter(PromptLoader promptLoader,
                                       ChatModelRouter chatModelRouter,
                                       ObjectMapper objectMapper,
                                       @Value("${chatagent.intent.classifier-model:}") String model) {
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.objectMapper = objectMapper;
        this.model = model;
    }

    public Result interpret(TurnTask task, List<ClarificationChoice> choices, String reply) {
        if (task == null || choices == null || choices.isEmpty() || !StringUtils.hasText(reply)) {
            return Result.failure(Failure.INVALID_INPUT);
        }
        try {
            List<Map<String, String>> presentation = choices.stream().map(choice -> Map.of(
                    "choiceId", choice.choiceId(),
                    "label", nullSafe(choice.label()),
                    "description", nullSafe(choice.description()),
                    "path", nullSafe(choice.path()))).toList();
            String prompt = promptLoader.render(PromptConstants.INTENT_ROUTE_CHOICE_REPLY, Map.of(
                    "originalTaskJson", objectMapper.writeValueAsString(Map.of(
                            "taskId", task.taskId(), "objective", task.objective())),
                    "choicesJson", objectMapper.writeValueAsString(presentation),
                    "replyJson", objectMapper.writeValueAsString(reply)));
            String content = chatModelRouter.route(model).prompt(prompt)
                    .options(ChatOptions.builder().temperature(0.0d).maxTokens(MAX_OUTPUT_TOKENS).build())
                    .call().content();
            return parse(content, choices);
        } catch (Exception exception) {
            return Result.failure(isTimeout(exception) ? Failure.TIMEOUT : Failure.PROVIDER_FAILURE);
        }
    }

    Result parse(String content, List<ClarificationChoice> choices) {
        if (!StringUtils.hasText(content)) {
            return Result.failure(Failure.MALFORMED);
        }
        try {
            JsonNode root = objectMapper.readTree(content.trim());
            java.util.LinkedHashSet<String> fields = new java.util.LinkedHashSet<>();
            root.fieldNames().forEachRemaining(fields::add);
            if (!root.isObject() || !fields.equals(ROOT_FIELDS) || !root.get("outcome").isTextual()) {
                return Result.failure(Failure.MALFORMED);
            }
            Outcome outcome = Outcome.valueOf(root.get("outcome").asText());
            JsonNode choiceNode = root.get("choiceId");
            String choiceId = choiceNode != null && choiceNode.isTextual() ? choiceNode.asText() : null;
            if (outcome == Outcome.MATCH) {
                boolean offered = StringUtils.hasText(choiceId)
                        && choices.stream().anyMatch(choice -> choice.choiceId().equals(choiceId));
                return offered ? new Result(outcome, choiceId, Failure.NONE)
                        : Result.failure(Failure.OUT_OF_SET);
            }
            return choiceNode == null || !choiceNode.isNull()
                    ? Result.failure(Failure.MALFORMED)
                    : new Result(outcome, null, Failure.NONE);
        } catch (Exception exception) {
            return Result.failure(Failure.MALFORMED);
        }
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

    private String nullSafe(String value) { return value == null ? "" : value; }

    public enum Outcome { MATCH, STILL_AMBIGUOUS, NONE_OF_THESE }
    public enum Failure { NONE, INVALID_INPUT, MALFORMED, OUT_OF_SET, TIMEOUT, PROVIDER_FAILURE }
    public record Result(Outcome outcome, String choiceId, Failure failure) {
        public boolean successful() { return outcome != null && failure == Failure.NONE; }
        static Result failure(Failure failure) { return new Result(null, null, failure); }
    }
}
