package com.yulong.chatagent.rag.parser;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Comma-only RFC-4180 CSV parser. The first record is the table header and each
 * subsequent record remains an ordered displayed-value row, including empty rows.
 */
@Component
public class CsvDocumentParser implements DocumentParser {

    private static final CSVFormat CSV_FORMAT = CSVFormat.RFC4180.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .setIgnoreEmptyLines(false)
            .get();

    @Override
    public String getParserType() {
        return ParserType.CSV.getType();
    }

    @Override
    public ParseResult parse(Supplier<InputStream> streamSupplier,
                             String mimeType,
                             Map<String, Object> options) {
        try (InputStream stream = streamSupplier.get()) {
            if (stream == null) {
                return emptyResult();
            }
            String csv = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            if (csv.startsWith("\uFEFF")) {
                csv = csv.substring(1);
            }
            if (csv.isBlank()) {
                return emptyResult();
            }
            return parseCsv(csv);
        } catch (FileRejectedException e) {
            throw e;
        } catch (Exception e) {
            throw new FileRejectedException("Malformed comma-delimited CSV: " + safeMessage(e));
        }
    }

    @Override
    public boolean supports(DetectedFileType type) {
        return type != null && !type.rejected() && type.isCsv();
    }

    private ParseResult parseCsv(String csv) throws Exception {
        try (CSVParser parser = CSVParser.parse(csv, CSV_FORMAT)) {
            List<String> header = parser.getHeaderNames().stream()
                    .map(this::normalizeValue)
                    .toList();
            if (header.isEmpty() || header.stream().allMatch(String::isBlank)) {
                throw new FileRejectedException("Malformed comma-delimited CSV: a non-empty header is required");
            }

            List<List<String>> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                List<String> row = normalizeRecord(record, header.size());
                rows.add(row);
            }

            String table = buildMarkdownTable(header, rows);
            int rowEnd = 1 + rows.size();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("docType", "spreadsheet");
            metadata.put("sourceFormat", "csv");
            metadata.put("parserType", "commons-csv");
            metadata.put("contentFormat", "TABLE");
            metadata.put("tableIndex", 0);
            metadata.put("rowStart", 1);
            metadata.put("rowEnd", rowEnd);
            metadata.put("columnStart", 1);
            metadata.put("columnEnd", header.size());
            metadata.put("headerRowStart", 1);
            metadata.put("headerRowEnd", 1);
            metadata.put("range", rowLabel(1, rowEnd));

            return ParseResult.builder()
                    .segments(List.of(new ParseSegment(
                            table, 0, SegmentType.TABLE, rowLabel(1, rowEnd), metadata)))
                    .parserType(ParserType.CSV.getType())
                    .build();
        }
    }

    private List<String> normalizeRecord(CSVRecord record, int columnCount) {
        List<String> values = new ArrayList<>(record.size());
        for (String value : record) {
            values.add(normalizeValue(value));
        }
        if (values.size() == columnCount) {
            return values;
        }
        if (values.size() < columnCount && values.stream().allMatch(String::isBlank)) {
            while (values.size() < columnCount) {
                values.add("");
            }
            return values;
        }
        throw new FileRejectedException(
                "Malformed comma-delimited CSV: record " + record.getRecordNumber()
                        + " has " + values.size() + " columns; expected " + columnCount);
    }

    private String buildMarkdownTable(List<String> header, List<List<String>> rows) {
        StringBuilder table = new StringBuilder();
        appendMarkdownRow(table, header);
        table.append('\n');
        appendMarkdownRow(table, header.stream().map(ignored -> "---").toList());
        for (List<String> row : rows) {
            table.append('\n');
            appendMarkdownRow(table, row);
        }
        return table.toString();
    }

    private void appendMarkdownRow(StringBuilder table, List<String> values) {
        table.append('|');
        for (String value : values) {
            table.append(' ').append(escapeMarkdownCell(value)).append(" |");
        }
    }

    private String normalizeValue(String value) {
        return TextCleanupUtil.stripNullCharacters(value == null ? "" : value)
                .replace("\r\n", "\n")
                .replace('\r', '\n');
    }

    private String escapeMarkdownCell(String value) {
        return normalizeValue(value)
                .replace("|", "\\|")
                .replace("\n", "<br>");
    }

    private String rowLabel(int start, int end) {
        return start == end ? "Row " + start : "Rows " + start + "-" + end;
    }

    private ParseResult emptyResult() {
        return ParseResult.builder()
                .segments(List.of())
                .parserType(ParserType.CSV.getType())
                .build();
    }

    private String safeMessage(Exception exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }
}
