package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;

@Component
public class RedisPendingToolApprovalStore implements PendingToolApprovalStore {

    static final String KEY_PREFIX = "chatagent:tool-approval:v2:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration ttl;

    public RedisPendingToolApprovalStore(StringRedisTemplate redis,
                                         ObjectMapper objectMapper,
                                         @Value("${chatagent.intent.pending-ttl-minutes:5}") long ttlMinutes) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ttl = Duration.ofMinutes(Math.max(ttlMinutes, 1));
    }

    @Override
    public PendingToolApproval get(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return null;
        }
        String payload = redis.opsForValue().get(key(sessionId));
        if (!StringUtils.hasText(payload)) {
            return null;
        }
        try {
            PendingToolApproval pending = objectMapper.readValue(payload, PendingToolApproval.class);
            if (!PendingToolApproval.VERSION.equals(pending.version())
                    || pending.cancelled()
                    || pending.expiresAt() == null
                    || pending.expiresAt().isBefore(Instant.now())) {
                delete(sessionId);
                return null;
            }
            return pending;
        } catch (JsonProcessingException exception) {
            delete(sessionId);
            return null;
        }
    }

    @Override
    public void save(PendingToolApproval pending) {
        if (pending == null || !StringUtils.hasText(pending.sessionId())) {
            return;
        }
        Instant now = Instant.now();
        PendingToolApproval stored = new PendingToolApproval(
                PendingToolApproval.VERSION,
                pending.sessionId(),
                pending.originatingTurnId(),
                pending.taskId(),
                pending.taskIndex(),
                pending.approvalId(),
                pending.toolName(),
                pending.canonicalArguments(),
                pending.argumentHash(),
                pending.descriptorHash(),
                pending.policyVersion(),
                pending.contractVersion(),
                pending.safePreview(),
                now,
                now.plus(ttl),
                false,
                pending.continuation(),
                pending.planHash(),
                pending.budgetSnapshot(),
                pending.completedOutcomeReferences());
        try {
            redis.opsForValue().set(
                    key(stored.sessionId()), objectMapper.writeValueAsString(stored), ttl);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize pending tool approval", exception);
        }
    }

    @Override
    public void delete(String sessionId) {
        if (StringUtils.hasText(sessionId)) {
            redis.delete(key(sessionId));
        }
    }

    private String key(String sessionId) {
        return KEY_PREFIX + sessionId;
    }
}
