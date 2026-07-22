package com.yulong.chatagent.rag.parser;

import com.yulong.chatagent.exception.BizException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Evidence-preserving PDF parser. PDFBox owns only page counting and fallback rendering;
 * MinerU receives the complete PDF once and this parser reconciles every expected page.
 */
@Component
@Slf4j
public class PdfDocumentParser implements DocumentParser {

    private static final int MAX_FILE_BYTES = 30 * 1024 * 1024;

    private final VdpEngine minerU;
    private final VdpEngine pageLlm;
    private final long documentTimeoutMs;
    private final PdfPageRenderer pageRenderer;
    private final MeterRegistry meterRegistry;

    @Autowired
    public PdfDocumentParser(ObjectProvider<MinerUVdpEngine> minerUProvider,
                             ObjectProvider<VlmVdpEngine> pageLlmProvider,
                             @Value("${chatagent.rag.vdp.knowledge-document-timeout-ms:300000}") long documentTimeoutMs,
                             @Value("${chatagent.rag.vdp.pdf-render-dpi:120}") float renderDpi,
                             ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(
                minerUProvider.getIfAvailable(),
                pageLlmProvider.getIfAvailable(),
                documentTimeoutMs,
                renderDpi,
                meterRegistryProvider.getIfAvailable()
        );
    }

    PdfDocumentParser(VdpEngine minerU,
                      VdpEngine pageLlm,
                      long documentTimeoutMs,
                      float renderDpi) {
        this(minerU, pageLlm, documentTimeoutMs, renderDpi, null);
    }

    PdfDocumentParser(VdpEngine minerU,
                      VdpEngine pageLlm,
                      long documentTimeoutMs,
                      float renderDpi,
                      MeterRegistry meterRegistry) {
        this.minerU = minerU;
        this.pageLlm = pageLlm;
        this.documentTimeoutMs = Math.max(1_000L, documentTimeoutMs);
        this.pageRenderer = new PdfPageRenderer(renderDpi);
        this.meterRegistry = meterRegistry;
    }

    @Override
    public String getParserType() {
        return ParserType.PDFBOX.getType();
    }

    @Override
    public ParseResult parse(byte[] content, String mimeType, Map<String, Object> options) {
        if (content == null || content.length == 0) {
            return emptyResult();
        }
        if (content.length > MAX_FILE_BYTES) {
            return oversizedFileResult();
        }
        try (PDDocument document = Loader.loadPDF(content)) {
            return extractPages(document, options, () -> new ByteArrayInputStream(content));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("PDF parsing failed: mimeType={}", mimeType, e);
            throw new BizException("PDF parsing failed: " + safeMessage(e));
        }
    }

    @Override
    public ParseResult parse(Supplier<InputStream> streamSupplier,
                             String mimeType,
                             Map<String, Object> options) {
        try (InputStream stream = streamSupplier.get()) {
            if (stream == null) {
                return emptyResult();
            }
            long fileSizeBytes = resolveFileSizeBytes(options);
            if (fileSizeBytes > MAX_FILE_BYTES) {
                return oversizedFileResult();
            }
            InputStream guardedStream = fileSizeBytes > 0
                    ? stream
                    : new SizeLimitedInputStream(stream, MAX_FILE_BYTES);
            try (guardedStream;
                 RandomAccessReadBuffer readBuffer = new RandomAccessReadBuffer(guardedStream);
                 PDDocument document = Loader.loadPDF(readBuffer)) {
                return extractPages(document, options, streamSupplier);
            }
        } catch (FileSizeLimitExceededException e) {
            return oversizedFileResult();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("PDF parsing failed: " + safeMessage(e));
        }
    }

