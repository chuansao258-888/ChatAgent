package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.knowledge.port.KnowledgeChunkRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentPublishLeaseTest {

    @Mock
    private KnowledgeDocumentRepository documentRepository;
    @Mock
    private KnowledgeChunkRepository chunkRepository;
    @Mock
    private KnowledgeBaseMilvusIndexer milvusIndexer;
    @Mock
    private KnowledgeEnrichmentDraftRepository enrichmentDraftRepository;

    private KnowledgeDocumentPublishLease lease;

    @BeforeEach
    void setUp() {
        lease = new KnowledgeDocumentPublishLease(
                documentRepository, chunkRepository, milvusIndexer, enrichmentDraftRepository);
    }

    @Test
    void shouldPublishOnlyAfterLockingAndRevalidatingCurrentRevision() {
        KnowledgeDocumentDTO current = current("rev-2");
        KnowledgeChunkDTO child = KnowledgeChunkDTO.builder().id("child-1").build();
        when(documentRepository.findByIdForUpdate("doc-1")).thenReturn(current);
        when(documentRepository.update(current)).thenReturn(true);

        KnowledgeDocumentDTO result = lease.publishCompleted(
                "kb-1", "doc-1", "rev-2", List.of(child), List.of());

        assertThat(result).isSameAs(current);
        assertThat(current.getParseStatus()).isEqualTo("COMPLETED");
        verify(chunkRepository).deleteByKnowledgeDocumentId("doc-1");
        verify(chunkRepository).saveAll(List.of(child));
        verify(milvusIndexer).replacePrepared("doc-1", List.of());
        verify(documentRepository).update(current);
        verify(enrichmentDraftRepository).deleteRevision("doc-1", "rev-2");
    }

    @Test
    void shouldMoveCurrentRevisionToPendingWhenAttemptBegins() {
        KnowledgeDocumentDTO current = current("rev-2");
        current.setParseStatus("FAILED");
        current.setFailedReason("provider timeout");
        when(documentRepository.findByIdForUpdate("doc-1")).thenReturn(current);
        when(documentRepository.update(current)).thenReturn(true);

        KnowledgeDocumentDTO result = lease.beginAttempt("kb-1", "doc-1", "rev-2");

        assertThat(result).isSameAs(current);
        assertThat(current.getParseStatus()).isEqualTo("PENDING");
        assertThat(current.getFailedReason()).isNull();
        verify(documentRepository).update(current);
        verify(enrichmentDraftRepository).deleteOtherRevisions("doc-1", "rev-2");
        verifyNoInteractions(chunkRepository, milvusIndexer);
    }

    @Test
    void shouldNotMoveStaleRevisionToPending() {
        KnowledgeDocumentDTO newer = current("rev-2");
        newer.setParseStatus("COMPLETED");
        when(documentRepository.findByIdForUpdate("doc-1")).thenReturn(newer);

        KnowledgeDocumentDTO result = lease.beginAttempt("kb-1", "doc-1", "rev-1");

        assertThat(result).isNull();
        assertThat(newer.getParseStatus()).isEqualTo("COMPLETED");
        verify(documentRepository, never()).update(newer);
        verifyNoInteractions(chunkRepository, milvusIndexer);
    }

    @Test
    void shouldSkipOldWorkerAfterReplacementWinsDocumentLock() {
        KnowledgeDocumentDTO newer = current("rev-2");
        when(documentRepository.findByIdForUpdate("doc-1")).thenReturn(newer);

        KnowledgeDocumentDTO result = lease.publishCompleted(
                "kb-1", "doc-1", "rev-1", List.of(), List.of());

        assertThat(result).isNull();
        verifyNoInteractions(chunkRepository, milvusIndexer);
        verify(documentRepository, never()).update(newer);
    }

    @Test
    void shouldSkipOldWorkerAfterDeleteWinsDocumentLock() {
        when(documentRepository.findByIdForUpdate("doc-1")).thenReturn(null);

        KnowledgeDocumentDTO result = lease.markFailed("kb-1", "doc-1", "rev-1", "timeout");

        assertThat(result).isNull();
        verifyNoInteractions(chunkRepository, milvusIndexer);
    }

    private KnowledgeDocumentDTO current(String revision) {
        return KnowledgeDocumentDTO.builder()
                .id("doc-1")
                .knowledgeBaseId("kb-1")
                .ingestionRevision(revision)
                .deleted(false)
                .retryCount(0)
                .build();
    }
}
