package com.yulong.chatagent.support.text;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextBudgetEstimatorTest {

    @Test
    void shouldEstimateAsciiAsOneUnitPerChar() {
        assertThat(TextBudgetEstimator.estimateUnits("hello")).isEqualTo(5);
    }

    @Test
    void shouldEstimateCjkAsTwoUnitsPerChar() {
        assertThat(TextBudgetEstimator.estimateUnits("你好")).isEqualTo(4);
    }

    @Test
    void shouldEstimateMixedContent() {
        // "hi" = 2, "你好" = 4, total = 6
        assertThat(TextBudgetEstimator.estimateUnits("hi你好")).isEqualTo(6);
    }

    @Test
    void shouldReturnZeroForNull() {
        assertThat(TextBudgetEstimator.estimateUnits(null)).isZero();
    }

    @Test
    void shouldReturnZeroForEmpty() {
        assertThat(TextBudgetEstimator.estimateUnits("")).isZero();
    }

    @Test
    void shouldReturnZeroForBlank() {
        assertThat(TextBudgetEstimator.estimateUnits("   ")).isZero();
    }
}
