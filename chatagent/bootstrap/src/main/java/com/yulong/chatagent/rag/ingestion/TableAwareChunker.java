package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.ParseSegment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared deterministic table chunker for spreadsheet and CSV TABLE segments.
 * Parents are consecutive bounded row windows with the table header; Children are
 * consecutive max-character row groups that repeat the same header without overlap.
 */
@Component
public class TableAwareChunker {

    private final ObjectMapper objectMapper;

    @Value("${chatagent.rag.chunk.spreadsheet.max-rows-per-chunk:50}")
    private int maxRowsPerChunk = 50;

    @Value("${chatagent.rag.chunk.spreadsheet.max-chars:3000}")
    private int maxChars = 3000;

    public TableAwareChunker(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Retains the legacy draft shape for focused chunker tests while using the same
     * non-overlapping row-window authority as the v2 Parent/Child path.
     */
    public List<KnowledgeChunkDraft> chunk(String tableText, Map<String, Object> segmentMetadata) {
        TableData table = parseTable(tableText);
        if (table == null) {
            return List.of();
        }
        List<KnowledgeChunkDraft> drafts = new ArrayList<>();
        int chunkIndex = 0;
        for (RowRange parentRange : parentRanges(table.dataLines().size())) {
            for (RowRange childRange : childRanges(table, parentRange)) {
                String childContent = buildTable(table, childRange);
                Map<String, Object> metadata = childMetadata(
                        segmentMetadata, childRange, parentRange, childContent, chunkIndex, null);
                drafts.add(new KnowledgeChunkDraft(childContent, writeMetadata(metadata)));
                chunkIndex++;
            }
        }
        return drafts;
    }

    public List<ParentChildChunkDraft> chunkParentChild(String ingestionRevision,
                                                         RagSourceType sourceType,
                                                         String sourceId,
                                                         String documentId,
                                                         List<ParseSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }

        List<ParentChildChunkDraft> drafts = new ArrayList<>();
        int parentOrdinal = 0;
        int childOrdinal = 0;
        for (ParseSegment segment : segments) {
            if (segment == null || !StringUtils.hasText(segment.text())) {
                continue;
            }
            TableData table = parseTable(segment.text());
            if (table == null) {
                continue;
            }
            for (RowRange parentRange : parentRanges(table.dataLines().size())) {
                String rawParent = buildTable(table, parentRange);
                String parentLocator = sourceLocator(segment.metadata(), parentRange);
                String parentId = ParentChildIdentity.parentId(
                        sourceType,
                        sourceId,
                        documentId,
                        ingestionRevision,
                        parentOrdinal,
                        parentLocator,
                        rawParent);

                int childOrdinalInParent = 0;
                for (RowRange childRange : childRanges(table, parentRange)) {
                    String rawChild = buildTable(table, childRange);
                    String childLocator = sourceLocator(segment.metadata(), childRange);
                    String childId = ParentChildIdentity.childId(
                            parentId, childOrdinal, childLocator, rawChild);
                    Map<String, Object> metadata = childMetadata(
                            segment.metadata(), childRange, parentRange, rawChild, childOrdinal, parentId);
                    metadata.put("parentOrdinal", parentOrdinal);
                    metadata.put("childOrdinal", childOrdinal);
                    metadata.put("childOrdinalInParent", childOrdinalInParent);
                    metadata.put("ingestionRevision", ingestionRevision);

                    drafts.add(new ParentChildChunkDraft(
                            childId,
                            parentId,
                            parentOrdinal,
                            childOrdinal,
                            childLocator,
                            rawChild,
                            rawParent,
                            null,
                            writeMetadata(metadata)));
                    childOrdinalInParent++;
                    childOrdinal++;
                }
                parentOrdinal++;
            }
        }
        return drafts;
    }

    private List<RowRange> parentRanges(int dataRowCount) {
        if (dataRowCount == 0) {
            return List.of(new RowRange(0, 0));
        }
        List<RowRange> ranges = new ArrayList<>();
        int rowsPerParent = Math.max(1, maxRowsPerChunk);
        for (int start = 0; start < dataRowCount; start += rowsPerParent) {
            ranges.add(new RowRange(start, Math.min(start + rowsPerParent, dataRowCount)));
        }
        return ranges;
    }

    private List<RowRange> childRanges(TableData table, RowRange parentRange) {
        if (parentRange.start() == parentRange.end()) {
            return List.of(parentRange);
        }
        List<RowRange> ranges = new ArrayList<>();
        int limit = Math.max(1, maxChars);
        int baseLength = table.header().length() + 1 + table.separator().length();
        int start = parentRange.start();
        int currentLength = baseLength;

        for (int row = parentRange.start(); row < parentRange.end(); row++) {
            int nextLength = currentLength + 1 + table.dataLines().get(row).length();
            if (row > start && nextLength > limit) {
                ranges.add(new RowRange(start, row));
                start = row;
                currentLength = baseLength;
            }
            currentLength += 1 + table.dataLines().get(row).length();
        }
        ranges.add(new RowRange(start, parentRange.end()));
        return ranges;
    }

