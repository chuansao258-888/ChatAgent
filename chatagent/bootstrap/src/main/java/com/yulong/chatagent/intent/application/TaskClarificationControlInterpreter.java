package com.yulong.chatagent.intent.application;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Locale;
import java.util.Set;

/** Interprets only protocol control commands; semantic route selection is deliberately elsewhere. */
@Component
public class TaskClarificationControlInterpreter {
    private static final Set<String> CANCEL = Set.of("cancel", "stop", "取消", "停止", "算了");
    private static final Set<String> NONE = Set.of(
            "none", "neither", "none of these", "都不是", "都不对", "没有一个");
    private final IntentSignalAnalyzer signalAnalyzer;

    public TaskClarificationControlInterpreter(IntentSignalAnalyzer signalAnalyzer) {
        this.signalAnalyzer = signalAnalyzer;
    }

    public Result interpret(String reply) {
        if (!StringUtils.hasText(reply)) return new Result(Outcome.CONTINUE, null);
        String normalized = reply.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[。.!！?？,，;；]+$", "").trim();
        if (CANCEL.contains(normalized)) return new Result(Outcome.CANCEL, null);
        if (NONE.contains(normalized)) return new Result(Outcome.NONE_OF_THESE, null);
        if (signalAnalyzer.isExplicitTopicSwitch(reply)) {
            return new Result(Outcome.NEW_TOPIC, signalAnalyzer.stripTopicSwitchPrefix(reply));
        }
        return new Result(Outcome.CONTINUE, null);
    }

    public enum Outcome { CONTINUE, CANCEL, NONE_OF_THESE, NEW_TOPIC }
    public record Result(Outcome outcome, String newTopicText) {}
}
