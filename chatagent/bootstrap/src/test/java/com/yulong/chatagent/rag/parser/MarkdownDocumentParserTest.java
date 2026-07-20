package com.yulong.chatagent.rag.parser;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownDocumentParserTest {

    @Test
    void shouldMarkParsedSegmentsAsMarkdown() {
        MarkdownDocumentParser parser = new MarkdownDocumentParser();

        ParseResult result = parser.parse("plain markdown note".getBytes(StandardCharsets.UTF_8), "text/markdown", Map.of());

        assertThat(result.getSegments()).hasSize(1);
        assertThat(result.getSegments().get(0)).satisfies(segment -> {
            assertThat(segment.text()).isEqualTo("plain markdown note");
            assertThat(segment.index()).isZero();
            assertThat(segment.type()).isEqualTo(SegmentType.FULL);
            assertThat(segment.sourceLocator()).isEqualTo("Markdown document");
            assertThat(segment.metadata())
                    .containsEntry("contentFormat", "MARKDOWN")
                    .containsEntry("parserType", ParserType.MARKDOWN.getType());
        });
    }

    @Test
    void shouldPreserveRawMarkdownAndLocatorFromStream() {
        MarkdownDocumentParser parser = new MarkdownDocumentParser();
        String raw = "# Heading\r\n\r\nbody\n";

        ParseResult result = parser.parse(
                () -> new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)),
                "text/markdown",
                Map.of());

        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.text()).isEqualTo(raw);
            assertThat(segment.index()).isZero();
            assertThat(segment.type()).isEqualTo(SegmentType.FULL);
            assertThat(segment.sourceLocator()).isEqualTo("Markdown document");
        });
    }
}
