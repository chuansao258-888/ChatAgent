package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot;
import com.yulong.chatagent.agent.runtime.TurnTaskCursorSnapshot;
import java.util.List;

/**
 * Tool policy for the turn.
 *
 * <p>Carries the Agent-authorized catalog summary derived from task-plan
 * governance. Approval continuation is bound to one exact task and budget
 * snapshot.</p>
 *
 * @param allowedTools     tool names the agent config permits for this turn
 * @param retrievalVisible whether the retrieval tool is visible to the runtime
 */
public record ToolPolicy(
        List<String> allowedTools,
        boolean retrievalVisible,
        ApprovedToolProposal approvedProposal,
        String approvedTaskId,
        Integer approvedTaskIndex,
        AgentRunBudgetSnapshot budgetSnapshot,
        TurnTaskCursorSnapshot cursorSnapshot
) {
    public ToolPolicy {
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
    }

    public ToolPolicy(List<String> allowedTools, boolean retrievalVisible) {
        this(allowedTools, retrievalVisible, null, null, null, null, null);
    }

    public ToolPolicy(List<String> allowedTools,
                      boolean retrievalVisible,
                      ApprovedToolProposal approvedProposal) {
        this(allowedTools, retrievalVisible, approvedProposal, null, null, null, null);
    }

    public ToolPolicy(List<String> allowedTools,
                      boolean retrievalVisible,
                      ApprovedToolProposal approvedProposal,
                      String approvedTaskId,
                      Integer approvedTaskIndex,
                      AgentRunBudgetSnapshot budgetSnapshot) {
        this(allowedTools, retrievalVisible, approvedProposal, approvedTaskId,
                approvedTaskIndex, budgetSnapshot, null);
    }
}
