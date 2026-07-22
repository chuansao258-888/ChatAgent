package com.yulong.chatagent.rag.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PdfDocumentParserTest {

    @Test
    void shouldSubmitEveryPageToMineruOnceAndNeverUseNativeText() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(
                parsed(0, "MinerU page one"),
                parsed(1, "MinerU page two")
        ));
        RecordingPageEngine pageLlm = page(parsed(0, "unused"));
        PdfDocumentParser parser = parser(minerU, pageLlm);

        ParseResult result = parser.parse(createPdf("native secret one", "native secret two"),
                "application/pdf", Map.of("pipelineSource", PipelineSource.KNOWLEDGE));

        assertThat(minerU.calls()).isEqualTo(1);
        assertThat(minerU.requestedPages()).containsExactly(0, 1);
        assertThat(pageLlm.calls()).isZero();
        assertThat(result.getExtractionMode()).isEqualTo("MINERU_FULL_DOCUMENT");
        assertThat(result.getSegments()).extracting(ParseSegment::text)
                .containsExactly("MinerU page one", "MinerU page two")
                .allSatisfy(text -> assertThat(text).doesNotContain("native secret"));
        assertThat(result.getSegments()).extracting(ParseSegment::sourceLocator)
                .containsExactly("Page 1", "Page 2");
        assertThat(result.getSegments().get(0).metadata())
                .containsEntry("pageNumber", 1)
                .containsEntry("pageState", "PARSED")
                .containsEntry("pageLlmFallback", false)
                .containsEntry("pageLlmFallbackCount", 0)
                .containsEntry("engineId", "mineru");
        assertThat(result.getSegments())
                .allSatisfy(segment -> assertThat(segment.metadata())
                        .containsEntry("pageLlmFallbackCount", 0));
    }

    @Test
    void shouldCallPageLlmOnceOnlyForMineruOmittedPage() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(parsed(0, "MinerU page one")));
        RecordingPageEngine pageLlm = page(parsed(0, "Page LLM page two"));
        PdfDocumentParser parser = parser(minerU, pageLlm);

        ParseResult result = parser.parse(createPdf("page one", "page two"), "application/pdf", Map.of());

        assertThat(minerU.calls()).isEqualTo(1);
        assertThat(pageLlm.calls()).isEqualTo(1);
        assertThat(result.getExtractionMode()).isEqualTo("MINERU_WITH_PAGE_LLM");
        assertThat(result.getSegments()).extracting(ParseSegment::text)
                .containsExactly("MinerU page one", "Page LLM page two");
        assertThat(result.getSegments().get(1).metadata())
                .containsEntry("pageLlmFallback", true)
                .containsEntry("pageLlmFallbackCount", 1)
                .containsEntry("engineId", "page-llm");
        assertThat(result.getSegments())
                .allSatisfy(segment -> assertThat(segment.metadata())
                        .containsEntry("pageLlmFallbackCount", 1));
        assertThat(result.getDiagnostics()).containsEntry("pageLlmFallbackCount", 1);
    }

    @Test
    void shouldCallPageLlmOnceOnlyForMineruFailedPage() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(
                parsed(0, "MinerU page one"),
                failed(1, "explicit MinerU page failure")
        ));
        RecordingPageEngine pageLlm = page(parsed(0, "Recovered page two"));

        ParseResult result = parser(minerU, pageLlm)
                .parse(createPdf("page one", "page two"), "application/pdf", Map.of());

        assertThat(pageLlm.calls()).isEqualTo(1);
        assertThat(result.getSegments().get(1).text()).isEqualTo("Recovered page two");
    }

    @Test
    void shouldPreserveMineruExplicitBlankWithoutCallingPageLlm() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(
                empty(0),
                parsed(1, "MinerU page two")
        ));
        RecordingPageEngine pageLlm = page(parsed(0, "must not run"));

        ParseResult result = parser(minerU, pageLlm)
                .parse(createPdf("blank source", "page two"), "application/pdf", Map.of());

        assertThat(pageLlm.calls()).isZero();
        assertThat(result.getSegments()).singleElement()
                .satisfies(segment -> {
                    assertThat(segment.sourceLocator()).isEqualTo("Page 2");
                    assertThat(segment.text()).isEqualTo("MinerU page two");
                });
        assertThat(result.getDiagnostics())
                .containsEntry("emptyConfirmedPageCount", 1)
                .containsEntry("failedPageCount", 0);
        assertThat(result.getDiagnostics().get("pageStates").toString())
                .contains("Page 1=EMPTY_CONFIRMED", "Page 2=PARSED");
    }

    @Test
    void shouldTreatValidBlankPageLlmResponseAsEmptyConfirmed() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(failed(0, "missing")));
        RecordingPageEngine pageLlm = page(new VdpPageResult(
                0, "", VdpPageStatus.SUCCESS, Map.of("engineId", "page-llm")));

        ParseResult result = parser(minerU, pageLlm)
                .parse(createPdf("blank"), "application/pdf", Map.of());

        assertThat(pageLlm.calls()).isEqualTo(1);
        assertThat(result.getSegments()).isEmpty();
        assertThat(result.getDiagnostics()).containsEntry("emptyConfirmedPageCount", 1);
    }

    @Test
    void shouldPersistFallbackCountWhenCompensatedPageIsEmptyButAnotherPageHasText() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(
                parsed(0, "MinerU page one"),
                failed(1, "missing")
        ));
        RecordingPageEngine pageLlm = page(new VdpPageResult(
                0, "", VdpPageStatus.SUCCESS, Map.of("engineId", "page-llm")));

        ParseResult result = parser(minerU, pageLlm)
                .parse(createPdf("page one", "blank page two"), "application/pdf", Map.of());

        assertThat(pageLlm.calls()).isEqualTo(1);
        assertThat(result.getSegments()).singleElement().satisfies(segment -> {
            assertThat(segment.text()).isEqualTo("MinerU page one");
            assertThat(segment.metadata()).containsEntry("pageLlmFallbackCount", 1);
        });
        assertThat(result.getDiagnostics())
                .containsEntry("emptyConfirmedPageCount", 1)
                .containsEntry("pageLlmFallbackCount", 1);
    }

    @Test
    void shouldFailWholeAttemptWithoutPageFanOutWhenMineruFailsGlobally() throws Exception {
        RecordingBatchEngine minerU = failingBatch(new IllegalStateException("provider unavailable"));
        RecordingPageEngine pageLlm = page(parsed(0, "must not run"));

        assertThatThrownBy(() -> parser(minerU, pageLlm)
                .parse(createPdf("one", "two"), "application/pdf", Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MinerU full-document parsing failed");
        assertThat(minerU.calls()).isEqualTo(1);
        assertThat(pageLlm.calls()).isZero();
    }

    @Test
    void shouldTreatEmptyMineruDocumentResponseAsGlobalFailureWithoutFanOut() throws Exception {
        RecordingBatchEngine minerU = batch(List.of());
        RecordingPageEngine pageLlm = page(parsed(0, "must not run"));

        assertThatThrownBy(() -> parser(minerU, pageLlm)
                .parse(createPdf("one"), "application/pdf", Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no page-level results");
        assertThat(pageLlm.calls()).isZero();
    }

    @Test
    void shouldFailWholeAttemptWhenPageLlmCompensationFails() throws Exception {
        RecordingBatchEngine minerU = batch(List.of(failed(0, "missing")));
        RecordingPageEngine pageLlm = page(failed(0, "provider failure"));

        assertThatThrownBy(() -> parser(minerU, pageLlm)
                .parse(createPdf("one"), "application/pdf", Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Page LLM failed for PDF page 1");
        assertThat(minerU.calls()).isEqualTo(1);
        assertThat(pageLlm.calls()).isEqualTo(1);
    }

    @Test
    void shouldRejectDuplicateOrOutOfRangeMineruPagesWithoutFanOut() throws Exception {
        RecordingPageEngine pageLlm = page(parsed(0, "must not run"));
        byte[] pdf = createPdf("one", "two");

        assertThatThrownBy(() -> parser(batch(List.of(parsed(0, "a"), parsed(0, "b"))), pageLlm)
                .parse(pdf, "application/pdf", Map.of()))
                .hasMessageContaining("duplicate page results");
        assertThatThrownBy(() -> parser(batch(List.of(parsed(0, "a"), parsed(2, "c"))), pageLlm)
                .parse(pdf, "application/pdf", Map.of()))
                .hasMessageContaining("out-of-range page index");
        assertThat(pageLlm.calls()).isZero();
    }

    @Test
    void shouldRejectOversizedPdfStreamBeforeMineruSubmission() {
        RecordingBatchEngine minerU = batch(List.of(parsed(0, "unused")));
        PdfDocumentParser parser = parser(minerU, page(parsed(0, "unused")));

        ParseResult result = parser.parse(
                () -> new FixedLengthInputStream((31L * 1024L * 1024L) + 1L),
                "application/pdf",
                Map.of()
        );

        assertThat(result.getQualityLevel()).isEqualTo(QualityLevel.REJECTED);
        assertThat(result.getWarnings()).contains("File exceeds 30MB limit");
        assertThat(minerU.calls()).isZero();
    }

    @Test
    void shouldSupportOnlyAcceptedPdfType() {
        PdfDocumentParser parser = parser(batch(List.of(parsed(0, "ok"))), page(parsed(0, "ok")));

        assertThat(parser.supports(DetectedFileType.accepted("pdf", "application/pdf"))).isTrue();
        assertThat(parser.supports(DetectedFileType.accepted("txt", "text/plain"))).isFalse();
        assertThat(parser.supports(DetectedFileType.rejected("pdf", "application/pdf", "bad"))).isFalse();
    }

    private PdfDocumentParser parser(VdpEngine minerU, VdpEngine pageLlm) {
        return new PdfDocumentParser(minerU, pageLlm, 5_000L, 96f);
    }

    private static RecordingBatchEngine batch(List<VdpPageResult> results) {
        return new RecordingBatchEngine(results, null);
    }

    private static RecordingBatchEngine failingBatch(RuntimeException failure) {
        return new RecordingBatchEngine(List.of(), failure);
    }

    private static RecordingPageEngine page(VdpPageResult result) {
        return new RecordingPageEngine(result);
    }

    private static VdpPageResult parsed(int pageIndex, String markdown) {
        return new VdpPageResult(pageIndex, markdown, VdpPageStatus.SUCCESS,
                Map.of("engineId", "mineru", "contentOrigin", "VDP_TRANSCRIBED"));
    }

    private static VdpPageResult empty(int pageIndex) {
        return new VdpPageResult(pageIndex, "", VdpPageStatus.EMPTY_CONFIRMED,
                Map.of("engineId", "mineru", "emptyConfirmed", true));
    }

    private static VdpPageResult failed(int pageIndex, String reason) {
        return new VdpPageResult(pageIndex, "", VdpPageStatus.FAILED,
                Map.of("engineId", "mineru", "reason", reason));
    }

    private static byte[] createPdf(String... pageTexts) throws IOException {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            for (String text : pageTexts) {
                PDPage page = new PDPage();
                document.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(72, 720);
                    content.showText(text);
                    content.endText();
                }
            }
            document.save(output);
            return output.toByteArray();
        }
    }

    private static final class RecordingBatchEngine implements VdpEngine {
        private final List<VdpPageResult> results;
        private final RuntimeException failure;
        private final AtomicInteger calls = new AtomicInteger();
        private List<Integer> requestedPages = List.of();

        private RecordingBatchEngine(List<VdpPageResult> results, RuntimeException failure) {
            this.results = results;
            this.failure = failure;
        }

        @Override
        public List<VdpPageResult> parsePages(Supplier<InputStream> pdfStream,
                                              List<Integer> pageIndices,
                                              VdpOptions options) {
            calls.incrementAndGet();
            requestedPages = List.copyOf(pageIndices);
            if (failure != null) {
                throw failure;
            }
            return results;
        }

        @Override
        public CompletableFuture<List<VdpPageResult>> parsePagesAsync(Supplier<InputStream> pdfStream,
                                                                      List<Integer> pageIndices,
                                                                      VdpOptions options,
                                                                      java.util.concurrent.Executor executor) {
            try {
                return CompletableFuture.completedFuture(parsePages(pdfStream, pageIndices, options));
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override
        public String engineId() {
            return "mineru";
        }

        @Override
        public EnumSet<VdpMode> supportedModes() {
            return EnumSet.of(VdpMode.PDF_PAGE_BATCH);
        }

        int calls() {
            return calls.get();
        }

        List<Integer> requestedPages() {
            return requestedPages;
        }
    }

    private static final class RecordingPageEngine implements VdpEngine {
        private final VdpPageResult result;
        private final AtomicInteger calls = new AtomicInteger();

        private RecordingPageEngine(VdpPageResult result) {
            this.result = result;
        }

        @Override
        public VdpPageResult parsePage(Supplier<InputStream> imageStream,
                                       String imageFormat,
                                       VdpOptions options) {
            calls.incrementAndGet();
            try (InputStream input = imageStream.get()) {
                assertThat(input.readAllBytes()).isNotEmpty();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            Map<String, Object> metadata = new java.util.LinkedHashMap<>(result.metadata());
            metadata.put("engineId", "page-llm");
            return new VdpPageResult(result.pageIndex(), result.markdown(), result.status(), metadata);
        }

        @Override
        public String engineId() {
            return "page-llm";
        }

        @Override
        public EnumSet<VdpMode> supportedModes() {
            return EnumSet.of(VdpMode.PAGE_IMAGE);
        }

        int calls() {
            return calls.get();
        }

    }

    private static final class FixedLengthInputStream extends InputStream {
        private long remaining;

        private FixedLengthInputStream(long remaining) {
            this.remaining = remaining;
        }

        @Override
        public int read() {
            if (remaining <= 0) {
                return -1;
            }
            remaining--;
            return 0;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            if (remaining <= 0) {
                return -1;
            }
            int count = (int) Math.min(remaining, length);
            java.util.Arrays.fill(bytes, offset, offset + count, (byte) 0);
            remaining -= count;
            return count;
        }
    }
}
