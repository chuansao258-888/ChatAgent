package com.yulong.chatagent.intent.application;

/**
 * Reads the single current intent tree for one assistant.
 */
public interface IntentTreeCacheManager {

    CurrentIntentTree loadCurrentTree(String agentId);

    /**
     * Drops the cached tree for one assistant in the current JVM.
     *
     * <p>Administrator writes call this after their transaction commits. There is
     * no shared cross-instance invalidation signal; another instance may briefly
     * serve its own cached tree until its TTL elapses.</p>
     */
    void evictCurrentTree(String agentId);
}
