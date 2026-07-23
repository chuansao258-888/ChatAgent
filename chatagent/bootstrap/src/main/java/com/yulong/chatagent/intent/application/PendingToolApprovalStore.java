package com.yulong.chatagent.intent.application;

public interface PendingToolApprovalStore {
    PendingToolApproval get(String sessionId);
    void save(PendingToolApproval pending);
    void delete(String sessionId);
}
