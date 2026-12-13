package com.yulong.chatagent.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics.Stage;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CapacityPoolSamplerTest {

    @TempDir
    Path directory;

    private final HikariDataSource source = mock(HikariDataSource.class);
    private final HikariPoolMXBean pool = mock(HikariPoolMXBean.class);
    private final ChatAgentMqProperties mq = new ChatAgentMqProperties();

    @AfterEach
    void clearCounters() {
        CapacityCallMetrics.reset();
    }

    @Test
    void bp05RequiresBothCapacityProfileAndExplicitEvidenceDirectory() {
        var runner = new ApplicationContextRunner().withUserConfiguration(CapacityPoolSampler.class);
        runner.withPropertyValues("spring.profiles.active=capacity-test")
                .run(context -> assertThat(context).doesNotHaveBean(CapacityPoolSampler.class));
        runner.withPropertyValues("capacity.evidence-dir=" + directory)
                .run(context -> assertThat(context).doesNotHaveBean(CapacityPoolSampler.class));
    }

    @Test
    void bp05WritesOnlyWhitelistedPoolAndStageFactsUntilShutdown() throws Exception {
        CountDownLatch secondSample = new CountDownLatch(2);
        when(source.getHikariPoolMXBean()).thenReturn(pool);
        when(source.getMaximumPoolSize()).thenReturn(12);
        when(pool.getActiveConnections()).thenAnswer(invocation -> {
            secondSample.countDown();
            return 4;
        });
        when(pool.getIdleConnections()).thenReturn(6);
        when(pool.getThreadsAwaitingConnection()).thenReturn(2);
        mq.getOutbox().setCleanupRetentionDays(3);
        CapacityCallMetrics.reset();
        CapacityCallMetrics.record(Stage.PLANNING, 123_456L);
        CapacityCallMetrics.record(Stage.DECISION, 2_345_678L);
        CapacityCallMetrics.record(Stage.FINAL_GENERATION, 5_654_321L);
        var sampler = new CapacityPoolSampler(source, mq, directory.toString());
        try {
            sampler.run(null);
            CapacityCallMetrics.record(Stage.PLANNING, 1_000_001L);
            assertThat(secondSample.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            sampler.stop();
        }
        Path file = directory.resolve("pool.jsonl");
        List<String> rows = Files.readAllLines(file);
        assertThat(rows).hasSizeGreaterThanOrEqualTo(2);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode first = mapper.readTree(rows.get(0));
        assertThat(first.get("timestampMs").asLong()).isPositive();
        assertThat(first).isEqualTo(mapper.readTree("""
                {"timestampMs":%d,"active":4,"idle":6,"pending":2,"max":12,
                 "plannerCalls":1,"decisionCalls":1,"finalCalls":1,"plannerNanos":123456,
                 "decisionNanos":2345678,"finalNanos":5654321,"retentionDays":3}
                """.formatted(first.get("timestampMs").asLong())));
        JsonNode second = mapper.readTree(rows.get(1));
        assertThat(second.get("timestampMs").asLong()).isGreaterThan(first.get("timestampMs").asLong());
        assertThat(second.get("plannerCalls").asLong()).isEqualTo(2);
        assertThat(second.get("plannerNanos").asLong()).isEqualTo(1_123_457L);
        Thread.sleep(1_100);
        assertThat(Files.readAllLines(file)).isEqualTo(rows);
    }

    @Test
    void bp05RejectsAbsentPoolUnsafeRetentionAndReusedEvidence() throws Exception {
        var sampler = new CapacityPoolSampler(source, mq, directory.toString());
        try {
            assertThatThrownBy(() -> sampler.run(null)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Hikari");
            when(source.getHikariPoolMXBean()).thenReturn(pool);
            mq.getOutbox().setCleanupRetentionDays(0);
            assertThatThrownBy(() -> sampler.run(null)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("retention");
            mq.getOutbox().setCleanupRetentionDays(1);
            Path existing = Files.writeString(directory.resolve("pool.jsonl"), "previous");
            assertThatThrownBy(() -> sampler.run(null)).isInstanceOf(FileAlreadyExistsException.class);
            assertThat(Files.readString(existing)).isEqualTo("previous");
        } finally {
            sampler.stop();
        }
    }
}
