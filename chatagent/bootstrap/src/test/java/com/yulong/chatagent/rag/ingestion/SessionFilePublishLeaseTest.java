package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.file.port.FileChunkRepository;
import com.yulong.chatagent.rag.vector.milvus.SessionFileMilvusIndexer;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SessionFilePublishLeaseTest {

    @Mock private ChatSessionFileRepository sessionFileRepository;
    @Mock private FileChunkRepository fileChunkRepository;
    @Mock private SessionFileMilvusIndexer milvusIndexer;

    private SessionFilePublishLease lease;

    @BeforeEach
    void setUp() {
        lease = new SessionFilePublishLease(sessionFileRepository, fileChunkRepository, milvusIndexer);
    }

    @Test
    void shouldSkipOldRevisionWithoutMutatingCurrentFile() {
        ChatSessionFileDTO current = file("rev-new");
        when(sessionFileRepository.findByIdForUpdate("file-1")).thenReturn(current);

        ChatSessionFileDTO result = lease.publishCompleted(
                "session-1", "file-1", "rev-old", List.of(), List.of());

        assertThat(result).isNull();
        verify(fileChunkRepository, never()).deleteBySessionFileId("file-1");
        verify(sessionFileRepository, never()).update(current);
    }

    @Test
    void shouldReplaceSqlAndMilvusRowsBeforeMarkingCurrentRevisionCompleted() {
        ChatSessionFileDTO current = file("rev-1");
        FileChunkDTO chunk = FileChunkDTO.builder().id("child-1").build();
        when(sessionFileRepository.findByIdForUpdate("file-1")).thenReturn(current);
        when(sessionFileRepository.update(current)).thenReturn(true);

        ChatSessionFileDTO result = lease.publishCompleted(
                "session-1", "file-1", "rev-1", List.of(chunk), List.of());

        assertThat(result).isSameAs(current);
        assertThat(result.getParseStatus()).isEqualTo("COMPLETED");
        verify(fileChunkRepository).deleteBySessionFileId("file-1");
        verify(fileChunkRepository).saveAll(List.of(chunk));
        verify(milvusIndexer).replacePrepared("file-1", List.of());
        verify(sessionFileRepository).update(current);
    }

    @Test
    void shouldClearPartialRowsAndMarkCurrentRevisionFailed() {
        ChatSessionFileDTO current = file("rev-1");
        when(sessionFileRepository.findByIdForUpdate("file-1")).thenReturn(current);
        when(sessionFileRepository.update(current)).thenReturn(true);

        ChatSessionFileDTO result = lease.markFailed("session-1", "file-1", "rev-1");

        assertThat(result.getParseStatus()).isEqualTo("FAILED");
        verify(fileChunkRepository).deleteBySessionFileId("file-1");
        verify(milvusIndexer).deleteBySessionFileId("file-1");
    }

    private ChatSessionFileDTO file(String revision) {
        return ChatSessionFileDTO.builder()
                .id("file-1")
                .sessionId("session-1")
                .ingestionRevision(revision)
                .build();
    }
}
