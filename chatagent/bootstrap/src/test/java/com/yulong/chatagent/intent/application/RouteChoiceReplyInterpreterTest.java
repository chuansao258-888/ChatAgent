package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RouteChoiceReplyInterpreterTest {
    private final RouteChoiceReplyInterpreter interpreter =
            new RouteChoiceReplyInterpreter(null, null, new ObjectMapper(), "model");
    private final List<ClarificationChoice> choices = List.of(
            new ClarificationChoice("c1", "Orders", "Order questions", "Business / Orders", "node-a"),
            new ClarificationChoice("c2", "Inventory", "Stock questions", "Business / Inventory", "node-b"));

    @Test
    void shouldAcceptOnlyAnOpaqueChoiceIdFromTheCurrentSet() {
        assertThat(interpreter.parse("{\"outcome\":\"MATCH\",\"choiceId\":\"c2\"}", choices))
                .satisfies(result -> {
                    assertThat(result.successful()).isTrue();
                    assertThat(result.choiceId()).isEqualTo("c2");
                });
        assertThat(interpreter.parse("{\"outcome\":\"MATCH\",\"choiceId\":\"node-b\"}", choices).failure())
                .isEqualTo(RouteChoiceReplyInterpreter.Failure.OUT_OF_SET);
    }

    @Test
    void shouldKeepAmbiguousAndNoneOutcomesTypedAndRejectExtraFields() {
        assertThat(interpreter.parse(
                "{\"outcome\":\"STILL_AMBIGUOUS\",\"choiceId\":null}", choices).outcome())
                .isEqualTo(RouteChoiceReplyInterpreter.Outcome.STILL_AMBIGUOUS);
        assertThat(interpreter.parse(
                "{\"outcome\":\"NONE_OF_THESE\",\"choiceId\":null}", choices).outcome())
                .isEqualTo(RouteChoiceReplyInterpreter.Outcome.NONE_OF_THESE);
        assertThat(interpreter.parse(
                "{\"outcome\":\"MATCH\",\"choiceId\":\"c1\",\"nodeId\":\"node-a\"}", choices).successful())
                .isFalse();
    }
}
