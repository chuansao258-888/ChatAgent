package com.yulong.chatagent.config;

import com.yulong.chatagent.trace.TraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ExecutorConfigurationSupport;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncConfigExecutorTest {

    private final AsyncConfig config = new AsyncConfig();

    @BeforeEach
    @AfterEach
    void clearTraceContext() {
        TraceContext.clear();
    }

    @Test
    void taskExecutor_exposesExpectedSizingAndGracefulShutdown() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) config.taskExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(4);
            assertThat(executor.getMaxPoolSize()).isEqualTo(16);
            assertThat(executor.getQueueCapacity()).isEqualTo(32);
            // Spring exposes no getter for the shutdown policy; the Boot version is pinned.
            assertThat(readConfigurationField(executor, "waitForTasksToCompleteOnShutdown")).isEqualTo(true);
            assertThat(readConfigurationField(executor, "awaitTerminationMillis")).isEqualTo(15_000L);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void taskExecutor_usesExpectedThreadNamePrefixAndPropagatesTraceId() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) config.taskExecutor();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> workerThreadName = new AtomicReference<>();
        AtomicReference<String> workerTraceId = new AtomicReference<>();
        try {
            TraceContext.setTraceId("trace-p3-a1");
            executor.execute(() -> {
                workerThreadName.set(Thread.currentThread().getName());
                workerTraceId.set(TraceContext.getTraceId());
                latch.countDown();
            });

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(workerThreadName.get()).startsWith("async-event-");
            assertThat(workerTraceId.get()).isEqualTo("trace-p3-a1");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void taskExecutor_waitsForInFlightTaskOnShutdown() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) config.taskExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch shutdownReturned = new CountDownLatch(1);
        AtomicBoolean taskCompleted = new AtomicBoolean(false);
        AtomicReference<Throwable> taskFailure = new AtomicReference<>();
        Thread shutdownThread = new Thread(() -> {
            executor.shutdown();
            shutdownReturned.countDown();
        }, "p3-a1-shutdown");
        try {
            executor.execute(() -> {
                started.countDown();
                try {
                    release.await();
                    taskCompleted.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    taskFailure.set(e);
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            shutdownThread.start();
            assertThat(shutdownReturned.await(300, TimeUnit.MILLISECONDS))
                    .as("shutdown must wait for an in-flight task rather than interrupting it")
                    .isFalse();

            release.countDown();
            assertThat(shutdownReturned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(taskFailure.get()).isNull();
            assertThat(taskCompleted).isTrue();
        } finally {
            release.countDown();
            shutdownThread.join(5_000L);
            executor.shutdown();
        }
    }

    @Test
    void summaryExecutor_exposesExpectedSizingAndThreadNamePrefix() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) config.summaryExecutor();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> workerThreadName = new AtomicReference<>();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getMaxPoolSize()).isEqualTo(2);
            assertThat(executor.getQueueCapacity()).isEqualTo(8);

            executor.execute(() -> {
                workerThreadName.set(Thread.currentThread().getName());
                latch.countDown();
            });

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(workerThreadName.get()).startsWith("summary-task-");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void asyncConfig_noLongerDeclaresModelStreamExecutor() {
        assertThatThrownBy(() -> AsyncConfig.class.getMethod("modelStreamExecutor"))
                .isInstanceOf(NoSuchMethodException.class);
    }

    private static Object readConfigurationField(ThreadPoolTaskExecutor executor, String fieldName) throws Exception {
        Field field = ExecutorConfigurationSupport.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(executor);
    }
}