    private ParseResult extractPages(PDDocument document,
                                     Map<String, Object> options,
                                     Supplier<InputStream> pdfStreamSupplier) {
        PipelineSource pipelineSource = resolvePipelineSource(options);
        Timer.Sample sample = VdpMetricsSupport.start(meterRegistry);
        String extractionMode = "ERROR";
        try {
            int pageCount = document.getNumberOfPages();
            if (pageCount <= 0) {
                throw new IllegalStateException("PDF contains no pages");
            }
            List<Integer> expectedPageIndices = IntStream.range(0, pageCount).boxed().toList();
            VdpOptions vdpOptions = buildVdpOptions(options);
            List<VdpPageResult> minerUResults = parseFullDocumentOnce(
                    pdfStreamSupplier, expectedPageIndices, vdpOptions, pipelineSource);
            Reconciliation reconciliation = reconcilePages(
                    document, expectedPageIndices, minerUResults, vdpOptions);
            extractionMode = reconciliation.fallbackPageCount() == 0
                    ? "MINERU_FULL_DOCUMENT"
                    : "MINERU_WITH_PAGE_LLM";

            Map<String, Object> diagnostics = new LinkedHashMap<>();
            diagnostics.put("pageCount", pageCount);
            diagnostics.put("parsedPageCount", reconciliation.parsedPageCount());
            diagnostics.put("emptyConfirmedPageCount", reconciliation.emptyConfirmedPageCount());
            diagnostics.put("pageLlmFallbackCount", reconciliation.fallbackPageCount());
            diagnostics.put("failedPageCount", 0);
            diagnostics.put("pageStates", reconciliation.pageStates());

            List<String> warnings = reconciliation.fallbackPageCount() == 0
                    ? List.of()
                    : List.of("Page LLM compensated %d MinerU-missing/failed page(s)"
                    .formatted(reconciliation.fallbackPageCount()));

            log.info("PDF parse completed: pipelineSource={}, extractionMode={}, pageCount={}, parsedPageCount={}, emptyConfirmedPageCount={}, pageLlmFallbackCount={}",
                    pipelineSource,
                    extractionMode,
                    pageCount,
                    reconciliation.parsedPageCount(),
                    reconciliation.emptyConfirmedPageCount(),
                    reconciliation.fallbackPageCount());

            return ParseResult.builder()
                    .segments(reconciliation.segments())
                    .parserType(ParserType.PDFBOX.getType())
                    .extractionMode(extractionMode)
                    .qualityLevel(reconciliation.fallbackPageCount() == 0 ? QualityLevel.HIGH : QualityLevel.MEDIUM)
                    .diagnostics(diagnostics)
                    .warnings(warnings)
                    .metadata(Map.of("pageCount", pageCount))
                    .build();
        } finally {
            VdpMetricsSupport.stop(
                    meterRegistry,
                    sample,
                    "vdp.document.parse.latency",
                    "pipelineSource", VdpMetricsSupport.pipelineSourceTag(pipelineSource),
                    "extractionMode", extractionMode
            );
        }
    }

