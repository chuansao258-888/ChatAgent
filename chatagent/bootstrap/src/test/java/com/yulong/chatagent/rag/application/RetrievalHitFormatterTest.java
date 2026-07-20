package com.yulong.chatagent.rag.application;

import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.agent.runtime.contract.RetrievalSource;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import com.yulong.chatagent.rag.model.RetrievalHit;
import com.yulong.chatagent.rag.model.RagSourceType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetrievalHitFormatterTest {

    private final RetrievalHitFormatter formatter = new RetrievalHitFormatter(TestPromptLoader.create());

    @Test
    void shouldRenderStructuredPromptSections() {
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(
                        RagSourceType.SESSION_FILE,
                        "file-1",
                        "file-1",
                        "Employee Handbook.pdf",
                        2,
                        "chunk[2]",
                        "Employees can claim travel expenses within 30 days.",
                        "Travel reimbursement policy",
                        0.92d,
                        "reranker",
                        false
                )
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.promptText()).contains("numbered evidence snippets when answering");
        assertThat(rendered.promptText())
                .contains("directly matches the latest user's topic, entity")
                .contains("Ignore unrelated snippets")
                .contains("this handoff")
                .contains("conversation's project/object as a constraint")
                .contains("other source belongs to the current handoff")
                .contains("Do not quote fields from that other source");
        assertThat(rendered.promptText()).contains("[1] Source: Employee Handbook.pdf [SESSION_FILE] chunk 2");
        assertThat(rendered.promptText()).contains("Section: chunk[2]");
        assertThat(rendered.promptText()).doesNotContain("Chunk Context", "Travel reimbursement policy");
        assertThat(rendered.promptText()).contains("Matched Passage:\nEmployees can claim travel expenses within 30 days.");
        assertThat(rendered.citations()).hasSize(1);
        assertThat(rendered.citations().get(0).documentName()).isEqualTo("Employee Handbook.pdf");
        assertThat(rendered.citations().get(0).chunkIndex()).isEqualTo(2);
        assertThat(rendered.citations().get(0).scoreType()).isEqualTo("reranker");
        assertThat(rendered.citations().get(0).isFallback()).isFalse();
    }

    @Test
    void shouldRenderFallbackWhenNoHits() {
        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(List.of());

        assertThat(rendered.promptText()).isEqualTo("No relevant attached session-file content found.");
        assertThat(rendered.citations()).isEmpty();
    }

    @Test
    void shouldKeepCitationOrderingAlignedWithPromptNumbers() {
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "Doc A", 1, "A", "Alpha", null, 0.91d, "reranker", false),
                new RetrievalHit(RagSourceType.SESSION_FILE, "file-1", "doc-2", "Doc B", 3, "B", "Beta", null, 0.87d, "reranker", false)
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.promptText()).contains("[1] Source: Doc A [KNOWLEDGE_BASE] chunk 1");
        assertThat(rendered.promptText()).contains("[2] Source: Doc B [SESSION_FILE] chunk 3");
        assertThat(rendered.citations()).extracting(citation -> citation.documentId())
                .containsExactly("doc-1", "doc-2");
    }

    @Test
    void shouldContinueCitationNumbersForLaterRetrievalBatch() {
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-4", "Doc D", 0, "D", "Delta", null, 0.8d, "reranker", false),
                new RetrievalHit(RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-5", "Doc E", 0, "E", "Echo", null, 0.7d, "reranker", false)
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits, 4);

        assertThat(rendered.promptText()).contains("[4] Source: Doc D [KNOWLEDGE_BASE] chunk 0");
        assertThat(rendered.promptText()).contains("[5] Source: Doc E [KNOWLEDGE_BASE] chunk 0");
        assertThat(rendered.citations()).extracting(citation -> citation.documentId())
                .containsExactly("doc-4", "doc-5");
    }

    @Test
    void shouldClearCitationsWhenEveryHitIsFilteredOut() {
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "Doc A", 1, "A", "Filtered evidence", null, null, "filtered", false)
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.promptText()).isEqualTo("No relevant attached session-file content found.");
        assertThat(rendered.citations()).isEmpty();
    }

    @Test
    void shouldDropFilteredMetadataAndRenumberVisibleEvidenceContiguously() {
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "Doc A", 1, "A", "Filtered evidence", null, null, "filtered", false),
                new RetrievalHit(RagSourceType.SESSION_FILE, "file-1", "doc-2", "Doc B", 3, "B", "Trusted evidence", null, 0.87d, "reranker", false)
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.promptText()).doesNotContain("Filtered evidence");
        assertThat(rendered.promptText()).contains("[1] Source: Doc B [SESSION_FILE] chunk 3");
        assertThat(rendered.promptText()).doesNotContain("[2] Source:");
        assertThat(rendered.promptText()).contains("Trusted evidence");
        assertThat(rendered.citations()).hasSize(1);
        assertThat(rendered.citations()).extracting(citation -> citation.scoreType())
                .containsExactly("reranker");
        assertThat(rendered.citations()).extracting(citation -> citation.documentId())
                .containsExactly("doc-2");
    }

    @Test
    void shouldRenderTypedMissForTheRequestedSource() {
        FormattedRetrievalPrompt kbMiss = formatter.formatExecutionResult(
                RetrievalExecutionResult.noHit(
                        RetrievalSource.INTENT_KB,
                        List.of(RetrievalSource.INTENT_KB),
                        false,
                        List.of()));
        FormattedRetrievalPrompt mixedMiss = formatter.formatExecutionResult(
                RetrievalExecutionResult.noHit(
                        RetrievalSource.MIXED_SESSION_AND_KB,
                        List.of(RetrievalSource.SESSION_FILES, RetrievalSource.INTENT_KB),
                        false,
                        List.of()));

        assertThat(kbMiss.promptText()).isEqualTo("No relevant knowledge-base evidence found.");
        assertThat(mixedMiss.promptText())
                .isEqualTo("No relevant session-file or knowledge-base evidence found.");
    }

    @Test
    void shouldNotFormatTypedFailureAsAnEvidenceMiss() {
        RetrievalExecutionResult failed = RetrievalExecutionResult.failed(
                RetrievalSource.INTENT_KB,
                RetrievalExecutionResult.ReasonCode.DEPENDENCY_FAILURE);

        assertThatThrownBy(() -> formatter.formatExecutionResult(failed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be formatted");
    }

    @Test
    void shouldRenderSourceLocatorInEvidenceAndCitationWhenPresent() {
        // RAG-AC-020: sourceLocator 必须从检索结果流到模型证据块与 citation metadata。
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(
                        RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "Policy.pdf",
                        0, "section/path", "Raw child evidence passage.",
                        "Generated context prefix that must not leak into citation.",
                        0.88d, "reranker", false,
                        "child-1", "parent-1", "Page 12 > block 1",
                        "Raw parent evidence context.",
                        "Document context and generated retrieval prefix."
                )
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.promptText()).contains("Location: Page 12 > block 1");
        assertThat(rendered.promptText())
                .contains("Matched Passage:\nRaw child evidence passage.")
                .contains("Evidence Context:\nRaw parent evidence context.")
                .doesNotContain("Generated context prefix", "Document context and generated retrieval prefix");
        assertThat(rendered.citations()).hasSize(1);
        assertThat(rendered.citations().get(0).sourceLocator()).isEqualTo("Page 12 > block 1");
        assertThat(rendered.citations().get(0).childId()).isEqualTo("child-1");
        assertThat(rendered.citations().get(0).parentId()).isEqualTo("parent-1");
    }

    @Test
    void shouldPreserveExactSpreadsheetRangeInEvidenceAndCitation() {
        RetrievalHit tableHit = new RetrievalHit(
                RagSourceType.KNOWLEDGE_BASE,
                "kb-table",
                "doc-table",
                "financial-report.xlsx",
                0,
                null,
                "| Region | Invoice | Amount |\n| --- | --- | --- |\n| APAC | Q4-APAC-120045 | 120045 |",
                null,
                0.91d,
                "reranker",
                false,
                "child-table-apac",
                "parent-table-apac",
                "Revenue!A12:C12 (header A1:C1)",
                "| Region | Invoice | Amount |\n| --- | --- | --- |\n| APAC | Q4-APAC-120045 | 120045 |",
                null);

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(List.of(tableHit));

        assertThat(rendered.promptText())
                .contains("Location: Revenue!A12:C12 (header A1:C1)")
                .contains("Q4-APAC-120045", "120045");
        assertThat(rendered.citations()).singleElement().satisfies(citation -> {
            assertThat(citation.sourceLocator()).isEqualTo("Revenue!A12:C12 (header A1:C1)");
            assertThat(citation.snippet()).contains("Q4-APAC-120045", "120045");
        });
    }

    @Test
    void shouldNeverFallBackToContextTextWhenRawChildIsEmpty() {
        // RAG-AC-019: 空 raw Child 不允许回退到生成的 contextText 作为 snippet。
        List<RetrievalHit> hits = List.of(
                new RetrievalHit(
                        RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "Doc.pdf",
                        0, null, "", "Generated prefix must not become a citation snippet.",
                        0.5d, "fallback", false,
                        "child-2", "parent-2", "Page 5"
                )
        );

        FormattedRetrievalPrompt rendered = formatter.formatWithCitations(hits);

        assertThat(rendered.citations()).isEmpty();
        assertThat(rendered.promptText()).doesNotContain("Generated prefix");
    }
}
