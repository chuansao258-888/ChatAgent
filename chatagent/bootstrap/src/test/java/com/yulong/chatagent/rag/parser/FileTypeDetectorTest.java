package com.yulong.chatagent.rag.parser;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class FileTypeDetectorTest {

    private final FileTypeDetector detector = new FileTypeDetector();

    @Test
    void shouldRejectStandaloneImagesForKnowledgePipeline() {
        DetectedFileType detected = detector.detect(
                pngPrefix(),
                "scan.png",
                "image/png",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
        assertThat(detected.rejectionReason()).contains("standalone images");
    }

    @Test
    void shouldAcceptStandaloneImagesForSessionPipeline() {
        DetectedFileType detected = detector.detect(
                pngPrefix(),
                "scan.png",
                "image/png",
                PipelineSource.SESSION
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.isImage()).isTrue();
        assertThat(detected.mimeType()).isEqualTo("image/png");
    }

    @Test
    void shouldAcceptPptxExtension() {
        DetectedFileType detected = detector.detect(
                officeZip("ppt/presentation.xml"),
                "presentation.pptx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.isPowerPoint()).isTrue();
    }

    @Test
    void shouldAcceptXlsxExtension() {
        DetectedFileType detected = detector.detect(
                officeZip("xl/workbook.xml"),
                "data.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.isSpreadsheet()).isTrue();
    }

    @Test
    void shouldAcceptPptxWithZipMime() {
        DetectedFileType detected = detector.detect(
                officeZip("ppt/presentation.xml"),
                "slides.pptx",
                "application/zip",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.extension()).isEqualTo("pptx");
    }

    @Test
    void shouldAcceptXlsxWithOctetStreamMime() {
        DetectedFileType detected = detector.detect(
                officeZip("xl/workbook.xml"),
                "report.xlsx",
                "application/octet-stream",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
    }

    @Test
    void shouldRejectMacroEnabledWorkbookContentInsteadOfTreatingItAsXlsx() {
        DetectedFileType detected = detector.detect(
                macroWorkbookZip(),
                "upload.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
        assertThat(detected.mimeType()).isEqualTo("application/vnd.ms-excel.sheet.macroenabled.12");
        assertThat(detected.rejectionReason()).contains("conflicts with claimed type");
    }

    @Test
    void shouldRejectDeclaredXlsmEvenWhenContentIsMacroEnabledWorkbook() {
        DetectedFileType detected = detector.detect(
                macroWorkbookZip(),
                "upload.xlsm",
                "application/vnd.ms-excel.sheet.macroEnabled.12",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
        assertThat(detected.rejectionReason()).contains("Unsupported binary mime type");
    }

    @Test
    void shouldRejectLegacyPpt() {
        DetectedFileType detected = detector.detect(
                new byte[8],
                "old.ppt",
                "application/vnd.ms-powerpoint",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
        assertThat(detected.rejectionReason()).contains("Unsupported file extension");
    }

    @Test
    void shouldAcceptLegacyXlsFromStrongOleWorkbookEvidence() {
        DetectedFileType detected = detector.detect(
                ole2Prefix("Workbook"),
                "upload.bin",
                "application/octet-stream",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.extension()).isEqualTo("xls");
        assertThat(detected.mimeType()).isEqualTo("application/vnd.ms-excel");
        assertThat(detected.isSpreadsheet()).isTrue();
    }

    @Test
    void shouldRejectPlainZip() {
        DetectedFileType detected = detector.detect(
                zipPrefix(),
                "archive.zip",
                "application/zip",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
    }

    @Test
    void shouldUseOoxmlEntriesWhenFilenameAndMimeAreGeneric() {
        DetectedFileType detected = detector.detect(
                officeZip("word/document.xml"),
                "upload.bin",
                "application/octet-stream",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.extension()).isEqualTo("docx");
        assertThat(detected.isWord()).isTrue();
    }

    @Test
    void shouldRejectStrongOoxmlEvidenceThatConflictsWithClaimedBinaryType() {
        DetectedFileType detected = detector.detect(
                officeZip("word/document.xml"),
                "slides.pptx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isTrue();
        assertThat(detected.rejectionReason()).contains("conflicts with claimed type");
    }

    @Test
    void shouldUsePdfMagicWhenFilenameAndMimeAreGeneric() {
        DetectedFileType detected = detector.detect(
                "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII),
                "upload.bin",
                "application/octet-stream",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.extension()).isEqualTo("pdf");
        assertThat(detected.isPdf()).isTrue();
    }

    @Test
    void shouldUseOle2WordDirectoryEvidenceWhenMimeIsGeneric() {
        DetectedFileType detected = detector.detect(
                ole2Prefix("WordDocument"),
                "upload.bin",
                "application/octet-stream",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.extension()).isEqualTo("doc");
        assertThat(detected.mimeType()).isEqualTo("application/msword");
    }

    private byte[] zipPrefix() {
        return new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00, 0x00, 0x00};
    }

    private byte[] pngPrefix() {
        return new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    }

    private byte[] officeZip(String identifyingEntry) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
                zip.write("<Types/>".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry(identifyingEntry));
                zip.write("content".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] macroWorkbookZip() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
                zip.write(("<Types><Override PartName=\"/xl/workbook.xml\" ContentType=\""
                        + "application/vnd.ms-excel.sheet.macroEnabled.main+xml\"/></Types>")
                        .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("xl/workbook.xml"));
                zip.write("content".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("xl/vbaProject.bin"));
                zip.write("macro".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] ole2Prefix(String streamName) {
        byte[] magic = new byte[]{
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
        };
        byte[] name = streamName.getBytes(StandardCharsets.UTF_16LE);
        byte[] prefix = new byte[magic.length + 32 + name.length];
        System.arraycopy(magic, 0, prefix, 0, magic.length);
        System.arraycopy(name, 0, prefix, magic.length + 32, name.length);
        return prefix;
    }

    // ── HTML and CSV support ────────────────────────────────────────────

    @Test
    void shouldAcceptHtmlExtension() {
        DetectedFileType detected = detector.detect(
                "<html><body>Hello</body></html>".getBytes(),
                "page.html",
                "text/html",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.mimeType()).isEqualTo("text/html");
    }

    @Test
    void shouldAcceptHtmExtension() {
        DetectedFileType detected = detector.detect(
                "<html><body>Hello</body></html>".getBytes(),
                "page.htm",
                "text/html",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.mimeType()).isEqualTo("text/html");
    }

    @Test
    void shouldAcceptCsvExtension() {
        DetectedFileType detected = detector.detect(
                "header1,header2\nvalue1,value2".getBytes(),
                "data.csv",
                "text/csv",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.mimeType()).isEqualTo("text/csv");
    }

    @Test
    void shouldAcceptCsvWithTextPlainMime() {
        DetectedFileType detected = detector.detect(
                "a,b\n1,2".getBytes(),
                "data.csv",
                "text/plain",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.mimeType()).isEqualTo("text/csv");
    }

    @Test
    void shouldPreserveExplicitCsvMimeWithoutFilenameExtension() {
        DetectedFileType detected = detector.detect(
                "a,b\n1,2".getBytes(),
                "upload",
                "text/csv",
                PipelineSource.SESSION
        );

        assertThat(detected.rejected()).isFalse();
        assertThat(detected.mimeType()).isEqualTo("text/csv");
        assertThat(detected.isCsv()).isTrue();
    }

    @Test
    void shouldAcceptHtmlMimeWithoutMatchingExtension() {
        DetectedFileType detected = detector.detect(
                "<html><body>Hi</body></html>".getBytes(),
                "unknown_file",
                "text/html",
                PipelineSource.KNOWLEDGE
        );

        assertThat(detected.rejected()).isFalse();
    }

    /**
     * Regression: every MIME type and extension used in the Phase 10a
     * doc-ingestion SMOKE_CATALOG must be accepted by the detector.
     */
    @Test
    void shouldAcceptAllDocIngestionCatalogFormats() {
        String[][] catalogEntries = {
                {"txt", "text/plain"},
                {"pdf", "application/pdf"},
                {"html", "text/html"},
                {"md", "text/markdown"},
                {"csv", "text/csv"},
                {"xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"},
        };
        for (String[] entry : catalogEntries) {
            byte[] prefix = switch (entry[0]) {
                case "pdf" -> "%PDF-1.4 test content".getBytes();
                case "html" -> "<html><body>test</body></html>".getBytes();
                case "xlsx" -> officeZip("xl/workbook.xml");
                case "csv" -> "name,value\nA,1".getBytes();
                case "md" -> "# Title\n\nParagraph text".getBytes();
                default -> "plain text content".getBytes();
            };
            DetectedFileType detected = detector.detect(
                    prefix,
                    "test." + entry[0],
                    entry[1],
                    PipelineSource.KNOWLEDGE
            );
            assertThat(detected.rejected())
                    .as("Phase 10a catalog format %s/%s should be accepted", entry[0], entry[1])
                    .isFalse();
        }
    }
}
