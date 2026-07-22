package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.model.IndexedChunkDocument;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeBaseIndexedChunkAssemblerTest {

    private final KnowledgeBaseIndexedChunkAssembler assembler = new KnowledgeBaseIndexedChunkAssembler(new ObjectMapper());

    @Test
    void shouldAssembleKnowledgeBaseChunkIntoSourceAwareDocument() {
        KnowledgeDocumentDTO knowledgeDocument = KnowledgeDocumentDTO.builder()
                .id("doc-1")
                .originalFilename("HR Handbook.md")
                .build();
        KnowledgeChunkDTO chunk = KnowledgeChunkDTO.builder()
                .id("chunk-1")
                .chunkIndex(2)
                .content("Employees can carry over up to 5 leave days.")
                .metadata("""
                        {
                          "contextText": "Annual leave policy",
                          "retrievalText": "Annual leave policy\\n\\nEmployees can carry over up to 5 leave days.",
                          "sectionPath": "Benefits / Leave"
                        }
                        """)
                .enabled(true)
                .createdAt(LocalDateTime.of(2026, 3, 27, 10, 15))
                .build();

        List<IndexedChunkDocument> documents = assembler.assemble("kb-1", knowledgeDocument, List.of(chunk));

        assertThat(documents).hasSize(1);
        IndexedChunkDocument document = documents.get(0);
        assertThat(document.chunkId()).isEqualTo("chunk-1");
        assertThat(document.sourceType()).isEqualTo(RagSourceType.KNOWLEDGE_BASE);
        assertThat(document.scopeId()).isEqualTo("kb-1");
        assertThat(document.sourceId()).isEqualTo("kb-1");
        assertThat(document.documentId()).isEqualTo("doc-1");
        assertThat(document.documentName()).isEqualTo("HR Handbook.md");
        assertThat(document.chunkIndex()).isEqualTo(2);
        assertThat(document.sectionPath()).isEqualTo("Benefits / Leave");
        assertThat(document.contextText()).isEqualTo("Annual leave policy");
        assertThat(document.retrievalText()).contains("carry over up to 5 leave days");
        assertThat(document.createdAtEpochMillis()).isPositive();
    }

    @Test
    void shouldFallbackToContentAndHeadingMetadata() {
        KnowledgeDocumentDTO knowledgeDocument = KnowledgeDocumentDTO.builder()
                .id("doc-2")
                .filename("security.md")
                .build();
        KnowledgeChunkDTO chunk = KnowledgeChunkDTO.builder()
                .id("chunk-2")
                .content("VPN access requires MFA for all employees.")
                .metadata("""
                        {
                          "headingPath": "Security / Remote Access"
                        }
                        """)
                .enabled(null)
                .build();

        IndexedChunkDocument document = assembler.assemble("kb-2", knowledgeDocument, List.of(chunk)).get(0);

        assertThat(document.documentName()).isEqualTo("security.md");
        assertThat(document.sectionPath()).isEqualTo("Security / Remote Access");
        assertThat(document.contextText()).isNull();
        assertThat(document.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Section: Security / Remote Access",
                "VPN access requires MFA for all employees."));
        assertThat(document.enabled()).isTrue();
    }

    @Test
    void shouldBuildControlledParentChildRetrievalTextWithoutEmbeddingRawParent() {
        KnowledgeDocumentDTO knowledgeDocument = KnowledgeDocumentDTO.builder()
                .id("doc-v2")
                .originalFilename("policy.md")
                .build();
        KnowledgeChunkDTO chunk = KnowledgeChunkDTO.builder()
                .id("44444444-4444-5444-8444-444444444444")
                .chunkIndex(0)
                .content("Raw matched child.")
                .parentId("parent-v2")
                .parentContent("Raw parent must be stored but not embedded.")
                .documentContext("Document type: policy")
                .contextPrefix("This chunk describes approval.")
                .sourceLocator("Approval > block 1")
                .ingestionRevision("rev:rag-parent-child-v1:hash")
                .metadata("{\"sectionPath\":\"Approval\",\"contextText\":\"legacy generated context\"}")
                .build();

        IndexedChunkDocument indexed = assembler.assemble("kb-1", knowledgeDocument, List.of(chunk)).get(0);

        assertThat(indexed.contextText()).isNull();
        assertThat(indexed.rawParentContent()).isEqualTo("Raw parent must be stored but not embedded.");
        // Raw Child (Content) must lead so the model's hard boundary preserves evidence before
        // generated context (RAG-RR-AC-002): Content → Document → Section → Location →
        // Context prefix → Document context.
        assertThat(indexed.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Content: Raw matched child.",
                "Document: policy.md",
                "Section: Approval",
                "Location: Approval > block 1",
                "Context prefix: This chunk describes approval.",
                "Document context: Document type: policy"));
        assertThat(indexed.retrievalText()).doesNotContain("Raw parent must be stored", "legacy generated context");
    }

    @Test
    void shouldOmitBlankOptionalParentChildFieldsWithoutChangingFieldOrder() {
        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-v2")
                .originalFilename("policy.md")
                .build();
        KnowledgeChunkDTO chunk = KnowledgeChunkDTO.builder()
                .id("chunk-v2")
                .content("Raw child evidence.")
                .parentId("parent-v2")
                .parentContent("Stored parent evidence.")
                .sourceLocator("   ")
                .contextPrefix(null)
                .documentContext("Document summary")
                .metadata("{\"sectionPath\":\"Approval\"}")
                .build();

        IndexedChunkDocument indexed = assembler.assemble("kb-1", document, List.of(chunk)).get(0);

        assertThat(indexed.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Content: Raw child evidence.",
                "Document: policy.md",
                "Section: Approval",
                "Document context: Document summary"));
        assertThat(indexed.retrievalText()).doesNotContain("Location:", "Context prefix:");
    }
}