    private List<VdpPageResult> parseFullDocumentOnce(Supplier<InputStream> pdfStreamSupplier,
                                                       List<Integer> expectedPageIndices,
                                                       VdpOptions options,
                                                       PipelineSource pipelineSource) {
        if (minerU == null || !minerU.supportedModes().contains(VdpMode.PDF_PAGE_BATCH)) {
            throw new IllegalStateException("MinerU full-document PDF parser is unavailable");
        }
        CompletableFuture<List<VdpPageResult>> future;
        try {
            future = minerU.parsePagesAsync(pdfStreamSupplier, expectedPageIndices, options, Runnable::run);
        } catch (RuntimeException e) {
            throw new IllegalStateException("MinerU full-document submission failed: " + safeMessage(e), e);
        }
        if (future == null) {
            throw new IllegalStateException("MinerU full-document submission returned no future");
        }
        long timeoutMs = Math.max(documentTimeoutMs, minerU.suggestedDocumentTimeoutMs(pipelineSource));
        try {
            List<VdpPageResult> results = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (results == null || results.isEmpty()) {
                throw new IllegalStateException("MinerU successful response contained no page-level results");
            }
            return List.copyOf(results);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("MinerU full-document parsing timed out after " + timeoutMs + " ms", e);
        } catch (ExecutionException e) {
            future.cancel(true);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("MinerU full-document parsing failed: " + safeMessage(cause), cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MinerU full-document parsing was interrupted", e);
        }
    }

    private Reconciliation reconcilePages(PDDocument document,
                                          List<Integer> expectedPageIndices,
                                          List<VdpPageResult> minerUResults,
                                          VdpOptions options) {
        Map<Integer, VdpPageResult> minerUByPage = validateMinerUPageResults(
                expectedPageIndices.size(), minerUResults);
        PDFRenderer pdfRenderer = new PDFRenderer(document);
        List<ParseSegment> segments = new ArrayList<>();
        List<String> pageStates = new ArrayList<>(expectedPageIndices.size());
        int parsedPageCount = 0;
        int emptyConfirmedPageCount = 0;
        int fallbackPageCount = 0;

        for (int pageIndex : expectedPageIndices) {
            VdpPageResult result = normalizeSuccessfulPage(minerUByPage.get(pageIndex), pageIndex);
            boolean usedFallback = false;
            if (result == null || result.status() == VdpPageStatus.FAILED || result.status() == VdpPageStatus.DEGRADED) {
                result = parseMissingPageOnce(pdfRenderer, pageIndex, options);
                usedFallback = true;
                fallbackPageCount++;
            }
            if (result.status() == VdpPageStatus.SUCCESS && !StringUtils.hasText(result.markdown())) {
                result = emptyConfirmed(result, pageIndex);
            }
            if (result.status() != VdpPageStatus.SUCCESS && result.status() != VdpPageStatus.EMPTY_CONFIRMED) {
                throw new IllegalStateException("PDF page " + (pageIndex + 1) + " remained FAILED after page LLM compensation");
            }

            if (result.status() == VdpPageStatus.EMPTY_CONFIRMED) {
                emptyConfirmedPageCount++;
                pageStates.add("Page " + (pageIndex + 1) + "=EMPTY_CONFIRMED");
                continue;
            }

            String markdown = TextCleanupUtil.cleanup(result.markdown());
            if (!StringUtils.hasText(markdown)) {
                throw new IllegalStateException("PDF page " + (pageIndex + 1) + " produced blank PARSED content");
            }
            parsedPageCount++;
            pageStates.add("Page " + (pageIndex + 1) + "=PARSED");
            segments.add(toSegment(pageIndex, markdown, result, usedFallback));
        }

        int documentFallbackCount = fallbackPageCount;
        List<ParseSegment> segmentsWithDocumentFallbackCount = segments.stream()
                .map(segment -> withDocumentFallbackCount(segment, documentFallbackCount))
                .toList();
        return new Reconciliation(
                segmentsWithDocumentFallbackCount,
                parsedPageCount,
                emptyConfirmedPageCount,
                fallbackPageCount,
                List.copyOf(pageStates)
        );
    }

    private ParseSegment withDocumentFallbackCount(ParseSegment segment, int fallbackPageCount) {
        Map<String, Object> metadata = new LinkedHashMap<>(segment.metadata());
        metadata.put("pageLlmFallbackCount", fallbackPageCount);
        return new ParseSegment(
                segment.text(),
                segment.index(),
                segment.type(),
                segment.sourceLocator(),
                metadata
        );
    }

    private Map<Integer, VdpPageResult> validateMinerUPageResults(int pageCount,
                                                                  List<VdpPageResult> results) {
        Map<Integer, VdpPageResult> byPage = new LinkedHashMap<>();
        Set<Integer> duplicates = new LinkedHashSet<>();
        for (VdpPageResult result : results) {
            if (result == null) {
                throw new IllegalStateException("MinerU returned a null page result");
            }
            int pageIndex = result.pageIndex();
            if (pageIndex < 0 || pageIndex >= pageCount) {
                throw new IllegalStateException("MinerU returned out-of-range page index " + pageIndex);
            }
            if (byPage.putIfAbsent(pageIndex, result) != null) {
                duplicates.add(pageIndex);
            }
        }
        if (!duplicates.isEmpty()) {
            throw new IllegalStateException("MinerU returned duplicate page results: " + duplicates);
        }
        return byPage;
    }

    private VdpPageResult normalizeSuccessfulPage(VdpPageResult result, int pageIndex) {
        if (result == null) {
            return null;
        }
        if (result.status() == VdpPageStatus.SUCCESS && !StringUtils.hasText(result.markdown())) {
            return emptyConfirmed(result, pageIndex);
        }
        return new VdpPageResult(pageIndex, result.markdown(), result.status(), result.metadata());
    }

    private VdpPageResult parseMissingPageOnce(PDFRenderer pdfRenderer,
                                               int pageIndex,
                                               VdpOptions options) {
        if (pageLlm == null || !pageLlm.supportedModes().contains(VdpMode.PAGE_IMAGE)) {
            throw new IllegalStateException("Page LLM is unavailable for PDF page " + (pageIndex + 1));
        }
        try {
            PdfPageRenderer.RenderedPageImage image = pageRenderer.renderPageAsPng(pdfRenderer, pageIndex);
            try {
                VdpPageResult result = pageLlm.parsePage(
                        () -> new ByteArrayInputStream(image.bytes(), 0, image.length()),
                        "png",
                        options
                );
                if (result == null) {
                    throw new IllegalStateException("Page LLM returned no result for PDF page " + (pageIndex + 1));
                }
                if (result.status() == VdpPageStatus.SUCCESS && !StringUtils.hasText(result.markdown())) {
                    return emptyConfirmed(result, pageIndex);
                }
                if (result.status() != VdpPageStatus.SUCCESS && result.status() != VdpPageStatus.EMPTY_CONFIRMED) {
                    throw new IllegalStateException("Page LLM failed for PDF page " + (pageIndex + 1));
                }
                return new VdpPageResult(pageIndex, result.markdown(), result.status(), result.metadata());
            } finally {
                image.clear();
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Page LLM compensation failed for PDF page " + (pageIndex + 1)
                    + ": " + safeMessage(e), e);
        }
    }

    private VdpPageResult emptyConfirmed(VdpPageResult result, int pageIndex) {
        Map<String, Object> metadata = new LinkedHashMap<>(result == null ? Map.of() : result.metadata());
        metadata.put("emptyConfirmed", true);
        return new VdpPageResult(pageIndex, "", VdpPageStatus.EMPTY_CONFIRMED, metadata);
    }

    private ParseSegment toSegment(int pageIndex,
                                   String markdown,
                                   VdpPageResult result,
                                   boolean pageLlmFallback) {
        Map<String, Object> metadata = new LinkedHashMap<>(result.metadata());
        metadata.put("docType", "pdf");
        metadata.put("pageNumber", pageIndex + 1);
        metadata.put("pageState", "PARSED");
        metadata.put("vdpStatus", result.status().name());
        metadata.put("pageLlmFallback", pageLlmFallback);
        metadata.putIfAbsent("engineId", pageLlmFallback ? "vlm" : "mineru");
        metadata.putIfAbsent("contentOrigin", "VDP_TRANSCRIBED");
        metadata.put("contentFormat", "MARKDOWN");
        return new ParseSegment(
                markdown,
                pageIndex,
                SegmentType.PAGE,
                "Page " + (pageIndex + 1),
                metadata
        );
    }

    private VdpOptions buildVdpOptions(Map<String, Object> options) {
        Map<String, Object> extra = new LinkedHashMap<>();
        PipelineSource pipelineSource = resolvePipelineSource(options);
        extra.put("pipelineSource", pipelineSource);
        String sessionId = stringOption(options, "sessionId");
        if (StringUtils.hasText(sessionId)) {
            extra.put("sessionId", sessionId.trim());
        }
        return new VdpOptions(
                booleanOption(options, "recognizeFormulas"),
                stringOption(options, "languageHint"),
                extra
        );
    }

    private PipelineSource resolvePipelineSource(Map<String, Object> options) {
        Object value = options == null ? null : options.get("pipelineSource");
        return value instanceof PipelineSource source ? source : PipelineSource.KNOWLEDGE;
    }

    private boolean booleanOption(Map<String, Object> options, String key) {
        Object value = options == null ? null : options.get(key);
        return value instanceof Boolean bool && bool;
    }

    private String stringOption(Map<String, Object> options, String key) {
        Object value = options == null ? null : options.get(key);
        return value == null ? null : value.toString();
    }

    private long resolveFileSizeBytes(Map<String, Object> options) {
        Object value = options == null ? null : options.get("fileSizeBytes");
        return value instanceof Number number ? Math.max(0L, number.longValue()) : 0L;
    }

    private ParseResult emptyResult() {
        return ParseResult.builder()
                .segments(List.of())
                .parserType(ParserType.PDFBOX.getType())
                .build();
    }

    private ParseResult oversizedFileResult() {
        return ParseResult.builder()
                .segments(List.of())
                .parserType(ParserType.PDFBOX.getType())
                .qualityLevel(QualityLevel.REJECTED)
                .warnings(List.of("File exceeds 30MB limit"))
                .build();
    }

    @Override
    public boolean supports(DetectedFileType type) {
        return type != null && !type.rejected() && type.isPdf();
    }

    private String safeMessage(Throwable throwable) {
        return throwable.getMessage() == null ? throwable.getClass().getSimpleName() : throwable.getMessage();
    }

    private record Reconciliation(List<ParseSegment> segments,
                                  int parsedPageCount,
                                  int emptyConfirmedPageCount,
                                  int fallbackPageCount,
                                  List<String> pageStates) {
    }

    private static final class FileSizeLimitExceededException extends IOException {
        private FileSizeLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class SizeLimitedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long observedBytes;

        private SizeLimitedInputStream(InputStream inputStream, long maxBytes) {
            super(inputStream);
            this.maxBytes = Math.max(1L, maxBytes);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                recordBytes(1);
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = super.read(bytes, offset, length);
            if (read > 0) {
                recordBytes(read);
            }
            return read;
        }

        private void recordBytes(int bytesRead) throws FileSizeLimitExceededException {
            observedBytes += bytesRead;
            if (observedBytes > maxBytes) {
                throw new FileSizeLimitExceededException("PDF exceeds " + maxBytes + " bytes");
            }
        }
    }
}
