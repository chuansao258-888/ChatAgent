package com.yulong.chatagent.ratelimit.capacity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.ratelimit.RateLimitFailurePolicy;
import com.yulong.chatagent.ratelimit.RateLimitMetricsRecorder;
import com.yulong.chatagent.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Opt-in local fault test; the owning runner is responsible for exclusive Docker access.
 *
 * <p>Hardening contract (BP-01): every Docker or Redis action targets ONLY the local docker
 * daemon (unix or npipe endpoint; nonlocal contexts and remote {@code DOCKER_HOST} overrides
 * are rejected) and ONLY the container identified by {@code CHATAGENT_LOAD_REDIS_CONTAINER_ID}
 * (full 64-char lowercase hex id, compose project {@code chatagent-loadtest}, service
 * {@code redis}, {@code 6379/tcp} bound exclusively to {@code 127.0.0.1:6379}) at
 * {@code 127.0.0.1:6379}, authenticated with {@code CHATAGENT_REDIS_PASSWORD}, with evidence
 * written only to an absolute local path. The run fails if the container is initially down or
 * the shared permit key is dirty; shared state is never deleted, and every spawned process is
 * time-bounded and destroyed in a finally block. The shared validation helpers are
 * package-private so {@code AgentRunFailureIsolationTest} can exercise them offline.</p>
 */
class AgentRunCapacityLimiterRedisFailureIT {

    private static final String REDIS_HOST = "127.0.0.1";
    private static final int REDIS_PORT = 6379;
    private static final Duration DOCKER_TIMEOUT = Duration.ofSeconds(30);

    @Test
    @SuppressWarnings("unchecked")
    void shouldApplyBothFailurePoliciesAndReturnToRedisAfterRecovery() throws Exception {
        Assumptions.assumeTrue(Boolean.parseBoolean(System.getenv("CHATAGENT_RUN_REDIS_FAILURE_IT")),
                "opt-in only; requires an exclusively owned, verified load-test redis container");
        String containerId = requireEnv("CHATAGENT_LOAD_REDIS_CONTAINER_ID");
        validateContainerId(containerId);
        String redisPassword = requireEnv("CHATAGENT_REDIS_PASSWORD");
        Path evidencePath = Path.of(requireEnv("CHATAGENT_REDIS_FAILURE_EVIDENCE"));
        assertThat(evidencePath.isAbsolute())
                .as("evidence target must be an absolute local path")
                .isTrue();

        // Only the local daemon may be addressed: reject DOCKER_HOST overrides and nonlocal contexts.
        validateLocalDockerEndpoint(System.getenv("DOCKER_HOST"));
        validateLocalDockerEndpoint(
                runDocker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}"));

        // Verify identity, labels and host binding before any Docker start/stop or Redis action.
        validateComposeLabels(
                inspect("{{index .Config.Labels \"com.docker.compose.project\"}}", containerId),
                inspect("{{index .Config.Labels \"com.docker.compose.service\"}}", containerId));
        validatePortsBinding(inspect("{{json .NetworkSettings.Ports}}", containerId), containerId);
        assertThat(inspect("{{.State.Running}}", containerId))
                .as("container must be running initially; this IT never starts a down container")
                .isEqualTo("true");

        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(1000)).shutdownTimeout(Duration.ZERO).build();
        RedisStandaloneConfiguration standalone =
                new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
        standalone.setPassword(redisPassword);
        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory(standalone, client);
        connectionFactory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();
        // Authenticating ping: fails fast on NOAUTH, a wrong password, or a non-local target.
        waitForRedis(redis);
        assertThat(redis.opsForZSet().zCard(AgentRunCapacityLimiter.ACTIVE_PERMITS_KEY))
                .as("shared permit key must be empty before the run; this IT never deletes shared state")
                .isEqualTo(0L);

        RateLimitProperties properties = new RateLimitProperties();
        properties.getAgentRun().setEnabled(true);
        properties.getAgentRun().setMaxConcurrency(3);
        properties.getAgentRun().setLocalCapacityOnRedisFailure(1);
        properties.getAgentRun().setPermitTtlMs(5_000L);
        properties.getAgentRun().setPermitRenewIntervalMs(1_000L);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<MeterRegistry> meterProvider = mock(ObjectProvider.class);
        when(meterProvider.getIfAvailable()).thenReturn(registry);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        AgentRunCapacityLimiter limiter = new AgentRunCapacityLimiter(
                properties, new RateLimitMetricsRecorder(meterProvider), redisProvider,
                scheduler, new Semaphore(1));

