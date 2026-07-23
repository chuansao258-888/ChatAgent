package com.yulong.chatagent.intent.application;

public interface PendingTaskClarificationStore {
    PendingTaskClarification get(String sessionId);
    void save(PendingTaskClarification pending);
    void delete(String sessionId);
}
