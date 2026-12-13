package com.yulong.chatagent.mq.outbox;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.mq.support.MqMessageHeaders;
import com.yulong.chatagent.mq.support.RabbitMqMessagePublisher;
import com.yulong.chatagent.support.persistence.entity.MqOutbox;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Outbox 扫描发布器。
 *
 * 它是“数据库 outbox”和“RabbitMQ”之间的桥：
 * 1. 定时 claim 一批到期的 PENDING/过期 CLAIMED 记录；
 * 2. 根据 outbox.payload + outbox.headers 还原 MQ Message；
 * 3. 使用 publisher confirm 确认 RabbitMQ 真正接收；
 * 4. 成功标记 SENT，失败则更新 retryCount/nextRetryAt。
 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "chatagent.mq", name = "enabled", havingValue = "true")
public class OutboxPollingPublisher {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    // The pending/running coalescing allows at most one active drain; one worker suffices.
    private static final int IMMEDIATE_DISPATCH_THREADS = 1;

    private final OutboxRecordService outboxRecordService;
    private final RabbitMqMessagePublisher rabbitMqMessagePublisher;
    private final ObjectMapper objectMapper;
    private final ChatAgentMqProperties properties;
    private final String claimedBy = ManagementFactory.getRuntimeMXBean().getName();
    private final Executor immediateDispatchExecutor;
    private final AtomicBoolean immediateDispatchPending = new AtomicBoolean(false);
    private final AtomicBoolean immediateDispatchRunning = new AtomicBoolean(false);

    @Autowired
    public OutboxPollingPublisher(OutboxRecordService outboxRecordService,
                                  RabbitMqMessagePublisher rabbitMqMessagePublisher,
                                  ObjectMapper objectMapper,
                                  ChatAgentMqProperties properties) {
        this(outboxRecordService, rabbitMqMessagePublisher, objectMapper, properties,
                newImmediateDispatchExecutor());
    }

    OutboxPollingPublisher(OutboxRecordService outboxRecordService,
                           RabbitMqMessagePublisher rabbitMqMessagePublisher,
                           ObjectMapper objectMapper,
                           ChatAgentMqProperties properties,
                           Executor immediateDispatchExecutor) {
        this.outboxRecordService = outboxRecordService;
        this.rabbitMqMessagePublisher = rabbitMqMessagePublisher;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.immediateDispatchExecutor = immediateDispatchExecutor;
    }

    @Scheduled(fixedDelayString = "${chatagent.mq.outbox.poll-interval-ms:2000}")
    public void publishDueRows() {
        LocalDateTime now = LocalDateTime.now();
        // claimBatch 会把记录从 PENDING 改成 CLAIMED，并写 claimedBy，避免多个实例重复发布同一行。
        for (MqOutbox outbox : outboxRecordService.claimBatch(claimedBy, now)) {
            try {
                rabbitMqMessagePublisher.publish(
                        outbox.getExchange(),
                        outbox.getRoutingKey(),
                        buildMessage(outbox),
                        outbox.getId()
                );
                if (!outboxRecordService.markSent(outbox)) {
                    // publish 已经成功，但 markSent 发生乐观锁冲突。
                    // 此时不能简单重试发布，否则可能重复投递；所以异步把该行标记为 DISCARDED。
                    log.error("Outbox markSent conflict detected after successful publish, scheduling discard: id={}", outbox.getId());
                    outboxRecordService.scheduleDiscardedConflict(outbox);
                    continue;
                }
                log.info("Outbox row published successfully: id={}, exchange={}, routingKey={}",
                        outbox.getId(), outbox.getExchange(), outbox.getRoutingKey());
            } catch (Exception e) {
                // 只有“没确认投递成功”的异常才走 outbox publish retry。
                // 如果 RabbitMQ 已经 ack，就不应该把同一条 outbox 再发布一次。
                log.warn("Outbox publish failed: id={}, exchange={}, routingKey={}, error={}",
                        outbox.getId(), outbox.getExchange(), outbox.getRoutingKey(), e.getMessage());
                outboxRecordService.markPublishFailure(outbox, abbreviateError(e), LocalDateTime.now());
            }
        }
    }

