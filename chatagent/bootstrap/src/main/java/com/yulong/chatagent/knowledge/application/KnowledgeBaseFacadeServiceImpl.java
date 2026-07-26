package com.yulong.chatagent.knowledge.application;

import com.yulong.chatagent.access.ResourceAccessGuard;
import com.yulong.chatagent.admin.application.AdminAccessService;
import com.yulong.chatagent.context.LoginUser;
import com.yulong.chatagent.context.UserContext;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.intent.application.IntentTreeCacheManager;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.knowledge.converter.KnowledgeBaseConverter;
import com.yulong.chatagent.knowledge.model.request.UpsertKnowledgeBaseRequest;
import com.yulong.chatagent.knowledge.model.vo.KnowledgeBaseVO;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeChunkRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.support.dto.KnowledgeBaseDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Administrator-facing knowledge-base management flows.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KnowledgeBaseFacadeServiceImpl implements KnowledgeBaseFacadeService {

    private final AdminAccessService adminAccessService;
    private final AgentKnowledgeBaseRepository agentKnowledgeBaseRepository;
    private final IntentKnowledgeBaseRepository intentKnowledgeBaseRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeDocumentRepository knowledgeDocumentRepository;
    private final KnowledgeChunkRepository knowledgeChunkRepository;
    private final KnowledgeBaseMilvusIndexer knowledgeBaseMilvusIndexer;
    private final DocumentStorageService documentStorageService;
    private final KnowledgeBaseConverter knowledgeBaseConverter;
    private final ResourceAccessGuard resourceAccessGuard;
    private final InternalAssistantService internalAssistantService;
    private final IntentTreeCacheManager intentTreeCacheManager;

    @Override
    public KnowledgeBaseVO[] getKnowledgeBases() {
        adminAccessService.requireAdmin();
        List<KnowledgeBaseVO> result = new ArrayList<>();
        for (KnowledgeBaseDTO knowledgeBase : knowledgeBaseRepository.findAll()) {
            result.add(knowledgeBaseConverter.toVO(knowledgeBase));
        }
        return result.toArray(new KnowledgeBaseVO[0]);
    }

    @Override
    public KnowledgeBaseVO getKnowledgeBase(String knowledgeBaseId) {
        LoginUser adminUser = adminAccessService.requireAdmin();
        return knowledgeBaseConverter.toVO(
                resourceAccessGuard.assertCanManageKnowledgeBase(adminUser, knowledgeBaseId)
        );
    }

    @Override
    public String createKnowledgeBase(UpsertKnowledgeBaseRequest request) {
        String adminUserId = adminAccessService.requireAdminUserId();
        if (request == null || !StringUtils.hasText(request.getName())) {
            throw new BizException("Knowledge base name is required");
        }

        LocalDateTime now = LocalDateTime.now();
        KnowledgeBaseDTO knowledgeBase = KnowledgeBaseDTO.builder()
                .id(UUID.randomUUID().toString())
                .createdBy(adminUserId)
                .name(request.getName().trim())
                .description(trimToNull(request.getDescription()))
                .visibility("SHARED")
                .status("ACTIVE")
                .metadata("{}")
                .createdAt(now)
                .updatedAt(now)
                .build();
        if (!knowledgeBaseRepository.save(knowledgeBase)) {
            throw new BizException("Failed to create knowledge base");
        }
        return knowledgeBase.getId();
    }

    @Override
    public void updateKnowledgeBase(String knowledgeBaseId, UpsertKnowledgeBaseRequest request) {
        KnowledgeBaseDTO knowledgeBase = resourceAccessGuard.assertCanManageKnowledgeBase(
                UserContext.requireUser(),
                knowledgeBaseId
        );
        if (request == null) {
            throw new BizException("Update payload is required");
        }
        if (StringUtils.hasText(request.getName())) {
            knowledgeBase.setName(request.getName().trim());
        }
        if (request.getDescription() != null) {
            knowledgeBase.setDescription(trimToNull(request.getDescription()));
        }
        knowledgeBase.setUpdatedAt(LocalDateTime.now());
        if (!knowledgeBaseRepository.update(knowledgeBase)) {
            throw new BizException("Failed to update knowledge base");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteKnowledgeBase(String knowledgeBaseId) {
        KnowledgeBaseDTO knowledgeBase = resourceAccessGuard.assertCanManageKnowledgeBase(
                UserContext.requireUser(),
                knowledgeBaseId
        );
        List<KnowledgeDocumentDTO> documents = knowledgeDocumentRepository.findByKnowledgeBaseId(knowledgeBase.getId());
        List<String> storagePaths = new ArrayList<>();
        for (KnowledgeDocumentDTO document : documents) {
            KnowledgeDocumentDTO lockedDocument = knowledgeDocumentRepository.findByIdForUpdate(document.getId());
            if (lockedDocument == null) {
                continue;
            }
            knowledgeChunkRepository.deleteByKnowledgeDocumentId(lockedDocument.getId());
            if (!knowledgeDocumentRepository.deleteById(lockedDocument.getId())) {
                throw new BizException("Failed to delete knowledge document: " + lockedDocument.getId());
            }
            if (StringUtils.hasText(lockedDocument.getStoragePath())) {
                storagePaths.add(lockedDocument.getStoragePath());
            }
        }

        knowledgeBaseMilvusIndexer.deleteByKnowledgeBaseId(knowledgeBase.getId());
        agentKnowledgeBaseRepository.deleteByKnowledgeBaseId(knowledgeBase.getId());
        intentKnowledgeBaseRepository.deleteByKnowledgeBaseId(knowledgeBase.getId());
        if (!knowledgeBaseRepository.deleteById(knowledgeBase.getId())) {
            throw new BizException("Failed to delete knowledge base");
        }
        // Intent bindings to this KB are gone; drop the cached current tree so routing cannot
        // keep scoping tasks to a knowledge base that no longer exists.
        evictIntentTreeAfterCommit();
        scheduleStoredFileDeletionAfterCommit(knowledgeBase.getId(), storagePaths);
    }

    private void evictIntentTreeAfterCommit() {
        String agentId = internalAssistantService.getRequiredAssistantId();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            intentTreeCacheManager.evictCurrentTree(agentId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                intentTreeCacheManager.evictCurrentTree(agentId);
            }
        });
    }

    private String trimToNull(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    private void scheduleStoredFileDeletionAfterCommit(String knowledgeBaseId, List<String> storagePaths) {
        if (storagePaths == null || storagePaths.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cleanupStoredFilesQuietly(knowledgeBaseId, storagePaths);
                }
            });
            return;
        }
        cleanupStoredFilesQuietly(knowledgeBaseId, storagePaths);
    }

    private void cleanupStoredFilesQuietly(String knowledgeBaseId, List<String> storagePaths) {
        for (String storagePath : storagePaths) {
            if (!StringUtils.hasText(storagePath)) {
                continue;
            }
            try {
                documentStorageService.deleteFile(storagePath);
            } catch (Exception ex) {
                log.warn("Failed to clean up stored knowledge-base document after delete: knowledgeBaseId={}, path={}, error={}",
                        knowledgeBaseId, storagePath, ex.getMessage());
            }
        }
    }
}