        boolean stoppedByTest = false;
        Permit localPermit = null;
        Permit recoveredPermit = null;
        try {
            Permit healthyPermit = proceed(limiter.tryAcquire(context("healthy")));
            healthyPermit.close();
            assertThat(redis.opsForZSet().zCard(AgentRunCapacityLimiter.ACTIVE_PERMITS_KEY)).isZero();

            containerAction("stop", containerId);
            stoppedByTest = true;
            localPermit = proceed(limiter.tryAcquire(context("local")));
            properties.getAgentRun().setRedisFailurePolicy(RateLimitFailurePolicy.FAIL_FAST);
            assertThat(limiter.tryAcquire(context("fail-fast")))
                    .isInstanceOf(CapacityGateResult.FailFast.class);

            containerAction("start", containerId);
            stoppedByTest = false;
            waitForRedis(redis);
            properties.getAgentRun().setRedisFailurePolicy(RateLimitFailurePolicy.LOCAL_CAP);
            for (int attempt = 0; attempt < 20 && recoveredPermit == null; attempt++) {
                CapacityGateResult result = limiter.tryAcquire(context("recovered-" + attempt));
                if (result instanceof CapacityGateResult.Proceed proceed && redisAllowed(registry) >= 2.0D) {
                    recoveredPermit = proceed.permit();
                } else {
                    Thread.sleep(200L);
                }
            }
            assertThat(recoveredPermit).isNotNull();
            recoveredPermit.close();
            recoveredPermit = null;
            assertThat(registry.find("chatagent.agent_run.capacity.acquire")
                    .tag("outcome", "fallback").tag("policy", "local_cap")
                    .counter().count()).isEqualTo(1.0D);
            assertThat(registry.find("chatagent.agent_run.capacity.acquire")
                    .tag("outcome", "denied").tag("policy", "fail_fast")
                    .counter().count()).isEqualTo(1.0D);

            Files.createDirectories(evidencePath.getParent());
            Files.writeString(evidencePath, """
                    {"schemaVersion":1,"healthyRedisAcquire":true,"localCapAcquire":true,"failFastDenied":true,"recoveredRedisAcquire":true,"existingLocalPermitHeldAcrossRecovery":true}
                    """);
        } finally {
            if (recoveredPermit != null) recoveredPermit.close();
            if (localPermit != null) localPermit.close();
            if (stoppedByTest) {
                containerAction("start", containerId);
                waitForRedis(redis);
            }
            assertThat(redis.opsForZSet().zCard(AgentRunCapacityLimiter.ACTIVE_PERMITS_KEY))
                    .as("all acquired permits must have been returned via close, never by deletion")
                    .isZero();
            limiter.shutdown();
            scheduler.shutdownNow();
            connectionFactory.destroy();
        }
    }

    static void validateContainerId(String containerId) {
        assertThat(containerId)
                .as("the load-test redis container must be named by a full 64-char lowercase hex id")
                .isNotBlank()
                .matches("^[0-9a-f]{64}$");
    }

    static void validateComposeLabels(String project, String service) {
        assertThat(project)
                .as("container must belong to compose project chatagent-loadtest")
                .isEqualTo("chatagent-loadtest");
        assertThat(service)
                .as("container must run the redis service")
                .isEqualTo("redis");
    }

    static void validateLocalDockerEndpoint(String endpoint) {
        String normalized = endpoint == null ? "" : endpoint.trim().toLowerCase(Locale.ROOT);
        assertThat(normalized.isBlank()
                || normalized.startsWith("unix://")
                || normalized.startsWith("npipe://"))
                .as("docker endpoint %s must be the local daemon over a unix or npipe socket; "
                        + "nonlocal contexts and remote DOCKER_HOST overrides are rejected", endpoint)
                .isTrue();
    }

    static void validatePortsBinding(String portsJson, String containerId) throws IOException {
        JsonNode ports = new ObjectMapper().readTree(portsJson);
        assertThat(ports.isObject())
                .as("NetworkSettings.Ports of %s must be a JSON object", containerId)
                .isTrue();
        List<String> published = new ArrayList<>();
        ports.fieldNames().forEachRemaining(published::add);
        assertThat(published)
                .as("only 6379/tcp may be published to the host by %s", containerId)
                .containsExactly("6379/tcp");
        JsonNode bindings = ports.get("6379/tcp");
        assertThat(bindings != null && bindings.isArray() && bindings.size() == 1)
                .as("6379/tcp of %s must carry exactly one host binding", containerId)
                .isTrue();
        JsonNode binding = bindings.get(0);
        assertThat(binding.path("HostIp").asText())
                .as("6379/tcp of %s must be bound to the loopback address only", containerId)
                .isEqualTo("127.0.0.1");
        assertThat(binding.path("HostPort").asText())
                .as("6379/tcp of %s must be bound exclusively to host port 6379", containerId)
                .isEqualTo("6379");
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        assertThat(value)
                .as("owning runner must provide %s", name)
                .isNotBlank();
        return value;
    }

    private static double redisAllowed(SimpleMeterRegistry registry) {
        var counter = registry.find("chatagent.agent_run.capacity.acquire")
                .tag("outcome", "allowed").tag("policy", "redis").counter();
        return counter == null ? 0.0D : counter.count();
    }

    private static AgentRunCapacityLimiter.PermitContext context(String suffix) {
        return AgentRunCapacityLimiter.PermitContext.forTask(
                "redis-failure-it", "event-" + suffix, "turn-" + suffix);
    }

    private static Permit proceed(CapacityGateResult result) {
        assertThat(result).isInstanceOf(CapacityGateResult.Proceed.class);
        return ((CapacityGateResult.Proceed) result).permit();
    }

    private static String inspect(String template, String containerId) throws Exception {
        return runDocker("container", "inspect", "-f", template, containerId);
    }

    private static void containerAction(String action, String containerId) throws Exception {
        runDocker("container", action, containerId);
    }

    private static String runDocker(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        // Output is a single short inspect field, so it cannot fill the pipe buffer;
        // waiting first and reading after is deadlock-free without a pump thread.
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(DOCKER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new AssertionError("docker command timed out: " + String.join(" ", args));
            }
            String output;
            try (InputStream stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
            assertThat(process.exitValue())
                    .as("docker %s failed: %s", String.join(" ", args), output)
                    .isZero();
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    private static void waitForRedis(StringRedisTemplate redis) throws Exception {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 30; attempt++) {
            try {
                redis.getConnectionFactory().getConnection().ping();
                return;
            } catch (RuntimeException exception) {
                last = exception;
                Thread.sleep(200L);
            }
        }
        throw new IllegalStateException("Redis did not recover or authenticate", last);
    }
}
