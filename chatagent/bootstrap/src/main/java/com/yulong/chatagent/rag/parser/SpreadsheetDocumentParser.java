package com.yulong.chatagent.rag.parser;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Structure-aware POI parser for legacy XLS and OOXML XLSX workbooks. It emits
 * displayed-value TABLE segments while keeping formulas and merged ranges in metadata.
 */
@Component
public class SpreadsheetDocumentParser implements DocumentParser {

    private static final int MAX_SHEETS = 20;
    private static final int MAX_ROWS_PER_SHEET = 10_000;
    private static final int MAX_COLUMNS = 200;

    @Override
    public String getParserType() {
        return ParserType.SPREADSHEET.getType();
    }

    @Override
    public ParseResult parse(Supplier<InputStream> streamSupplier,
                             String mimeType,
                             Map<String, Object> options) {
        try (InputStream stream = streamSupplier.get()) {
            if (stream == null) {
                return emptyResult();
            }
            try (Workbook workbook = WorkbookFactory.create(stream)) {
                String sourceFormat = resolveSourceFormat(mimeType, options);
                return ParseResult.builder()
                        .segments(extractSegments(workbook, sourceFormat))
                        .parserType(ParserType.SPREADSHEET.getType())
                        .build();
            }
        } catch (Exception e) {
            throw new FileRejectedException("Failed to parse spreadsheet: " + safeMessage(e));
        }
    }

    @Override
    public boolean supports(DetectedFileType type) {
        return type != null && !type.rejected() && type.isSpreadsheet();
    }

    List<ParseSegment> extractSegments(Workbook workbook, String sourceFormat) {
        List<ParseSegment> segments = new ArrayList<>();
        int sheetCount = Math.min(workbook.getNumberOfSheets(), MAX_SHEETS);
        int globalTableIndex = 0;
        DataFormatter formatter = new DataFormatter();
        formatter.setUseCachedValuesForFormulaCells(true);

        for (int sheetIndex = 0; sheetIndex < sheetCount; sheetIndex++) {
            Sheet sheet = workbook.getSheetAt(sheetIndex);
            if (sheet.getPhysicalNumberOfRows() == 0) {
                continue;
            }

            List<CellRangeAddress> mergedRanges = sheet.getMergedRegions();
            List<TableRegion> regions = detectTableRegions(sheet, formatter, mergedRanges);
            for (TableRegion region : regions) {
                String content = buildMarkdownTable(sheet, region, formatter, mergedRanges);
                if (content.isEmpty()) {
                    continue;
                }

                String range = cellRef(region.colStart, region.rowStart)
                        + ":" + cellRef(region.colEnd - 1, region.rowEnd - 1);
                String sheetName = sheet.getSheetName();
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("docType", "spreadsheet");
                metadata.put("sourceFormat", sourceFormat);
                metadata.put("parserType", "spreadsheet-poi");
                metadata.put("contentFormat", "TABLE");
                metadata.put("sheetName", sheetName);
                metadata.put("sheetIndex", sheetIndex);
                metadata.put("tableIndex", globalTableIndex);
                metadata.put("rowStart", region.rowStart + 1);
                metadata.put("rowEnd", region.rowEnd);
                metadata.put("columnStart", region.colStart + 1);
                metadata.put("columnEnd", region.colEnd);
                metadata.put("headerRowStart", region.rowStart + 1);
                metadata.put("headerRowEnd", region.rowStart + 1);
                metadata.put("range", range);

                List<String> formulaCells = formulaCells(sheet, region);
                if (!formulaCells.isEmpty()) {
                    metadata.put("hasFormula", true);
                    metadata.put("formulaCells", formulaCells);
                }
                List<String> regionMergedRanges = mergedRanges.stream()
                        .filter(merged -> intersects(merged, region))
                        .map(CellRangeAddress::formatAsString)
                        .toList();
                if (!regionMergedRanges.isEmpty()) {
                    metadata.put("mergedRanges", regionMergedRanges);
                }

                String sourceLocator = quoteSheetName(sheetName) + "!" + range;
                segments.add(new ParseSegment(
                        content, globalTableIndex, SegmentType.TABLE, sourceLocator, metadata));
                globalTableIndex++;
            }
        }
        return segments;
    }

    List<TableRegion> detectTableRegions(Sheet sheet,
                                         DataFormatter formatter,
                                         List<CellRangeAddress> mergedRanges) {
        int firstRow = sheet.getFirstRowNum();
        int lastRow = Math.min(sheet.getLastRowNum(), firstRow + MAX_ROWS_PER_SHEET - 1);
        int maxColumn = maxColumn(sheet, firstRow, lastRow, mergedRanges);

        List<TableRegion> regions = new ArrayList<>();
        int regionStart = -1;
        for (int rowIndex = firstRow; rowIndex <= lastRow; rowIndex++) {
            boolean empty = isRowEmpty(sheet, rowIndex, maxColumn, formatter, mergedRanges);
            if (!empty && regionStart < 0) {
                regionStart = rowIndex;
            } else if (empty && regionStart >= 0) {
                addRegion(regions, sheet, regionStart, rowIndex, maxColumn, formatter, mergedRanges);
                regionStart = -1;
            }
        }
        if (regionStart >= 0) {
            addRegion(regions, sheet, regionStart, lastRow + 1, maxColumn, formatter, mergedRanges);
        }
        return regions;
    }

