package com.yulong.chatagent.intent.port;

import com.yulong.chatagent.support.dto.IntentNodeDTO;

import java.util.List;

/**
 * Persistence port for the single current intent tree.
 */
public interface IntentNodeRepository {

    List<IntentNodeDTO> findByAgentId(String agentId);

    IntentNodeDTO findById(String id);

    boolean save(IntentNodeDTO intentNode);

    boolean update(IntentNodeDTO intentNode);

    boolean deleteByIds(List<String> ids);
}
