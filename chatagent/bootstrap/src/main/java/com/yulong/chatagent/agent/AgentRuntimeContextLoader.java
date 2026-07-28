package com.yulong.chatagent.agent;

import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;

/** Loads one immutable runtime snapshot from the v2 task contract. */
public interface AgentRuntimeContextLoader {
    AgentRuntimeContext load(String agentId,
                             String chatSessionId,
                             String effectiveUserInput,
                             TurnExecutionContract executionContract);
}
