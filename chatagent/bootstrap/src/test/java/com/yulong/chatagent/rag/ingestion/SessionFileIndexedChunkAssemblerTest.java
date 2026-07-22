package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.model.IndexedChunkDocument;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SessionFileIndexedChunkAssemblerTest {

    private final SessionFileIndexedChunkAssembler assembler = new SessionFileIndexedChunkAssembler(new ObjectMapper());

    @Test
    void shouldAssembleSourceAwareChunkDocumentFromMetadata() {
        ChatSessionFileDTO sessionFile = ChatSessionFileDTO.builder()
                .id("file-1")
                .originalFilename("Operations Playbook.md")
                .build();
        FileChunkDTO chunk = FileChunkDTO.builder()
                .id("chunk-1")
                .chunkIndex(3)
                .content("Escalate to on-call within 15 minutes.")
                .metadata("""
                        {
                          "contextText": "Incident response procedure",
                          "retrievalText": "Incident response procedure\\n\\nEscalate to on-call within 15 minutes.",
                          "sectionPath": "Runbook / Escalation"
                        }
                        """)
                .enabled(true)
                .createdAt(LocalDateTime.of(2026, 3, 26, 9, 30))
                .build();

        List<IndexedChunkDocument> documents = assembler.assemble("session-1", sessionFile, List.of(chunk));

        assertThat(documents).hasSize(1);
        IndexedChunkDocument document = documents.get(0);
        assertThat(document.chunkId()).isEqualTo("chunk-1");
        assertThat(document.sourceType()).isEqualTo(RagSourceType.SESSION_FILE);
        assertThat(document.scopeId()).isEqualTo("session-1");
        assertThat(document.sourceId()).isEqualTo("file-1");
        assertThat(document.documentId()).isEqualTo("file-1");
        assertThat(document.documentName()).isEqualTo("Operations Playbook.md");
        assertThat(document.chunkIndex()).isEqualTo(3);
        assertThat(document.sectionPath()).isEqualTo("Runbook / Escalation");
        assertThat(document.contextText()).isEqualTo("Incident response procedure");
        assertThat(document.retrievalText()).contains("Escalate to on-call within 15 minutes.");
        assertThat(document.createdAtEpochMillis()).isPositive();
    }

    @Test
    void shouldFallbackToChunkContentAndTitleMetadata() {
        ChatSessionFileDTO sessionFile = ChatSessionFileDTO.builder()
                .id("file-2")
                .filename("faq.md")
                .build();
        FileChunkDTO chunk = FileChunkDTO.builder()
                .id("chunk-2")
                .content("VPN access requires MFA.")
                .metadata("""
                        {
                          "title": "Remote Access"
                        }
                        """)
                .enabled(null)
                .build();

        IndexedChunkDocument document = assembler.assemble("session-2", sessionFile, List.of(chunk)).get(0);

        assertThat(document.documentName()).isEqualTo("faq.md");
        assertThat(document.sectionPath()).isEqualTo("Remote Access");
        assertThat(document.contextText()).isNull();
        assertThat(document.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Section: Remote Access",
                "VPN access requires MFA."));
        assertThat(document.enabled()).isTrue();
    }

    @Test
    void shouldAssembleExplicitParentChildEvidenceAndControlledRetrievalText() {
        ChatSessionFileDTO sessionFile = ChatSessionFileDTO.builder()
                .id("file-v2")
                .originalFilename("Operations Playbook.docx")
                .build();
        FileChunkDTO chunk = FileChunkDTO.builder()
                .id("11111111-1111-5111-8111-111111111111")
                .chunkIndex(1)
                .content("Escalate to on-call within 15 minutes.")
                .metadata("{\"sectionPath\":\"Runbook / Escalation\"}")
                .parentId("parent-1")
                .parentContent("# Escalation\nEscalate to on-call within 15 minutes.")
                .documentContext("Document type: manual")
                .contextPrefix("This passage defines the escalation SLA.")
                .sourceLocator("Runbook / Escalation > block 1")
                .ingestionRevision("rev-1")
                .enabled(true)
                .build();

        IndexedChunkDocument document = assembler.assemble(
                "session-1", sessionFile, List.of(chunk)).get(0);

        assertThat(document.contextText()).isNull();
        assertThat(document.parentId()).isEqualTo("parent-1");
        assertThat(document.rawParentContent()).startsWith("# Escalation");
        assertThat(document.documentContext()).isEqualTo("Document type: manual");
        assertThat(document.contextPrefix()).contains("escalation SLA");
        assertThat(document.sourceLocator()).isEqualTo("Runbook / Escalation > block 1");
        assertThat(document.ingestionRevision()).isEqualTo("rev-1");
        // Raw Child (Content) leads so the model's hard boundary preserves evidence before
        // generated context (RAG-RR-AC-002): Content → Document → Section → Location →
        // Context prefix → Document context.
        assertThat(document.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Content: Escalate to on-call within 15 minutes.",
                "Document: Operations Playbook.docx",
                "Section: Runbook / Escalation",
                "Location: Runbook / Escalation > block 1",
                "Context prefix: This passage defines the escalation SLA.",
                "Document context: Document type: manual"));
        assertThat(document.retrievalText()).doesNotContain(chunk.getParentContent());
    }

    @Test
    void shouldOmitBlankOptionalParentChildFieldsWithoutChangingFieldOrder() {
        ChatSessionFileDTO sessionFile = ChatSessionFileDTO.builder()
                .id("file-v2")
                .originalFilename("notes.md")
                .build();
        FileChunkDTO chunk = FileChunkDTO.builder()
                .id("chunk-v2")
                .content("Raw child evidence.")
                .parentId("parent-v2")
                .parentContent("Stored parent evidence.")
                .sourceLocator(null)
                .contextPrefix("  ")
                .documentContext("Document summary")
                .metadata("{\"sectionPath\":\"Approval\"}")
                .build();

        IndexedChunkDocument indexed = assembler.assemble("session-1", sessionFile, List.of(chunk)).get(0);

        assertThat(indexed.retrievalText()).isEqualTo(String.join(
                System.lineSeparator() + System.lineSeparator(),
                "Content: Raw child evidence.",
                "Document: notes.md",
                "Section: Approval",
                "Document context: Document summary"));
        assertThat(indexed.retrievalText()).doesNotContain("Location:", "Context prefix:");
    }
}
