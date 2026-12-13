package com.yulong.chatagent.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Configures Redis Pub/Sub to distribute SSE messages across nodes in a cluster.
 */
@Configuration
@Slf4j
public class RedisSseConfiguration {

    private static final String REDIS_CHANNEL = "chatagent:sse:broadcast";

    /**
     * Registers the SSE broadcast listener against the shared Redis channel so
     * messages published on any node are received cluster-wide.
     *
     * @param connectionFactory          Redis connection factory
     * @param sseMessageListenerAdapter  listener adapter bound to the SSE receiver
     * @return configured Redis message-listener container
     */
    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            MessageListenerAdapter sseMessageListenerAdapter,
            @Qualifier("sseRedisDispatchExecutor") ThreadPoolTaskExecutor sseRedisDispatchExecutor) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        // Redis Pub/Sub callbacks arrive on the listener's async executor. Pinning
        // dispatch to a single worker preserves the publish order of SSE frames
        // (e.g. AI_GENERATED_CONTENT immediately before AI_DONE) per stream.
        container.setTaskExecutor(sseRedisDispatchExecutor);
        container.addMessageListener(sseMessageListenerAdapter, new ChannelTopic(REDIS_CHANNEL));
        return container;
    }

    /**
     * Dedicated single-threaded executor for Redis SSE dispatch. Core and max
     * pool sizes are both one with an unbounded queue so broadcasts that arrive
     * on any node are delivered to local emitters in strict FIFO publish order.
     *
     * @return dispatch executor bound to {@link #redisMessageListenerContainer}
     */
    @Bean(name = "sseRedisDispatchExecutor")
    public ThreadPoolTaskExecutor sseRedisDispatchExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("sse-redis-dispatch-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setDaemon(true);
        executor.initialize();
        return executor;
    }

    /**
     * Dedicated per-{@code streamKey} ordered dispatcher used by the receiver.
     * Redis Pub/Sub callbacks still arrive on the single-threaded container
     * executor in publish order; each callback is then routed to one of eight
     * single-threaded shards keyed by the stream key. Frames for the same
     * stream key stay FIFO while unrelated streams no longer block each other.
     *
     * @return sharded dispatcher owned by the application context
     */
    @Bean
    public SseShardedDispatcher sseShardedDispatcher() {
        return new SseShardedDispatcher();
    }

    /**
     * Wraps the {@link SseMessageReceiver} so Redis messages are dispatched to
     * its {@code receive} method.
     *
     * @param receiver SSE broadcast receiver
     * @return listener adapter bound to the receiver
     */
    @Bean
    public MessageListenerAdapter sseMessageListenerAdapter(
            SseMessageReceiver receiver) {
        // We use a dedicated receiver instead of calling SseService directly
        // to handle deserialization and node-local delivery logic cleanly.
        return new MessageListenerAdapter(receiver, "receive");
    }

    /**
     * Creates the broadcast receiver that deserializes payloads and forwards
     * them to local SSE emitters through the sharded dispatcher.
     *
     * @param sseService         local SSE delivery service
     * @param objectMapper       JSON mapper for broadcast payloads
     * @param shardedDispatcher  per-stream ordered dispatcher
     * @return SSE message receiver
     */
    @Bean
    public SseMessageReceiver sseMessageReceiver(SseService sseService,
                                                 ObjectMapper objectMapper,
                                                 SseShardedDispatcher shardedDispatcher) {
        return new SseMessageReceiver(sseService, objectMapper, shardedDispatcher);
    }

    /**
     * Redis Pub/Sub listener that deserializes broadcast payloads and delivers
     * them to the local SSE emitters that own the matching stream key.
     */
    @Slf4j
    public static class SseMessageReceiver {
        private final SseService sseService;
        private final ObjectMapper objectMapper;
        private final SseShardedDispatcher shardedDispatcher;

        public SseMessageReceiver(SseService sseService,
                                  ObjectMapper objectMapper,
                                  SseShardedDispatcher shardedDispatcher) {
            this.sseService = sseService;
            this.objectMapper = objectMapper;
            this.shardedDispatcher = shardedDispatcher;
        }

        /**
         * Convenience constructor that owns a private sharded dispatcher.
         *
         * @param sseService   local SSE delivery service
         * @param objectMapper JSON mapper for broadcast payloads
         */
        public SseMessageReceiver(SseService sseService, ObjectMapper objectMapper) {
            this(sseService, objectMapper, new SseShardedDispatcher());
        }

        /**
         * Handles a raw broadcast message by parsing it and triggering local
         * delivery when the owning emitter lives on this node.
         *
         * @param message serialized {@link DefaultSseService.BroadcastPayload}
         */
        public void receive(String message) {
            try {
                // The broadcast payload is serialized as a JSON string in DefaultSseService.
                DefaultSseService.BroadcastPayload payload = objectMapper.readValue(
                        message, DefaultSseService.BroadcastPayload.class);

                if (payload != null && payload.streamKey() != null) {
                    // Parse on the serialized container thread, then hand off to the
                    // stream key's shard so per-stream order is preserved without
                    // letting one slow stream block unrelated streams.
                    shardedDispatcher.dispatch(
                            payload.streamKey(),
                            () -> sseService.deliverLocal(payload.streamKey(), payload.message()));
                }
            } catch (Exception e) {
                log.error("Failed to parse and deliver broadcast SSE message: {}", message, e);
            }
        }
    }

    /**
     * Routes SSE deliveries to {@value #SHARD_COUNT} single-threaded shards keyed
     * by {@code streamKey}. Tasks for one stream key always run on the same shard
     * and therefore in submission order, while disjoint stream keys can progress
     * concurrently on different shards.
     */
    @Slf4j
    public static class SseShardedDispatcher implements DisposableBean {

        static final int SHARD_COUNT = 8;

        private final ExecutorService[] shards;

        public SseShardedDispatcher() {
            this.shards = new ExecutorService[SHARD_COUNT];
            for (int i = 0; i < SHARD_COUNT; i++) {
                int shardIndex = i;
                shards[i] = Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "sse-shard-" + shardIndex);
                    thread.setDaemon(true);
                    return thread;
                });
            }
        }

        /**
         * Submits a delivery task to the shard that owns {@code streamKey}.
         *
         * @param streamKey stream key that determines the target shard
         * @param task      delivery task to run on the shard
         */
        public void dispatch(String streamKey, Runnable task) {
            shards[Math.floorMod(streamKey.hashCode(), SHARD_COUNT)].execute(task);
        }

        @Override
        public void destroy() {
            for (ExecutorService shard : shards) {
                shard.shutdownNow();
            }
            log.debug("SSE sharded dispatcher stopped {} shards", SHARD_COUNT);
        }
    }
}
