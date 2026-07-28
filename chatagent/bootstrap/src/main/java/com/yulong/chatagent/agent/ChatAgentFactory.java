package com.yulong.chatagent.agent;

import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.TurnContractEnforcementException;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.tools.ToolApprovalPort;
import com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort;
import com.yulong.chatagent.chat.routing.LLMService;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** Creates one isolated ReAct runtime from an immutable v2 task contract. */
@Component
public class ChatAgentFactory {

    private final PromptLoader promptLoader;
    private final LLMService llmService;
    private final AgentRuntimeContextLoader contextLoader;
    private final AgentMessageBridge messageBridge;
    private final AgentRunPolicyProperties policyProperties;
    private final ToolApprovalPort approvalPort;
    private final ToolExecutionLedgerPort ledgerPort;

    public ChatAgentFactory(PromptLoader promptLoader,
                            LLMService llmService,
                            AgentRuntimeContextLoader contextLoader,
                            AgentMessageBridge messageBridge,
                            AgentRunPolicyProperties policyProperties,
                            ToolApprovalPort approvalPort,
                            ToolExecutionLedgerPort ledgerPort) {
        this.promptLoader = promptLoader;
        this.llmService = llmService;
        this.contextLoader = contextLoader;
        this.messageBridge = messageBridge;
        this.policyProperties = policyProperties;
        this.approvalPort = approvalPort;
        this.ledgerPort = ledgerPort;
    }

    public ChatAgent create(String agentId,
                            String chatSessionId,
                            String turnId,
                            String userId,
                            TurnExecutionContract executionContract) {
        if (executionContract == null
                || !TurnExecutionContract.VERSION.equals(executionContract.version())) {
            throw new TurnContractEnforcementException("ReAct requires a v2 turn execution contract");
        }
        String effectiveUserInput = executionContract.effectiveRequest();
        AgentRuntimeContext context = contextLoader.load(
                agentId, chatSessionId, effectiveUserInput, executionContract);
        if (!Objects.equals(executionContract, context.executionContract())) {
            throw new TurnContractEnforcementException(
                    "Runtime context loader did not preserve the v2 turn contract");
        }
        return new ChatAgent(
                context.agentId(), context.name(), context.description(), context.systemPrompt(),
                promptLoader, llmService, context.maxMessages(), context.memory(),
                context.toolCallbacks(), context.sessionFileSummary(), context.sessionSummary(),
                context.relevantLongTermMemories(), userId, turnId, chatSessionId,
                messageBridge, policyProperties, context.executionContract(),
                approvalPort, ledgerPort, effectiveUserInput);
    }
}
