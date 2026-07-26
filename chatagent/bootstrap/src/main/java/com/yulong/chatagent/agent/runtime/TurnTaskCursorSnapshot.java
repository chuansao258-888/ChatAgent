package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskExecutionState;

import java.util.List;

/**
 * Provider-payload-free continuation state owned and validated by
 * {@link TurnTaskCursor}.
 */
public record TurnTaskCursorSnapshot(
        String version,
        int currentTaskIndex,
        List<TurnTaskExecutionState> taskStates,
        List<EvidenceState> evidenceStates
) {
    public static final String VERSION = "v2";

    public TurnTaskCursorSnapshot {
        taskStates = taskStates == null ? List.of() : List.copyOf(taskStates);
        evidenceStates = evidenceStates == null ? List.of() : List.copyOf(evidenceStates);
    }

    public record EvidenceState(
            String evidenceRequestId,
            EvidenceRequestStatus status,
            String safeReasonCode,
            CompletedEvidenceReference completedReference
    ) {
        public EvidenceState(String evidenceRequestId,
                             EvidenceRequestStatus status,
                             String safeReasonCode) {
            this(evidenceRequestId, status, safeReasonCode, null);
        }
    }

    public record CompletedEvidenceReference(
            String executionKey,
            String responseMessageId,
            String originatingTurnId,
            String toolCallId
    ) {
    }
}
