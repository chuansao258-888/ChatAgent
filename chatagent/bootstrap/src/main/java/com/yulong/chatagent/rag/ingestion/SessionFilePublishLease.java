package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.file.port.FileChunkRepository;
import com.yulong.chatagent.rag.vector.milvus.SessionFileMilvusIndexer;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusChunkDocument;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Session-file form of the document-scoped PostgreSQL row lease. Detach and final publish
 * lock the same file row, while parser/LLM/embedding work remains outside the transaction.
 */
@Service
@RequiredArgsConstructor
public class SessionFilePublishLease {

    private final ChatSessionFileRepository chatSessionFileRepository;
    private final FileChunkRepository fileChunkRepository;
    private final SessionFileMilvusIndexer sessionFileMilvusIndexer;

    @Transactional(rollbackFor = Exception.class)
    public ChatSessionFileDTO beginAttempt(String sessionId,
                                           String sessionFileId,
                                           String expectedRevision) {
        ChatSessionFileDTO current = lockCurrent(sessionId, sessionFileId, expectedRevision);
        if (current == null) {
            return null;
        }
        current.setParseStatus("PENDING");
        requireUpdate(current);
        return current;
    }

    @Transactional(rollbackFor = Exception.class)
    public ChatSessionFileDTO publishCompleted(String sessionId,
                                               String sessionFileId,
                                               String expectedRevision,
                                               List<FileChunkDTO> chunks,
                                               List<MilvusChunkDocument> milvusRows) {
        ChatSessionFileDTO current = lockCurrent(sessionId, sessionFileId, expectedRevision);
        if (current == null) {
            return null;
        }
        fileChunkRepository.deleteBySessionFileId(sessionFileId);
        fileChunkRepository.saveAll(chunks);
        sessionFileMilvusIndexer.replacePrepared(sessionFileId, milvusRows);
        current.setParseStatus("COMPLETED");
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        return current;
    }

    @Transactional(rollbackFor = Exception.class)
    public ChatSessionFileDTO markRejected(String sessionId,
                                           String sessionFileId,
                                           String expectedRevision) {
        return markTerminal(sessionId, sessionFileId, expectedRevision, "REJECTED");
    }

    @Transactional(rollbackFor = Exception.class)
    public ChatSessionFileDTO markFailed(String sessionId,
                                         String sessionFileId,
                                         String expectedRevision) {
        return markTerminal(sessionId, sessionFileId, expectedRevision, "FAILED");
    }

    private ChatSessionFileDTO markTerminal(String sessionId,
                                            String sessionFileId,
                                            String expectedRevision,
                                            String status) {
        ChatSessionFileDTO current = lockCurrent(sessionId, sessionFileId, expectedRevision);
        if (current == null) {
            return null;
        }
        fileChunkRepository.deleteBySessionFileId(sessionFileId);
        sessionFileMilvusIndexer.deleteBySessionFileId(sessionFileId);
        current.setParseStatus(status);
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        return current;
    }

    private ChatSessionFileDTO lockCurrent(String sessionId,
                                           String sessionFileId,
                                           String expectedRevision) {
        if (!StringUtils.hasText(sessionFileId) || !StringUtils.hasText(expectedRevision)) {
            throw new IllegalArgumentException("Session file id and ingestion revision are required for publish");
        }
        ChatSessionFileDTO current = chatSessionFileRepository.findByIdForUpdate(sessionFileId);
        if (current == null
                || !sessionId.equals(current.getSessionId())
                || !expectedRevision.equals(current.getIngestionRevision())) {
            return null;
        }
        return current;
    }

    private void requireUpdate(ChatSessionFileDTO sessionFile) {
        if (!chatSessionFileRepository.update(sessionFile)) {
            throw new IllegalStateException(
                    "Failed to update session file under publish lease: " + sessionFile.getId());
        }
    }
}
