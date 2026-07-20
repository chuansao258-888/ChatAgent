package com.yulong.chatagent.rag.parser;

import com.yulong.chatagent.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Generic document parser backed by Apache Tika.
 */
@Slf4j
@Component
public class TikaDocumentParser implements DocumentParser {

    private static final Tika TIKA = new Tika();

    /**
     * TXT/plain-text documents have no structural locator; the parser emits a single FULL
     * segment spanning the whole document. This label is the Parent locator that Child
     * formation will scope into (e.g. {@code "Text block 1"}).
     */
    private static final String TXT_LOCATOR = "Text";
    private static final String DOCUMENT_LOCATOR = "Document";

    @Override
    public String getParserType() {
        return ParserType.TIKA.getType();
    }

    @Override
    public ParseResult parse(byte[] content, String mimeType, Map<String, Object> options) {
        if (content == null || content.length == 0) {
            return ParseResult.ofText("");
        }

        try (ByteArrayInputStream is = new ByteArrayInputStream(content)) {
            String text = TIKA.parseToString(is);
            String cleaned = TextCleanupUtil.cleanup(text);
            return ParseResult.builder()
                    .segments(List.of(new ParseSegment(
                            cleaned, 0, SegmentType.FULL, resolveSourceLocator(mimeType, options), Map.of())))
                    .parserType(ParserType.TIKA.getType())
                    .build();
        } catch (Exception e) {
            log.error("Tika parsing failed: mimeType={}", mimeType, e);
            throw new BizException("Document parsing failed: " + e.getMessage());
        }
    }

    @Override
    public ParseResult parse(Supplier<InputStream> streamSupplier, String mimeType, Map<String, Object> options) {
        try (InputStream stream = streamSupplier.get()) {
            if (stream == null) {
                return ParseResult.ofText("");
            }
            String text = TIKA.parseToString(stream);
            String cleaned = TextCleanupUtil.cleanup(text);
            return ParseResult.builder()
                    .segments(List.of(new ParseSegment(
                            cleaned, 0, SegmentType.FULL, resolveSourceLocator(mimeType, options), Map.of())))
                    .parserType(ParserType.TIKA.getType())
                    .build();
        } catch (Exception e) {
            log.error("Tika stream parsing failed: mimeType={}", mimeType, e);
            throw new BizException("Document parsing failed: " + e.getMessage());
        }
    }

    @Override
    public String extractText(InputStream stream, String fileName) {
        try {
            String text = TIKA.parseToString(stream);
            return TextCleanupUtil.cleanup(text);
        } catch (Exception e) {
            log.error("Text extraction failed: fileName={}", fileName, e);
            throw new BizException("Failed to parse file: " + fileName);
        }
    }

    @Override
    public boolean supports(DetectedFileType type) {
        return type != null
                && !type.rejected()
                && !type.isMarkdown()
                && !type.isPdf()
                && !type.isImage()
                && !type.isHtml()
                && !type.isWord()
                && !type.isPowerPoint()
                && !type.isSpreadsheet()
                && !type.isCsv();
    }

    private String resolveSourceLocator(String mimeType, Map<String, Object> options) {
        String baseMimeType = mimeType == null ? "" : mimeType.split(";", 2)[0].trim();
        Object fileExtension = options == null ? null : options.get("fileExtension");
        if ("text/plain".equalsIgnoreCase(baseMimeType)
                || "txt".equalsIgnoreCase(String.valueOf(fileExtension))) {
            return TXT_LOCATOR;
        }
        return "application/msword".equalsIgnoreCase(baseMimeType)
                || "doc".equalsIgnoreCase(String.valueOf(fileExtension))
                ? DOCUMENT_LOCATOR
                : null;
    }
}
