package com.yulong.chatagent.agent.runtime.contract;

public record EvidenceRequest(
        String evidenceRequestId,
        EvidenceSource source,
        String query,
        IntentNodeBinding intentNodeBinding,
        EvidenceRequestStatus initialStatus,
        String safeReasonCode
) {
    public EvidenceRequest {
        initialStatus = initialStatus == null ? EvidenceRequestStatus.PENDING : initialStatus;
    }
}