    @Scheduled(fixedDelayString = "${chatagent.mq.outbox.cleanup-interval-ms:86400000}")
    public void cleanupSentRows() {
        // SENT 行只用于审计/排查，保留一段时间后可以清理，避免 outbox 表无限增长。
        LocalDateTime cutoff = LocalDateTime.now().minusDays(properties.getOutbox().getCleanupRetentionDays());
        int deleted = outboxRecordService.cleanupOlderSentRows(cutoff);
        if (deleted > 0) {
            log.info("Outbox cleanup removed sent rows: count={}, cutoff={}", deleted, cutoff);
        }
    }

    /**
     * 请求尽快执行一次投递。事务提交后调用；只做触发，不直接发布。
     *
     * 真正的 claim/publish/markSent 仍由 {@link #publishDueRows()} 独占负责；
     * 并发触发通过 pending/running 合并，保证最多只有一个 drain 任务在跑，
     * 定时轮询仍是进程重启、拒绝提交等场景的兜底通道。
     */
    public void triggerImmediatePublish() {
        immediateDispatchPending.set(true);
        if (immediateDispatchRunning.compareAndSet(false, true)) {
            submitImmediateDispatch();
        }
    }

    @PreDestroy
    public void destroy() {
        if (immediateDispatchExecutor instanceof ExecutorService executorService) {
            executorService.shutdownNow();
        }
    }

    private void submitImmediateDispatch() {
        try {
            immediateDispatchExecutor.execute(this::drainPendingImmediateDispatch);
        } catch (RejectedExecutionException e) {
            // 关闭期间拒绝任务要复位 running；剩余 pending 交给定时轮询或下次进程启动恢复。
            immediateDispatchRunning.set(false);
            log.warn("Immediate outbox dispatch rejected because the dispatch executor is shutting down; "
                    + "the scheduled outbox poller remains the fallback");
        }
    }

    private void drainPendingImmediateDispatch() {
        try {
            while (immediateDispatchPending.getAndSet(false)) {
                publishDueRows();
            }
        } catch (Exception e) {
            log.warn("Immediate outbox dispatch failed; the scheduled outbox poller will retry: error={}",
                    e.getMessage());
        } finally {
            immediateDispatchRunning.set(false);
            // drain 期间又来了触发时，running 已复位，这里补提交一次，避免尾触发丢失。
            if (immediateDispatchPending.get() && immediateDispatchRunning.compareAndSet(false, true)) {
                submitImmediateDispatch();
            }
        }
    }

    private static ExecutorService newImmediateDispatchExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        return Executors.newFixedThreadPool(IMMEDIATE_DISPATCH_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "outbox-immediate-dispatch-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    private Message buildMessage(MqOutbox outbox) throws Exception {
        Map<String, Object> headers = objectMapper.readValue(outbox.getHeaders(), MAP_TYPE);
        // 投递前校验 header 契约，提前发现坏数据；否则 consumer 端才报错会更难追。
        MqMessageHeaders.fromMap(headers);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding(StandardCharsets.UTF_8.name());
        // headers 会成为 RabbitMQ MessageProperties 的 header，consumer 通过它恢复 MqMessageIdentity。
        headers.forEach(properties::setHeader);
        return MessageBuilder.withBody(outbox.getPayload().getBytes(StandardCharsets.UTF_8))
                .andProperties(properties)
                .build();
    }

    private String abbreviateError(Exception e) {
        String message = e == null ? null : e.getMessage();
        if (message == null || message.isBlank()) {
            return e == null ? "Unknown publish error" : e.getClass().getSimpleName();
        }
        return message.length() <= 800 ? message : message.substring(0, 800);
    }
}
