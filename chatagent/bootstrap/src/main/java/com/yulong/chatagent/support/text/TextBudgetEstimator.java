package com.yulong.chatagent.support.text;

import org.springframework.util.StringUtils;

/**
 * The single character-based text size estimate shared across capabilities.
 *
 * <p>CJK characters count as 2 units, everything else as 1. This is deliberately
 * imprecise: it exists so that summary compaction and intent route budgeting bound
 * text the same conservative way without a tokenizer dependency, and without either
 * capability reaching into the other. It is never an exact token count.</p>
 */
public final class TextBudgetEstimator {

    private TextBudgetEstimator() {
    }

    public static int estimateUnits(String text) {
        if (!StringUtils.hasText(text)) {
            return 0;
        }
        int count = 0;
        for (char character : text.toCharArray()) {
            count += isCjk(character) ? 2 : 1;
        }
        return count;
    }

    private static boolean isCjk(char character) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(character);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.GENERAL_PUNCTUATION
                || block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
    }
}
