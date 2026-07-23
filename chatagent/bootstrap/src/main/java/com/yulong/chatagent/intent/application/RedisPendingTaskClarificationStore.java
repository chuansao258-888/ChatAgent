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
public class RedisPendingTaskClarificationStore implements PendingTaskClarificationStore {

    static final String KEY_PREFIX = "chatagent:task-clarification:v2:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration ttl;

    public RedisPendingTaskClarificationStore(StringRedisTemplate redis,
                                              ObjectMapper objectMapper,
                                              @Value("${chatagent.intent.pending-ttl-minutes:5}") long ttlMinutes) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ttl = Duration.ofMinutes(Math.max(ttlMinutes, 1));
    }

    @Override
    public PendingTaskClarification get(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return null;
        }
        String payload = redis.opsForValue().get(key(sessionId));
        if (!StringUtils.hasText(payload)) {
            return null;
        }
        try {
            PendingTaskClarification pending = objectMapper.readValue(payload, PendingTaskClarification.class);
            if (!PendingTaskClarification.VERSION.equals(pending.version())
                    || pending.expiresAt() != null && pending.expiresAt().isBefore(Instant.now())) {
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
    public void save(PendingTaskClarification pending) {
        if (pending == null || !StringUtils.hasText(pending.sessionId())) {
            return;
        }
        Instant now = Instant.now();
        PendingTaskClarification stored = new PendingTaskClarification(
                PendingTaskClarification.VERSION,
                pending.sessionId(),
                pending.plan(),
                pending.currentTaskId(),
                pending.currentEvidenceRequestId(),
                pending.candidateNodeIds(),
                pending.missingDimensions(),
                pending.attemptCount(),
                now.plus(ttl),
                pending.originalInput(),
                pending.confirmedAnswers());
        try {
            redis.opsForValue().set(
                    key(stored.sessionId()), objectMapper.writeValueAsString(stored), ttl);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize pending task clarification", exception);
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
