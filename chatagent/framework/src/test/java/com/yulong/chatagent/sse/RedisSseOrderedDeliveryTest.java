package com.yulong.chatagent.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class RedisSseOrderedDeliveryTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String STREAM_KEY = "stream-ordered-delivery";
    private static final int PAIR_COUNT = 200;
    private static final long AWAIT_SECONDS = 30;

    private final RedisSseConfiguration configuration = new RedisSseConfiguration();

    @Test
    void dispatchExecutor_isSingleThreadedWithDedicatedPrefix() {
        ThreadPoolTaskExecutor executor = configuration.sseRedisDispatchExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getMaxPoolSize()).isEqualTo(1);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("sse-redis-dispatch-");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void listenerContainer_isBoundToDispatchExecutorNotSimpleAsync() throws Exception {
        ThreadPoolTaskExecutor executor = configuration.sseRedisDispatchExecutor();
        RedisSseConfiguration.SseShardedDispatcher dispatcher = configuration.sseShardedDispatcher();
        try {
            MessageListenerAdapter adapter = configuration.sseMessageListenerAdapter(
                    configuration.sseMessageReceiver(mock(SseService.class), JSON, dispatcher));

            RedisMessageListenerContainer container = configuration.redisMessageListenerContainer(
                    mock(RedisConnectionFactory.class), adapter, executor);

            Object boundExecutor = readField(container, "taskExecutor");

            assertThat(boundExecutor).isSameAs(executor);
            assertThat(boundExecutor).isNotInstanceOf(SimpleAsyncTaskExecutor.class);
        } finally {
            dispatcher.destroy();
            executor.shutdown();
        }
    }

    @Test
    void dispatch_preservesStrictPublishOrderForContentDonePairs() throws Exception {
        ThreadPoolTaskExecutor executor = configuration.sseRedisDispatchExecutor();
        List<Map<String, Object>> received = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch delivered = new CountDownLatch(PAIR_COUNT * 2);

        SseService sseService = mock(SseService.class);
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> message = (Map<String, Object>) invocation.getArgument(1);
            received.add(message);
            delivered.countDown();
            return null;
        }).when(sseService).deliverLocal(anyString(), any());

        RedisSseConfiguration.SseShardedDispatcher dispatcher = configuration.sseShardedDispatcher();
        RedisSseConfiguration.SseMessageReceiver receiver =
                configuration.sseMessageReceiver(sseService, JSON, dispatcher);

        List<String> expectedOrder = new ArrayList<>(PAIR_COUNT * 2);
        boolean allDelivered;
        try {
            for (int i = 0; i < PAIR_COUNT; i++) {
                submit(executor, receiver, expectedOrder, i, "AI_GENERATED_CONTENT");
                submit(executor, receiver, expectedOrder, i, "AI_DONE");
            }
            allDelivered = delivered.await(AWAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            dispatcher.destroy();
            executor.shutdown();
        }

        assertThat(allDelivered)
                .as("all %d broadcasts delivered before timeout", PAIR_COUNT * 2)
                .isTrue();

        List<String> actualOrder = new ArrayList<>(received.size());
        for (Map<String, Object> message : received) {
            actualOrder.add(message.get("type") + ":" + message.get("seq"));
        }

        // Exact publish order across every pair, i.e. zero inversions.
        assertThat(actualOrder).containsExactlyElementsOf(expectedOrder);

        // Each AI_GENERATED_CONTENT_i is delivered immediately before AI_DONE_i.
        for (int i = 0; i < PAIR_COUNT; i++) {
            assertThat(received.get(2 * i))
                    .containsEntry("type", "AI_GENERATED_CONTENT")
                    .containsEntry("seq", i);
            assertThat(received.get(2 * i + 1))
                    .containsEntry("type", "AI_DONE")
                    .containsEntry("seq", i);
        }

        assertThat(executor.getThreadPoolExecutor().isShutdown()).isTrue();
    }

    @Test
    void crossStreamKeyIsolation_deliversUnrelatedStreamWhileBlocked() throws Exception {
        RedisSseConfiguration.SseShardedDispatcher dispatcher =
                configuration.sseShardedDispatcher();
        String[] keys = findTwoStreamKeysOnDifferentShards();
        String blockedKey = keys[0];
        String freeKey = keys[1];

        assertThat(Math.floorMod(blockedKey.hashCode(), 8))
                .as("fixture uses two stream keys routed to different shards")
                .isNotEqualTo(Math.floorMod(freeKey.hashCode(), 8));

        CountDownLatch blockedDeliveryStarted = new CountDownLatch(1);
        CountDownLatch releaseBlockedDelivery = new CountDownLatch(1);
        CountDownLatch freeDeliveryDone = new CountDownLatch(1);

        SseService sseService = mock(SseService.class);
        doAnswer(invocation -> {
            String streamKey = invocation.getArgument(0);
            if (blockedKey.equals(streamKey)) {
                blockedDeliveryStarted.countDown();
                releaseBlockedDelivery.await(AWAIT_SECONDS, TimeUnit.SECONDS);
            } else if (freeKey.equals(streamKey)) {
                freeDeliveryDone.countDown();
            }
            return null;
        }).when(sseService).deliverLocal(anyString(), any());

        RedisSseConfiguration.SseMessageReceiver receiver =
                configuration.sseMessageReceiver(sseService, JSON, dispatcher);

        boolean freeDeliveredWhileBlocked = false;
        try {
            receiver.receive(broadcastJson(blockedKey, "AI_GENERATED_CONTENT", 0));
            assertThat(blockedDeliveryStarted.await(2, TimeUnit.SECONDS))
                    .as("blocked shard began delivering the contended stream")
                    .isTrue();

            receiver.receive(broadcastJson(freeKey, "AI_GENERATED_CONTENT", 1));

            freeDeliveredWhileBlocked = freeDeliveryDone.await(2, TimeUnit.SECONDS);
        } finally {
            releaseBlockedDelivery.countDown();
        }

        assertThat(freeDeliveredWhileBlocked)
                .as("unrelated streamKey delivered within 2s while the blocked shard is held")
                .isTrue();

        dispatcher.destroy();

        ExecutorService[] shards = (ExecutorService[]) readField(dispatcher, "shards");
        assertThat(shards).hasSize(8);
        for (ExecutorService shard : shards) {
            assertThat(shard.isShutdown()).as("shard stopped on destroy").isTrue();
        }
    }

    private void submit(ThreadPoolTaskExecutor executor,
                        RedisSseConfiguration.SseMessageReceiver receiver,
                        List<String> expectedOrder,
                        int index,
                        String type) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        message.put("seq", index);

        String json;
        try {
            json = JSON.writeValueAsString(new DefaultSseService.BroadcastPayload(STREAM_KEY, message));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize broadcast payload", e);
        }

        expectedOrder.add(type + ":" + index);
        executor.execute(() -> receiver.receive(json));
    }

    private static String broadcastJson(String streamKey, String type, int seq) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        message.put("seq", seq);
        try {
            return JSON.writeValueAsString(
                    new DefaultSseService.BroadcastPayload(streamKey, message));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize broadcast payload", e);
        }
    }

    private static String[] findTwoStreamKeysOnDifferentShards() {
        int shardCount = RedisSseConfiguration.SseShardedDispatcher.SHARD_COUNT;
        String first = "stream-isolation-0";
        int firstShard = Math.floorMod(first.hashCode(), shardCount);
        for (int i = 1; i < 100; i++) {
            String candidate = "stream-isolation-" + i;
            if (Math.floorMod(candidate.hashCode(), shardCount) != firstShard) {
                return new String[] {first, candidate};
            }
        }
        throw new IllegalStateException("Unable to find two stream keys on different shards");
    }

    private static Object readField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}