    private void addRegion(List<TableRegion> regions,
                           Sheet sheet,
                           int rowStart,
                           int rowEnd,
                           int maxColumn,
                           DataFormatter formatter,
                           List<CellRangeAddress> mergedRanges) {
        int columnStart = maxColumn;
        int columnEnd = 0;
        for (int rowIndex = rowStart; rowIndex < rowEnd; rowIndex++) {
            for (int columnIndex = 0; columnIndex < maxColumn; columnIndex++) {
                if (!displayedValue(sheet, rowIndex, columnIndex, formatter, mergedRanges).isBlank()) {
                    columnStart = Math.min(columnStart, columnIndex);
                    columnEnd = Math.max(columnEnd, columnIndex + 1);
                }
            }
        }
        if (columnEnd > columnStart) {
            regions.add(new TableRegion(rowStart, rowEnd, columnStart, columnEnd));
        }
    }

    private int maxColumn(Sheet sheet,
                          int firstRow,
                          int lastRow,
                          List<CellRangeAddress> mergedRanges) {
        int maxColumn = 0;
        for (int rowIndex = firstRow; rowIndex <= lastRow; rowIndex++) {
            var row = sheet.getRow(rowIndex);
            if (row != null && row.getLastCellNum() > maxColumn) {
                maxColumn = row.getLastCellNum();
            }
        }
        for (CellRangeAddress merged : mergedRanges) {
            if (merged.getLastRow() >= firstRow && merged.getFirstRow() <= lastRow) {
                maxColumn = Math.max(maxColumn, merged.getLastColumn() + 1);
            }
        }
        return Math.min(maxColumn, MAX_COLUMNS);
    }

    private boolean isRowEmpty(Sheet sheet,
                               int rowIndex,
                               int maxColumn,
                               DataFormatter formatter,
                               List<CellRangeAddress> mergedRanges) {
        for (int columnIndex = 0; columnIndex < maxColumn; columnIndex++) {
            if (!displayedValue(sheet, rowIndex, columnIndex, formatter, mergedRanges).isBlank()) {
                return false;
            }
        }
        return true;
    }

    private String buildMarkdownTable(Sheet sheet,
                                      TableRegion region,
                                      DataFormatter formatter,
                                      List<CellRangeAddress> mergedRanges) {
        if (region.rowEnd <= region.rowStart) {
            return "";
        }
        StringBuilder table = new StringBuilder();
        for (int rowIndex = region.rowStart; rowIndex < region.rowEnd; rowIndex++) {
            if (rowIndex > region.rowStart) {
                table.append('\n');
            }
            table.append('|');
            for (int columnIndex = region.colStart; columnIndex < region.colEnd; columnIndex++) {
                String value = displayedValue(sheet, rowIndex, columnIndex, formatter, mergedRanges);
                table.append(' ').append(escapeCell(value)).append(" |");
            }
            if (rowIndex == region.rowStart) {
                table.append("\n|");
                for (int columnIndex = region.colStart; columnIndex < region.colEnd; columnIndex++) {
                    table.append(" --- |");
                }
            }
        }
        return table.toString();
    }

    private String displayedValue(Sheet sheet,
                                  int rowIndex,
                                  int columnIndex,
                                  DataFormatter formatter,
                                  List<CellRangeAddress> mergedRanges) {
        Cell cell = cellAt(sheet, rowIndex, columnIndex);
        for (CellRangeAddress merged : mergedRanges) {
            if (merged.isInRange(rowIndex, columnIndex)) {
                cell = cellAt(sheet, merged.getFirstRow(), merged.getFirstColumn());
                break;
            }
        }
        return cell == null ? "" : TextCleanupUtil.stripNullCharacters(formatter.formatCellValue(cell));
    }

    private Cell cellAt(Sheet sheet, int rowIndex, int columnIndex) {
        var row = sheet.getRow(rowIndex);
        return row == null ? null : row.getCell(columnIndex);
    }

    private List<String> formulaCells(Sheet sheet, TableRegion region) {
        List<String> formulas = new ArrayList<>();
        for (int rowIndex = region.rowStart; rowIndex < region.rowEnd; rowIndex++) {
            var row = sheet.getRow(rowIndex);
            if (row == null) {
                continue;
            }
            for (int columnIndex = region.colStart; columnIndex < region.colEnd; columnIndex++) {
                Cell cell = row.getCell(columnIndex);
                if (cell != null && cell.getCellType() == CellType.FORMULA) {
                    formulas.add(cellRef(columnIndex, rowIndex) + "=" + cell.getCellFormula());
                }
            }
        }
        return formulas;
    }

    private boolean intersects(CellRangeAddress merged, TableRegion region) {
        return merged.getLastRow() >= region.rowStart
                && merged.getFirstRow() < region.rowEnd
                && merged.getLastColumn() >= region.colStart
                && merged.getFirstColumn() < region.colEnd;
    }

    private String resolveSourceFormat(String mimeType, Map<String, Object> options) {
        Object extension = options == null ? null : options.get("fileExtension");
        return "xls".equalsIgnoreCase(String.valueOf(extension))
                || "application/vnd.ms-excel".equalsIgnoreCase(mimeType)
                ? "xls"
                : "xlsx";
    }

    private String escapeCell(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("|", "\\|")
                .replace("\n", "<br>")
                .trim();
    }

    private String quoteSheetName(String sheetName) {
        if (sheetName != null && sheetName.matches("[A-Za-z0-9_]+")) {
            return sheetName;
        }
        return "'" + String.valueOf(sheetName).replace("'", "''") + "'";
    }

    private String cellRef(int column, int row) {
        StringBuilder reference = new StringBuilder();
        int current = column;
        while (current >= 0) {
            reference.insert(0, (char) ('A' + (current % 26)));
            current = current / 26 - 1;
        }
        reference.append(row + 1);
        return reference.toString();
    }

    private ParseResult emptyResult() {
        return ParseResult.builder()
                .segments(List.of())
                .parserType(ParserType.SPREADSHEET.getType())
                .build();
    }

    private String safeMessage(Exception exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }

    record TableRegion(int rowStart, int rowEnd, int colStart, int colEnd) {
    }
}
