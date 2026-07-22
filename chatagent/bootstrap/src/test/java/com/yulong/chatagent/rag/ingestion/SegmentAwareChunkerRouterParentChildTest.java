package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.ParseSegment;
import com.yulong.chatagent.rag.parser.SegmentType;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression coverage for the phased Parent/Child formation algorithm in plan §13.6.
 * Unsupported segment origins must not be silently flattened; accepted slide, image and
 * table formats delegate to their explicit format chunker.
 */
class SegmentAwareChunkerRouterParentChildTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private SegmentAwareChunkerRouter routerWithSmallWindow() {
        PlainTextChunker plainTextChunker = new PlainTextChunker(objectMapper);
        ReflectionTestUtils.setField(plainTextChunker, "targetChars", 40);
        ReflectionTestUtils.setField(plainTextChunker, "maxChars", 60);
        ReflectionTestUtils.setField(plainTextChunker, "minChars", 1);
        ReflectionTestUtils.setField(plainTextChunker, "overlapChars", 0);

        StructureAwareMarkdownChunker markdownChunker = new StructureAwareMarkdownChunker(objectMapper);
        ReflectionTestUtils.setField(markdownChunker, "targetChars", 40);
        ReflectionTestUtils.setField(markdownChunker, "maxChars", 60);
        ReflectionTestUtils.setField(markdownChunker, "minChars", 1);
        ReflectionTestUtils.setField(markdownChunker, "overlapChars", 0);

        TableAwareChunker tableChunker = new TableAwareChunker(objectMapper);
        ReflectionTestUtils.setField(tableChunker, "maxRowsPerChunk", 50);
        ReflectionTestUtils.setField(tableChunker, "maxChars", 3000);

