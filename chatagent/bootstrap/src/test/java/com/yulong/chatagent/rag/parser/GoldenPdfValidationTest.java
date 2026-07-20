package com.yulong.chatagent.rag.parser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Golden PDF completeness contracts for born-digital, scanned and mixed fixtures. */
@Tag("golden")
class GoldenPdfValidationTest {

    @Test
    void shouldUseFullDocumentMineruForBornDigitalScannedAndMixedFixtures() throws Exception {
        for (String relativePath : List.of(
                "headings/heading-01.pdf",
                "scanned/scanned-01.pdf",
                "mixed/mixed-01.pdf")) {
            AtomicInteger mineruCalls = new AtomicInteger();
            VdpEngine minerU = batchEngine((stream, pages) -> {
                mineruCalls.incrementAndGet();
                return pages.stream()
                        .map(page -> parsed(page, "MinerU golden page " + (page + 1)))
                        .toList();
            });
            VdpEngine pageLlm = failingPageEngine(new AssertionError("complete MinerU response must not fan out"));
            byte[] pdf = Files.readAllBytes(resolveGoldenRoot().resolve(relativePath));

            ParseResult result = new PdfDocumentParser(minerU, pageLlm, 10_000L, 96f)
                    .parse(pdf, "application/pdf", Map.of());

            assertThat(mineruCalls.get()).as(relativePath).isEqualTo(1);
            assertThat(result.getExtractionMode()).as(relativePath).isEqualTo("MINERU_FULL_DOCUMENT");
            assertThat(result.getSegments()).as(relativePath).isNotEmpty();
            assertThat(result.getSegments()).allSatisfy(segment -> {
                assertThat(segment.sourceLocator()).startsWith("Page ");
                assertThat(segment.text()).startsWith("MinerU golden page ");
            });
        }
    }

    @Test
    void shouldReconcileExplicitBlankAndOneMissingGoldenPage() throws Exception {
        AtomicInteger pageCalls = new AtomicInteger();
        VdpEngine minerU = batchEngine((stream, pages) -> {
            List<VdpPageResult> results = new ArrayList<>();
            for (int page : pages) {
                if (page == 0) {
                    results.add(new VdpPageResult(page, "", VdpPageStatus.EMPTY_CONFIRMED,
                            Map.of("engineId", "mineru", "emptyConfirmed", true)));
                } else if (page != 1) {
                    results.add(parsed(page, "MinerU golden page " + (page + 1)));
                }
            }
            return results;
        });
        VdpEngine pageLlm = pageEngine(() -> {
            pageCalls.incrementAndGet();
            return new VdpPageResult(0, "Recovered missing golden page", VdpPageStatus.SUCCESS,
                    Map.of("engineId", "page-llm"));
        });
        byte[] pdf = Files.readAllBytes(resolveGoldenRoot().resolve("scanned/scanned-03.pdf"));

        ParseResult result = new PdfDocumentParser(minerU, pageLlm, 10_000L, 96f)
                .parse(pdf, "application/pdf", Map.of());

        assertThat(pageCalls.get()).isEqualTo(1);
        assertThat(result.getExtractionMode()).isEqualTo("MINERU_WITH_PAGE_LLM");
        assertThat(result.getDiagnostics()).containsEntry("emptyConfirmedPageCount", 1);
        assertThat(result.getSegments()).anySatisfy(segment ->
                assertThat(segment.text()).isEqualTo("Recovered missing golden page"));
    }

    @Test
    void shouldFailGoldenDocumentWhenMineruOrPageFallbackFails() throws Exception {
        byte[] pdf = Files.readAllBytes(resolveGoldenRoot().resolve("scanned/scanned-01.pdf"));
        AtomicInteger pageCalls = new AtomicInteger();

        assertThatThrownBy(() -> new PdfDocumentParser(
                batchEngine((stream, pages) -> { throw new IllegalStateException("global MinerU failure"); }),
                pageEngine(() -> { pageCalls.incrementAndGet(); return parsed(0, "must not run"); }),
                10_000L,
                96f
        ).parse(pdf, "application/pdf", Map.of()))
                .hasMessageContaining("MinerU full-document parsing failed");
        assertThat(pageCalls.get()).isZero();

        assertThatThrownBy(() -> new PdfDocumentParser(
                batchEngine((stream, pages) -> List.of(new VdpPageResult(
                        0, "", VdpPageStatus.FAILED, Map.of("engineId", "mineru")))),
                pageEngine(() -> new VdpPageResult(
                        0, "", VdpPageStatus.FAILED, Map.of("engineId", "page-llm"))),
                10_000L,
                96f
        ).parse(pdf, "application/pdf", Map.of()))
                .hasMessageContaining("Page LLM failed");
    }

    private static VdpEngine batchEngine(BatchBehavior behavior) {
        return new VdpEngine() {
            @Override
            public List<VdpPageResult> parsePages(Supplier<InputStream> pdfStream,
                                                  List<Integer> pageIndices,
                                                  VdpOptions options) {
                return behavior.parse(pdfStream, pageIndices);
            }

            @Override
            public String engineId() {
                return "mineru";
            }

            @Override
            public EnumSet<VdpMode> supportedModes() {
                return EnumSet.of(VdpMode.PDF_PAGE_BATCH);
            }
        };
    }

    private static VdpEngine pageEngine(Supplier<VdpPageResult> behavior) {
        return new VdpEngine() {
            @Override
            public VdpPageResult parsePage(Supplier<InputStream> imageStream,
                                           String imageFormat,
                                           VdpOptions options) {
                return behavior.get();
            }

            @Override
            public String engineId() {
                return "page-llm";
            }

            @Override
            public EnumSet<VdpMode> supportedModes() {
                return EnumSet.of(VdpMode.PAGE_IMAGE);
            }
        };
    }

    private static VdpEngine failingPageEngine(AssertionError failure) {
        return new VdpEngine() {
            @Override
            public VdpPageResult parsePage(Supplier<InputStream> imageStream,
                                           String imageFormat,
                                           VdpOptions options) {
                throw failure;
            }

            @Override
            public EnumSet<VdpMode> supportedModes() {
                return EnumSet.of(VdpMode.PAGE_IMAGE);
            }
        };
    }

    private static VdpPageResult parsed(int pageIndex, String markdown) {
        return new VdpPageResult(pageIndex, markdown, VdpPageStatus.SUCCESS,
                Map.of("engineId", "mineru", "contentOrigin", "VDP_TRANSCRIBED"));
    }

    private static Path resolveGoldenRoot() {
        try {
            return Path.of(GoldenPdfValidationTest.class.getClassLoader().getResource("golden-pdfs").toURI());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot locate golden-pdfs", e);
        }
    }

    @FunctionalInterface
    private interface BatchBehavior {
        List<VdpPageResult> parse(Supplier<InputStream> stream, List<Integer> pageIndices);
    }
}
