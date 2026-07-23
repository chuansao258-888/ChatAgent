package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/** Sole authorization entry for the active knowledge bases assigned to an Agent. */
@Component
public class AgentKnowledgeBaseScopeResolver {

    private final AgentKnowledgeBaseRepository agentKnowledgeBaseRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;

    public AgentKnowledgeBaseScopeResolver(AgentKnowledgeBaseRepository agentKnowledgeBaseRepository,
                                           KnowledgeBaseRepository knowledgeBaseRepository) {
        this.agentKnowledgeBaseRepository = agentKnowledgeBaseRepository;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
    }

    public List<String> resolveActiveIds(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return List.of();
        }
        return knowledgeBaseRepository.filterActiveIds(
                agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId(agentId));
    }
}
