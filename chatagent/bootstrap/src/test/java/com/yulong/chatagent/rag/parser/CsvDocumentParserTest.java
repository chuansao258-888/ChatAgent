package com.yulong.chatagent.rag.parser;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CsvDocumentParserTest {

    private final CsvDocumentParser parser = new CsvDocumentParser();

    @Test
    void shouldPreserveQuotedEscapedMultilineAndEmptyRowsAsTableValues() {
        String csv = "Name,Note,Amount\n"
                + "\"Alice, A.\",\"line one\nline two\",1200\n"
                + "\"Bob \"\"B\"\"\",plain,42\n"
                + ",, ";

        ParseResult result = parse(csv);

        assertThat(result.getParserType()).isEqualTo(ParserType.CSV.getType());
        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.type()).isEqualTo(SegmentType.TABLE);
            assertThat(segment.sourceLocator()).isEqualTo("Rows 1-4");
            assertThat(segment.text())
                    .contains("| Name | Note | Amount |")
                    .contains("Alice, A.")
                    .contains("line one<br>line two")
                    .contains("Bob \"B\"")
                    .contains("|  |  |   |");
            assertThat(segment.metadata())
                    .containsEntry("sourceFormat", "csv")
                    .containsEntry("rowStart", 1)
                    .containsEntry("rowEnd", 4)
                    .containsEntry("columnEnd", 3);
        });
    }

    @Test
    void shouldRejectMalformedUnclosedQuote() {
        assertThatThrownBy(() -> parse("Name,Note\nAlice,\"unterminated"))
                .isInstanceOf(FileRejectedException.class)
                .hasMessageContaining("Malformed comma-delimited CSV");
    }

    @Test
    void shouldRejectNonEmptyRecordWithWrongColumnCount() {
        assertThatThrownBy(() -> parse("A,B\n1"))
                .isInstanceOf(FileRejectedException.class)
                .hasMessageContaining("expected 2");
    }

    @Test
    void shouldNotAutoDetectSemicolonOrTabDelimiters() {
        ParseResult semicolon = parse("A;B\n1;2");
        ParseResult tab = parse("A\tB\n1\t2");

        assertThat(semicolon.getSegments().get(0).metadata()).containsEntry("columnEnd", 1);
        assertThat(semicolon.getSegments().get(0).text()).contains("A;B", "1;2");
        assertThat(tab.getSegments().get(0).metadata()).containsEntry("columnEnd", 1);
        assertThat(tab.getSegments().get(0).text()).contains("A\tB", "1\t2");
    }

    @Test
    void shouldSupportOnlyDetectedCsv() {
        assertThat(parser.supports(DetectedFileType.accepted("csv", "text/csv"))).isTrue();
        assertThat(parser.supports(DetectedFileType.accepted("txt", "text/plain"))).isFalse();
    }

    private ParseResult parse(String csv) {
        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
        return parser.parse(() -> new ByteArrayInputStream(bytes), "text/csv", Map.of("fileExtension", "csv"));
    }
}
