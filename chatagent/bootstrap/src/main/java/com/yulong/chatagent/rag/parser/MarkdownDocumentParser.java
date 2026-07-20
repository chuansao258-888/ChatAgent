package com.yulong.chatagent.rag.parser;

import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Parser for markdown uploads that preserves the original markdown content.
 */
@Component
public class MarkdownDocumentParser implements DocumentParser {

    private static final String MARKDOWN_LOCATOR = "Markdown document";

    private static final Map<String, Object> MARKDOWN_METADATA = Map.of(
            "contentFormat", "MARKDOWN",
            "parserType", ParserType.MARKDOWN.getType()
    );

    @Override
    public String getParserType() {
        return ParserType.MARKDOWN.getType();
    }

    @Override
    public ParseResult parse(byte[] content, String mimeType, Map<String, Object> options) {
        if (content == null || content.length == 0) {
            return ParseResult.ofText("");
        }

        String text = new String(content, StandardCharsets.UTF_8);
        return ParseResult.builder()
                .segments(List.of(new ParseSegment(text, 0, SegmentType.FULL, MARKDOWN_LOCATOR, MARKDOWN_METADATA)))
                .parserType(ParserType.MARKDOWN.getType())
                .build();
    }

    @Override
    public ParseResult parse(Supplier<InputStream> streamSupplier, String mimeType, Map<String, Object> options) {
        try (InputStream stream = streamSupplier.get()) {
            if (stream == null) {
                return ParseResult.ofText("");
            }
            String text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return ParseResult.builder()
                    .segments(List.of(new ParseSegment(text, 0, SegmentType.FULL, MARKDOWN_LOCATOR, MARKDOWN_METADATA)))
                    .parserType(ParserType.MARKDOWN.getType())
                    .build();
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse markdown stream", e);
        }
    }

    @Override
    public String extractText(InputStream stream, String fileName) {
        try {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse markdown file: " + fileName, e);
        }
    }

    @Override
    public boolean supports(DetectedFileType type) {
        return type != null && type.isMarkdown();
    }
}
