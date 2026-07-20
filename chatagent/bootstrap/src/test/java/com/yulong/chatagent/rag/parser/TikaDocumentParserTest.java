package com.yulong.chatagent.rag.parser;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TikaDocumentParserTest {

    private final TikaDocumentParser parser = new TikaDocumentParser();

    @Test
    void shouldAttachTextLocatorToPlainTextBytes() {
        ParseResult result = parser.parse(
                "first\nsecond".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        assertPlainTextContract(result, "first\nsecond");
    }

    @Test
    void shouldAttachTextLocatorToPlainTextStream() {
        ParseResult result = parser.parse(
                () -> new ByteArrayInputStream("first\nsecond".getBytes(StandardCharsets.UTF_8)),
                "text/plain",
                Map.of());

        assertPlainTextContract(result, "first\nsecond");
    }

    @Test
    void shouldRecognizePlainTextMimeWithCharset() {
        ParseResult result = parser.parse(
                "plain".getBytes(StandardCharsets.UTF_8), "text/plain; charset=UTF-8", Map.of());

        assertPlainTextContract(result, "plain");
    }

    @Test
    void shouldRecognizeTxtSelectedByExtensionWhenMimeIsGeneric() {
        ParseResult result = parser.parse(
                "plain".getBytes(StandardCharsets.UTF_8),
                "application/octet-stream",
                Map.of("fileExtension", "txt"));

        assertPlainTextContract(result, "plain");
    }

    @Test
    void shouldLeaveLaterPhaseTikaFormatsWithoutTextLocator() {
        ParseResult result = parser.parse(
                "tabular placeholder".getBytes(StandardCharsets.UTF_8), "text/csv", Map.of());

        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.text()).isEqualTo("tabular placeholder");
            assertThat(segment.sourceLocator()).isNull();
        });
    }

    @Test
    void shouldAttachDocumentLocatorToLegacyDocText() {
        ParseResult result = parser.parse(
                "legacy word text".getBytes(StandardCharsets.UTF_8),
                "application/msword",
                Map.of("fileExtension", "doc"));

        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.text()).isEqualTo("legacy word text");
            assertThat(segment.sourceLocator()).isEqualTo("Document");
        });
    }

    @Test
    void shouldNotClaimCsvOrSpreadsheetTypesOwnedByExplicitParsers() {
        assertThat(parser.supports(DetectedFileType.accepted("csv", "text/csv"))).isFalse();
        assertThat(parser.supports(DetectedFileType.accepted("xls", "application/vnd.ms-excel"))).isFalse();
        assertThat(parser.supports(DetectedFileType.accepted(
                "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))).isFalse();
        assertThat(parser.supports(DetectedFileType.accepted("doc", "application/msword"))).isTrue();
    }

    private void assertPlainTextContract(ParseResult result, String expectedText) {
        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.text()).isEqualTo(expectedText);
            assertThat(segment.index()).isZero();
            assertThat(segment.type()).isEqualTo(SegmentType.FULL);
            assertThat(segment.sourceLocator()).isEqualTo("Text");
        });
    }
}
