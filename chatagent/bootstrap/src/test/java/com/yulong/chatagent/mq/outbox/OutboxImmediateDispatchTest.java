package com.yulong.chatagent.mq.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.mq.support.MqMessageHeaders;
import com.yulong.chatagent.mq.support.MqMessageIdentity;
import com.yulong.chatagent.mq.support.RabbitMqMessagePublisher;
import com.yulong.chatagent.support.persistence.entity.MqOutbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxImmediateDispatchTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void shouldDeferImmediateDispatchUntilAfterCommit() {
        OutboxPollingPublisher pollingPublisher = mock(OutboxPollingPublisher.class);
        OutboxEventPublisher publisher = publisherWithInsertedRows(1, pollingPublisher);

        TransactionSynchronizationManager.initSynchronization();
        publisher.publish("agent.run", "chat.direct", "agent.run",
                Map.of("sessionId", "session-1"), identity("event-1", "key-1"));

        verify(pollingPublisher, never()).triggerImmediatePublish();

        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(TransactionSynchronization::afterCommit);

        verify(pollingPublisher).triggerImmediatePublish();
    }

    @Test
    void shouldNotDispatchWhenTransactionRollsBack() {
        OutboxPollingPublisher pollingPublisher = mock(OutboxPollingPublisher.class);
        OutboxEventPublisher publisher = publisherWithInsertedRows(1, pollingPublisher);

        TransactionSynchronizationManager.initSynchronization();
        publisher.publish("agent.run", "chat.direct", "agent.run",
                Map.of("sessionId", "session-1"), identity("event-1", "key-1"));

        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(synchronization ->
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(pollingPublisher, never()).triggerImmediatePublish();
    }

    @Test
    void shouldDispatchImmediatelyOutsideTransactionAndSkipDuplicates() {
        OutboxRepository outboxRepository = mock(OutboxRepository.class);
        when(outboxRepository.insert(any(MqOutbox.class))).thenReturn(1, 0);
        OutboxPollingPublisher pollingPublisher = mock(OutboxPollingPublisher.class);
        OutboxEventPublisher publisher = new OutboxEventPublisher(
                outboxRepository, OBJECT_MAPPER, new ChatAgentMqProperties(),
                providerOf(pollingPublisher));

        assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();

        publisher.publish("agent.run", "chat.direct", "agent.run",
                Map.of("sessionId", "session-1"), identity("event-1", "key-1"));
        verify(pollingPublisher).triggerImmediatePublish();

        publisher.publish("agent.run", "chat.direct", "agent.run",
                Map.of("sessionId", "session-1"), identity("event-2", "key-1"));

        verify(pollingPublisher, times(1)).triggerImmediatePublish();
    }

    @Test
    void shouldCoalesceConcurrentTriggersWithoutLosingTrailingTrigger() throws Exception {
        OutboxRecordService outboxRecordService = mock(OutboxRecordService.class);
        RabbitMqMessagePublisher rabbitMqMessagePublisher = mock(RabbitMqMessagePublisher.class);
        ExecutorService dispatchExecutor = newSingleDispatcher("outbox-immediate-dispatch-test");
        OutboxPollingPublisher publisher = new OutboxPollingPublisher(
                outboxRecordService, rabbitMqMessagePublisher, OBJECT_MAPPER,
                new ChatAgentMqProperties(), dispatchExecutor);
        MqOutbox row = sampleOutbox();

        AtomicInteger drainCalls = new AtomicInteger();
        CountDownLatch firstDrainStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstDrain = new CountDownLatch(1);
        CountDownLatch secondDrainFinished = new CountDownLatch(1);
        when(outboxRecordService.claimBatch(anyString(), any(LocalDateTime.class))).thenAnswer(invocation -> {
            int call = drainCalls.incrementAndGet();
            if (call == 1) {
                firstDrainStarted.countDown();
                if (!releaseFirstDrain.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("first drain was not released");
                }
                return List.of(row);
            }
            secondDrainFinished.countDown();
            return List.of();
        });
        when(outboxRecordService.markSent(row)).thenReturn(true);

        ExecutorService triggerers = Executors.newFixedThreadPool(8);
        try {
            publisher.triggerImmediatePublish();
            assertThat(firstDrainStarted.await(5, TimeUnit.SECONDS)).isTrue();

            CountDownLatch triggersDone = new CountDownLatch(20);
            for (int i = 0; i < 20; i++) {
                triggerers.execute(() -> {
                    publisher.triggerImmediatePublish();
                    triggersDone.countDown();
                });
            }
            assertThat(triggersDone.await(5, TimeUnit.SECONDS)).isTrue();

            releaseFirstDrain.countDown();
            assertThat(secondDrainFinished.await(5, TimeUnit.SECONDS)).isTrue();

            verify(rabbitMqMessagePublisher, timeout(2000).times(1)).publish(
                    eq(row.getExchange()), eq(row.getRoutingKey()), any(), eq(row.getId()));
            verify(outboxRecordService, timeout(2000).times(1)).markSent(row);
            assertThat(drainCalls.get()).isEqualTo(2);
        } finally {
            releaseFirstDrain.countDown();
            triggerers.shutdownNow();
            publisher.destroy();
        }
    }

    @Test
    void shouldShutDownDispatchExecutorOnDestroy() {
        OutboxRecordService outboxRecordService = mock(OutboxRecordService.class);
        RabbitMqMessagePublisher rabbitMqMessagePublisher = mock(RabbitMqMessagePublisher.class);
        when(outboxRecordService.claimBatch(anyString(), any(LocalDateTime.class))).thenReturn(List.of());
        ExecutorService dispatchExecutor = newSingleDispatcher("outbox-immediate-dispatch-test");
        OutboxPollingPublisher publisher = new OutboxPollingPublisher(
                outboxRecordService, rabbitMqMessagePublisher, OBJECT_MAPPER,
                new ChatAgentMqProperties(), dispatchExecutor);

        publisher.triggerImmediatePublish();
        verify(outboxRecordService, timeout(2000)).claimBatch(anyString(), any(LocalDateTime.class));

        publisher.destroy();
        assertThat(dispatchExecutor.isShutdown()).isTrue();
    }

    @Test
    void shouldRejectImmediateDispatchSafelyAfterExecutorShutdown() {
        OutboxRecordService outboxRecordService = mock(OutboxRecordService.class);
        RabbitMqMessagePublisher rabbitMqMessagePublisher = mock(RabbitMqMessagePublisher.class);
        ExecutorService dispatchExecutor = newSingleDispatcher("outbox-immediate-dispatch-test");
        dispatchExecutor.shutdownNow();
        OutboxPollingPublisher publisher = new OutboxPollingPublisher(
                outboxRecordService, rabbitMqMessagePublisher, OBJECT_MAPPER,
                new ChatAgentMqProperties(), dispatchExecutor);

        publisher.triggerImmediatePublish();

        verify(outboxRecordService, after(200).never()).claimBatch(anyString(), any(LocalDateTime.class));
        publisher.destroy();
    }

    private OutboxEventPublisher publisherWithInsertedRows(int insertedRows,
                                                          OutboxPollingPublisher pollingPublisher) {
        OutboxRepository outboxRepository = mock(OutboxRepository.class);
        when(outboxRepository.insert(any(MqOutbox.class))).thenReturn(insertedRows);
        return new OutboxEventPublisher(
                outboxRepository, OBJECT_MAPPER, new ChatAgentMqProperties(),
                providerOf(pollingPublisher));
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<OutboxPollingPublisher> providerOf(OutboxPollingPublisher pollingPublisher) {
        ObjectProvider<OutboxPollingPublisher> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(pollingPublisher);
        return provider;
    }

    private ExecutorService newSingleDispatcher(String threadName) {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    private MqMessageIdentity identity(String eventId, String idempotencyKey) {
        return new MqMessageIdentity(eventId, idempotencyKey, "trace-1", "agent.run", null,
                "chat.direct", "agent.run", Instant.parse("2026-12-14T00:00:00Z"), 0, null, null);
    }

    private MqOutbox sampleOutbox() throws Exception {
        return MqOutbox.builder()
                .id("outbox-immediate-1")
                .eventType("agent.run")
                .exchange("chat.direct")
                .routingKey("agent.run")
                .payload("{\"sessionId\":\"session-1\"}")
                .headers(OBJECT_MAPPER.writeValueAsString(
                        MqMessageHeaders.toMap(identity("event-1", "key-1"))))
                .status("CLAIMED")
                .retryCount(0)
                .version(1)
                .createdAt(LocalDateTime.now())
                .build();
    }
}
