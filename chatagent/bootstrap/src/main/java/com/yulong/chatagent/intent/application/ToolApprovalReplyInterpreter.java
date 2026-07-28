package com.yulong.chatagent.intent.application;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Locale;
import java.util.Set;

/** Strict deterministic parser owned only by Tool Approval; it never interprets task choices. */
@Component
public class ToolApprovalReplyInterpreter {
    private static final Set<String> CONFIRM = Set.of(
            "confirm", "confirmed", "proceed", "continue", "do it", "yes",
            "确认", "继续", "执行", "同意", "是");
    private static final Set<String> CANCEL = Set.of(
            "cancel", "stop", "abort", "no", "取消", "停止", "不用了");
    private final IntentSignalAnalyzer signalAnalyzer;

    public ToolApprovalReplyInterpreter(IntentSignalAnalyzer signalAnalyzer) {
        this.signalAnalyzer = signalAnalyzer;
    }

    public Result interpret(String reply) {
        if (!StringUtils.hasText(reply)) return new Result(Outcome.UNRESOLVED, null);
        String normalized = normalize(reply);
        if (CANCEL.contains(normalized)) return new Result(Outcome.CANCEL, null);
        if (signalAnalyzer.isExplicitTopicSwitch(reply)) {
            return new Result(Outcome.NEW_TOPIC, signalAnalyzer.stripTopicSwitchPrefix(reply));
        }
        return CONFIRM.contains(normalized)
                ? new Result(Outcome.CONFIRM, null) : new Result(Outcome.UNRESOLVED, null);
    }

    private String normalize(String value) {
        return value.trim().toLowerCase(Locale.ROOT).replaceAll("[。.!！?？,，;；]+$", "").trim();
    }

    public enum Outcome { CONFIRM, CANCEL, NEW_TOPIC, UNRESOLVED }
    public record Result(Outcome outcome, String newTopicText) {}
}