    private Map<String, Object> childMetadata(Map<String, Object> segmentMetadata,
                                              RowRange childRange,
                                              RowRange parentRange,
                                              String childContent,
                                              int chunkIndex,
                                              String parentId) {
        Map<String, Object> metadata = new LinkedHashMap<>(
                segmentMetadata == null ? Map.of() : segmentMetadata);
        int headerRowStart = metadataInt(metadata, "headerRowStart", metadataInt(metadata, "rowStart", 1));
        int headerRowEnd = metadataInt(metadata, "headerRowEnd", headerRowStart);
        int childRowStart = dataRowStart(headerRowEnd, childRange);
        int childRowEnd = dataRowEnd(headerRowEnd, childRange);
        int parentRowStart = dataRowStart(headerRowEnd, parentRange);
        int parentRowEnd = dataRowEnd(headerRowEnd, parentRange);
        String childLocator = sourceLocator(metadata, childRange);

        metadata.put("chunkIndex", chunkIndex);
        metadata.put("contentLength", childContent.length());
        metadata.put("chunkStrategy", "table_parent_child");
        metadata.put("rowStart", childRowStart);
        metadata.put("rowEnd", childRowEnd);
        metadata.put("parentRowStart", parentRowStart);
        metadata.put("parentRowEnd", parentRowEnd);
        metadata.put("range", rangeValue(metadata, childRange));
        metadata.put("sourceLocator", childLocator);
        if (parentId != null) {
            metadata.put("parentId", parentId);
        }
        return metadata;
    }

    private String sourceLocator(Map<String, Object> metadata, RowRange range) {
        int headerRowStart = metadataInt(metadata, "headerRowStart", metadataInt(metadata, "rowStart", 1));
        int headerRowEnd = metadataInt(metadata, "headerRowEnd", headerRowStart);
        if ("csv".equalsIgnoreCase(metadataText(metadata, "sourceFormat"))) {
            if (range.start() == range.end()) {
                return rowLabel(headerRowStart, headerRowEnd);
            }
            int start = dataRowStart(headerRowEnd, range);
            int end = dataRowEnd(headerRowEnd, range);
            return rowLabel(start, end) + " (header " + rowLabel(headerRowStart, headerRowEnd).toLowerCase() + ")";
        }

        String sheet = quoteSheetName(metadataText(metadata, "sheetName"));
        String dataRange = rangeValue(metadata, range);
        if (range.start() == range.end()) {
            return sheet + "!" + dataRange;
        }
        String headerRange = excelRange(metadata, headerRowStart, headerRowEnd);
        return sheet + "!" + dataRange + " (header " + headerRange + ")";
    }

    private String rangeValue(Map<String, Object> metadata, RowRange range) {
        int headerRowStart = metadataInt(metadata, "headerRowStart", metadataInt(metadata, "rowStart", 1));
        int headerRowEnd = metadataInt(metadata, "headerRowEnd", headerRowStart);
        if ("csv".equalsIgnoreCase(metadataText(metadata, "sourceFormat"))) {
            return range.start() == range.end()
                    ? rowLabel(headerRowStart, headerRowEnd)
                    : rowLabel(dataRowStart(headerRowEnd, range), dataRowEnd(headerRowEnd, range));
        }
        return range.start() == range.end()
                ? excelRange(metadata, headerRowStart, headerRowEnd)
                : excelRange(metadata, dataRowStart(headerRowEnd, range), dataRowEnd(headerRowEnd, range));
    }

    private String excelRange(Map<String, Object> metadata, int rowStart, int rowEnd) {
        int columnStart = metadataInt(metadata, "columnStart", 1);
        int columnEnd = metadataInt(metadata, "columnEnd", columnStart);
        return columnName(columnStart) + rowStart + ":" + columnName(columnEnd) + rowEnd;
    }

    private int dataRowStart(int headerRowEnd, RowRange range) {
        return range.start() == range.end() ? headerRowEnd : headerRowEnd + range.start() + 1;
    }

    private int dataRowEnd(int headerRowEnd, RowRange range) {
        return range.start() == range.end() ? headerRowEnd : headerRowEnd + range.end();
    }

    private String buildTable(TableData table, RowRange range) {
        StringBuilder content = new StringBuilder(table.header())
                .append('\n')
                .append(table.separator());
        for (int row = range.start(); row < range.end(); row++) {
            content.append('\n').append(table.dataLines().get(row));
        }
        return content.toString();
    }

    private TableData parseTable(String tableText) {
        if (!StringUtils.hasText(tableText)) {
            return null;
        }
        List<String> lines = tableText.lines().toList();
        if (lines.size() < 2) {
            return null;
        }
        return new TableData(lines.get(0), lines.get(1), lines.subList(2, lines.size()));
    }

    private int metadataInt(Map<String, Object> metadata, String key, int fallback) {
        Object value = metadata == null ? null : metadata.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(value.toString());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private String metadataText(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private String quoteSheetName(String sheetName) {
        if (StringUtils.hasText(sheetName) && sheetName.matches("[A-Za-z0-9_]+")) {
            return sheetName;
        }
        return "'" + String.valueOf(sheetName).replace("'", "''") + "'";
    }

    private String columnName(int oneBasedColumn) {
        StringBuilder result = new StringBuilder();
        int column = Math.max(1, oneBasedColumn);
        while (column > 0) {
            column--;
            result.insert(0, (char) ('A' + (column % 26)));
            column /= 26;
        }
        return result.toString();
    }

    private String rowLabel(int start, int end) {
        return start == end ? "Row " + start : "Rows " + start + "-" + end;
    }

    private String writeMetadata(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize table chunk metadata", e);
        }
    }

    private record TableData(String header, String separator, List<String> dataLines) {
    }

    private record RowRange(int start, int end) {
    }
}
