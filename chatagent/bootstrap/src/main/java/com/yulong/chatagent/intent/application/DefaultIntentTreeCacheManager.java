package com.yulong.chatagent.intent.application;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.support.dto.IntentKnowledgeBaseDTO;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Caches the current intent tree per assistant inside this JVM.
 *
 * <p>Every turn needs the current tree for routing. Re-reading nodes and their
 * knowledge-base bindings from PostgreSQL on each turn would slow the chat
 * entrypoint, so the assembled tree is held for a short TTL. The database rows
 * remain the only current state: this is a read cache, not a published snapshot,
 * and it is evicted after administrator writes commit.</p>
 */
@Component
public class DefaultIntentTreeCacheManager implements IntentTreeCacheManager {

    private final IntentNodeRepository intentNodeRepository;
    private final IntentKnowledgeBaseRepository intentKnowledgeBaseRepository;
    private final Cache<String, CurrentIntentTree> treeCache;

    public DefaultIntentTreeCacheManager(IntentNodeRepository intentNodeRepository,
                                         IntentKnowledgeBaseRepository intentKnowledgeBaseRepository,
                                         @Value("${chatagent.intent.cache-ttl-minutes:30}") long cacheTtlMinutes) {
        this.intentNodeRepository = intentNodeRepository;
        this.intentKnowledgeBaseRepository = intentKnowledgeBaseRepository;
        this.treeCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(Math.max(cacheTtlMinutes, 1L)))
                .build();
    }

    @Override
    public CurrentIntentTree loadCurrentTree(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return CurrentIntentTree.empty(agentId);
        }
        return treeCache.get(agentId, this::loadFromPersistence);
    }

    @Override
    public void evictCurrentTree(String agentId) {
        if (StringUtils.hasText(agentId)) {
            treeCache.invalidate(agentId);
        }
    }

    private CurrentIntentTree loadFromPersistence(String agentId) {
        List<IntentNodeDTO> enabledNodes = new ArrayList<>();
        for (IntentNodeDTO node : intentNodeRepository.findByAgentId(agentId)) {
            // Disabled nodes stay in the admin tree but are hidden from routing.
            if (node != null && !Boolean.FALSE.equals(node.getEnabled())) {
                enabledNodes.add(node);
            }
        }

        // Knowledge-base bindings live in a separate relation table; fetch once and group by node.
        List<String> nodeIds = enabledNodes.stream().map(IntentNodeDTO::getId).toList();
        Map<String, List<String>> kbIdsByNodeId = new LinkedHashMap<>();
        for (IntentKnowledgeBaseDTO binding : intentKnowledgeBaseRepository.findByIntentNodeIds(nodeIds)) {
            kbIdsByNodeId.computeIfAbsent(binding.getIntentNodeId(), ignored -> new ArrayList<>())
                    .add(binding.getKnowledgeBaseId());
        }
        return new CurrentIntentTree(agentId, enabledNodes, kbIdsByNodeId);
    }
}
