package com.yulong.chatagent.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics.Stage;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics.Stat;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** BP-05 records process-local observations without acquiring a database connection. */
@Slf4j
@Component
@Profile("capacity-test")
@ConditionalOnProperty(name = "capacity.evidence-dir")
final class CapacityPoolSampler implements ApplicationRunner {

    private static final Stat ZERO = new Stat(0, 0);

    private final HikariDataSource source;
    private final ChatAgentMqProperties mq;
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "capacity-pool-sampler");
        thread.setDaemon(true);
        return thread;
    });

    CapacityPoolSampler(DataSource source, ChatAgentMqProperties mq,
                        @Value("${capacity.evidence-dir}") String directory) {
        if (!(source instanceof HikariDataSource hikari)) {
            throw new IllegalStateException("Capacity sampling requires Hikari");
        }
        Path path = Path.of(directory);
        if (!path.isAbsolute() || !Files.isDirectory(path)) {
            throw new IllegalArgumentException("Capacity evidence requires an existing absolute directory");
        }
        this.source = hikari;
        this.mq = mq;
        this.file = path.resolve("pool.jsonl");
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        HikariPoolMXBean pool = source.getHikariPoolMXBean();
        if (pool == null) {
            throw new IllegalStateException("Hikari pool is unavailable for sampling");
        }
        if (mq.getOutbox().getCleanupRetentionDays() < 1) {
            throw new IllegalStateException("Outbox retention must cover at least one day");
        }
        Files.createFile(file);
        sample(pool);
        executor.scheduleAtFixedRate(() -> {
            try {
                sample(pool);
            } catch (IOException | RuntimeException ex) {
                // Stop permanently. The runner rejects incomplete time coverage.
                log.error("BP-05 capacity sampling stopped ({})", ex.getClass().getSimpleName());
                executor.shutdown();
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private void sample(HikariPoolMXBean pool) throws IOException {
        Map<Stage, Stat> stats = CapacityCallMetrics.snapshot();
        Stat planning = stats.getOrDefault(Stage.PLANNING, ZERO);
        Stat decision = stats.getOrDefault(Stage.DECISION, ZERO);
        Stat generation = stats.getOrDefault(Stage.FINAL_GENERATION, ZERO);
        Sample row = new Sample(System.currentTimeMillis(), pool.getActiveConnections(),
                pool.getIdleConnections(), pool.getThreadsAwaitingConnection(), source.getMaximumPoolSize(),
                planning.count(), decision.count(), generation.count(),
                planning.totalNanos(), decision.totalNanos(), generation.totalNanos(),
                mq.getOutbox().getCleanupRetentionDays());
        Files.writeString(file, mapper.writeValueAsString(row) + "\n", StandardOpenOption.APPEND);
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record Sample(long timestampMs, int active, int idle, int pending, int max,
                          long plannerCalls, long decisionCalls, long finalCalls,
                          long plannerNanos, long decisionNanos, long finalNanos, int retentionDays) {
    }
}
