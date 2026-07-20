package com.yulong.chatagent.rag.parser;

import java.util.Map;

/**
 * Atomic parser output unit that keeps minimal structure and positional metadata.
 *
 * <p>{@code sourceLocator} is the parser-derived, user-readable original location
 * (for example a PDF page range, slide number, section path, spreadsheet range, or
 * CSV row range). It is immutable parser output: LLM enrichment must never mutate it.
 * Parser-specific structural attributes remain available through {@link #metadata()}.</p>
 */
public record ParseSegment(
        String text,
        int index,
        SegmentType type,
        String sourceLocator,
        Map<String, Object> metadata
) {

    public ParseSegment {
        text = text == null ? "" : text;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        type = type == null ? SegmentType.FULL : type;
        sourceLocator = sourceLocator == null || sourceLocator.isBlank() ? null : sourceLocator;
    }

    /**
     * Backwards-compatible constructor preserving the previous four-argument shape.
     * Existing callers that do not yet derive a locator produce a segment with a
     * {@code null} source locator.
     */
    public ParseSegment(String text, int index, SegmentType type, Map<String, Object> metadata) {
        this(text, index, type, null, metadata);
    }

    public int charCount() {
        return text.length();
    }
}
