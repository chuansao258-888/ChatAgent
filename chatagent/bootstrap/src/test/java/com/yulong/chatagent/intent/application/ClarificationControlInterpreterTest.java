package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.SourceReferenceClassifier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClarificationControlInterpreterTest {
    private final IntentSignalAnalyzer signals = new IntentSignalAnalyzer(new SourceReferenceClassifier());

    @Test
    void taskControlShouldRecognizeOnlyProtocolCommandsAndTopicSwitches() {
        TaskClarificationControlInterpreter interpreter =
                new TaskClarificationControlInterpreter(signals);

        assertThat(interpreter.interpret("2").outcome())
                .isEqualTo(TaskClarificationControlInterpreter.Outcome.CONTINUE);
        assertThat(interpreter.interpret("Inventory").outcome())
                .isEqualTo(TaskClarificationControlInterpreter.Outcome.CONTINUE);
        assertThat(interpreter.interpret("都不是").outcome())
                .isEqualTo(TaskClarificationControlInterpreter.Outcome.NONE_OF_THESE);
        assertThat(interpreter.interpret("改问：订单状态").newTopicText()).isEqualTo("订单状态");
    }

    @Test
    void toolApprovalShouldNotTreatTaskChoiceSyntaxAsApproval() {
        ToolApprovalReplyInterpreter interpreter = new ToolApprovalReplyInterpreter(signals);

        assertThat(interpreter.interpret("2").outcome())
                .isEqualTo(ToolApprovalReplyInterpreter.Outcome.UNRESOLVED);
        assertThat(interpreter.interpret("Inventory").outcome())
                .isEqualTo(ToolApprovalReplyInterpreter.Outcome.UNRESOLVED);
        assertThat(interpreter.interpret("确认").outcome())
                .isEqualTo(ToolApprovalReplyInterpreter.Outcome.CONFIRM);
        assertThat(interpreter.interpret("instead: show inventory").newTopicText())
                .isEqualTo("show inventory");
    }
}