        SegmentAwareChunkerRouter router = new SegmentAwareChunkerRouter(
                markdownChunker, plainTextChunker, tableChunker, objectMapper);
        ReflectionTestUtils.setField(router, "pageTargetChars", 120);
        ReflectionTestUtils.setField(router, "pageMaxChars", 160);
        ReflectionTestUtils.setField(router, "documentWindowMaxChars", 120);
        return router;
    }

    @Test
    void shouldFormParentAndChildrenForTxtFullSegmentWithChildScopedLocator() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        String text = "First paragraph that is long enough to stand on its own.\n\n"
                + "Second paragraph that also carries enough text to chunk separately.";

        List<ParentChildChunkDraft> drafts = router.chunkParentChild(
                "rev-1",
                RagSourceType.KNOWLEDGE_BASE,
                "kb-1",
                "doc-1",
                List.of(new ParseSegment(text, 0, SegmentType.FULL, "Text", Map.of()))
        );

        assertThat(drafts).isNotEmpty();
        // Every Child must repeat its raw Parent content, carry deterministic identities
        // and a Child-scoped locator derived from the Parent locator.
        for (ParentChildChunkDraft draft : drafts) {
            assertThatCode(() -> java.util.UUID.fromString(draft.childId())).doesNotThrowAnyException();
            assertThat(draft.parentId()).hasSize(64);
            assertThat(draft.rawParentContent()).isNotBlank();
            assertThat(draft.rawChildContent()).isNotBlank();
            assertThat(draft.sourceLocator()).startsWith("Text > block ");
            assertThat(draft.contextPrefix()).isNull();
        }
        // Child ordinals are globally unique and increasing.
        for (int i = 0; i < drafts.size(); i++) {
            assertThat(drafts.get(i).childOrdinal()).isEqualTo(i);
        }
    }

    @Test
    void shouldProduceByteIdenticalBoundariesOnReplayOfSameRevision() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        String text = "Repeatable paragraph one.\n\nRepeatable paragraph two with extra words.";

        List<ParentChildChunkDraft> first = router.chunkParentChild(
                "rev-1", RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1",
                List.of(new ParseSegment(text, 0, SegmentType.FULL, "Text", Map.of())));
        List<ParentChildChunkDraft> second = router.chunkParentChild(
                "rev-1", RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1",
                List.of(new ParseSegment(text, 0, SegmentType.FULL, "Text", Map.of())));

        assertThat(second.size()).isEqualTo(first.size());
        for (int i = 0; i < first.size(); i++) {
            assertThat(second.get(i).childId()).isEqualTo(first.get(i).childId());
            assertThat(second.get(i).parentId()).isEqualTo(first.get(i).parentId());
            assertThat(second.get(i).rawChildContent()).isEqualTo(first.get(i).rawChildContent());
            assertThat(second.get(i).rawParentContent()).isEqualTo(first.get(i).rawParentContent());
            assertThat(second.get(i).sourceLocator()).isEqualTo(first.get(i).sourceLocator());
        }
    }

    @Test
    void shouldUseMarkdownHeadingSectionsAsParentsBeforeApplyingWindowBound() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        String markdown = """
                # Alpha

                Alpha policy details stay with the Alpha heading.

                # Beta

                Beta policy details stay with the Beta heading.
                """;

        List<ParentChildChunkDraft> drafts = router.chunkParentChild(
                "rev-1", RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1",
                List.of(new ParseSegment(
                        markdown,
                        0,
                        SegmentType.FULL,
                        "Markdown document",
                        Map.of("contentFormat", "MARKDOWN"))));

        assertThat(drafts).isNotEmpty();
        assertThat(drafts.stream().map(ParentChildChunkDraft::parentId).distinct()).hasSize(2);
        assertThat(drafts).allSatisfy(draft -> {
            assertThat(draft.rawParentContent()).contains(draft.rawChildContent().trim());
            assertThat(draft.sourceLocator()).matches("(Alpha|Beta) > block 1");
        });
        assertThat(drafts.stream().filter(draft -> draft.sourceLocator().startsWith("Alpha")))
                .allSatisfy(draft -> assertThat(draft.rawParentContent())
                        .contains("# Alpha")
                        .doesNotContain("# Beta"));
        assertThat(drafts.stream().filter(draft -> draft.sourceLocator().startsWith("Beta")))
                .allSatisfy(draft -> assertThat(draft.rawParentContent())
                        .contains("# Beta")
                        .doesNotContain("# Alpha"));
    }

    @Test
    void shouldRejectNonFullSegmentTypesAsOutOfPhaseScope() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        List<ParseSegment> pageSegments = List.of(
                new ParseSegment("page text", 0, SegmentType.PAGE, Map.of("pageNumber", 1)));

        assertThatThrownBy(() -> router.chunkParentChild(
                "rev-1", RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", pageSegments))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("unsupported for the supplied parser provenance");
    }

    @Test
    void shouldFormOrderedPdfPageParentsWithPageScopedChildLocators() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        List<ParseSegment> pages = List.of(
                new ParseSegment(
                        "# Overview\n\nFirst PDF page evidence.", 0, SegmentType.PAGE, "Page 1",
                        Map.of(
                                "docType", "pdf",
                                "contentFormat", "MARKDOWN",
                                 "engineId", "mineru",
                                 "pageState", "PARSED",
                                 "vdpStatus", "SUCCESS",
                                 "pageLlmFallback", false,
                                 "pageLlmFallbackCount", 0)),
                new ParseSegment(
                        "# Details\n\nSecond PDF page evidence.", 1, SegmentType.PAGE, "Page 2",
                        Map.of(
                                "docType", "pdf",
                                "contentFormat", "MARKDOWN",
                                 "engineId", "mineru",
                                 "pageState", "PARSED",
                                 "vdpStatus", "SUCCESS",
                                 "pageLlmFallback", false,
                                 "pageLlmFallbackCount", 0))
        );

        List<ParentChildChunkDraft> drafts = router.chunkParentChild(
                "rev-pdf", RagSourceType.KNOWLEDGE_BASE, "kb-1", "pdf-1", pages);

        assertThat(drafts).hasSize(2);
        assertThat(drafts)
                .allSatisfy(draft -> assertThat(draft.metadata())
                        .contains("\"engineId\":\"mineru\"")
                         .contains("\"pageState\":\"PARSED\"")
                         .contains("\"vdpStatus\":\"SUCCESS\"")
                         .contains("\"pageLlmFallback\":false")
                         .contains("\"pageLlmFallbackCount\":0"));
        assertThat(drafts).extracting(ParentChildChunkDraft::parentOrdinal).containsExactly(0, 1);
        assertThat(drafts).extracting(ParentChildChunkDraft::childOrdinal).containsExactly(0, 1);
        assertThat(drafts).extracting(ParentChildChunkDraft::sourceLocator)
                .containsExactly("Page 1 > Overview > block 1", "Page 2 > Details > block 1");
        assertThat(drafts).allSatisfy(draft ->
                assertThat(draft.rawParentContent()).contains(draft.rawChildContent().trim()));
    }

    @Test
    void shouldDelegateSpreadsheetTableToSharedTableParentChildChunker() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        ParseSegment table = new ParseSegment(
                "| Name | Value |\n| --- | --- |\n| A | 10 |\n| B | 20 |",
                0,
                SegmentType.TABLE,
                "Sales!A1:B3",
                Map.of(
                        "docType", "spreadsheet",
                        "sourceFormat", "xlsx",
                        "sheetName", "Sales",
                        "rowStart", 1,
                        "rowEnd", 3,
                        "columnStart", 1,
                        "columnEnd", 2,
                        "headerRowStart", 1,
                        "headerRowEnd", 1));

        List<ParentChildChunkDraft> drafts = router.chunkParentChild(
                "rev-1", RagSourceType.SESSION_FILE, "session-1", "file-1", List.of(table));

        assertThat(drafts).singleElement().satisfies(draft -> {
            assertThat(draft.rawParentContent()).isEqualTo(table.text());
            assertThat(draft.rawChildContent()).isEqualTo(table.text());
            assertThat(draft.sourceLocator()).isEqualTo("Sales!A2:B3 (header A1:B1)");
        });
    }

    @Test
    void shouldReturnEmptyForBlankSegment() {
        SegmentAwareChunkerRouter router = routerWithSmallWindow();
        List<ParentChildChunkDraft> drafts = router.chunkParentChild(
                "rev-1", RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1",
                List.of(new ParseSegment("", 0, SegmentType.FULL, "Text", Map.of())));
        assertThat(drafts).isEmpty();
    }
}
