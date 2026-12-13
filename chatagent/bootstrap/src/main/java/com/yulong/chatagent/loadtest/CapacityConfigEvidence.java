package com.yulong.chatagent.loadtest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.ratelimit.RateLimitProperties;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * BP-01 capacity-test configuration snapshot runner (env isolation evidence).
 *
 * <p>Registered only under {@code capacity-test}. At startup it fails closed when the
 * profile is not exclusive, the stub model beans are absent, any provider or local
 * infrastructure endpoint leaves loopback or uses a non-standard infrastructure port
 * (including env-style provider overrides, redirect or proxy configuration), the test
 * placeholder credential is missing or replaced by a real key, more than one rate
 * limiter is active, or a baseline switch/latency value is unsafe. On success it
 * cross-checks the snapshot against the real bound configuration beans and the Hikari
 * pool, then logs exactly one whitelisted line:
 * {@code BP_CAPACITY_CONFIG {single-line Jackson JSON}}. The snapshot never contains
 * URLs, endpoints or credentials; violation messages never contain secret values.</p>
 */
@Slf4j
@Profile("capacity-test")
@Component
public class CapacityConfigEvidence implements ApplicationRunner {

    static final String LOG_TAG = "BP_CAPACITY_CONFIG";
    static final String PLACEHOLDER_API_KEY = "REDACTED_API_KEY";
    private static final List<String> PROVIDERS =
            List.of("spring.ai.anthropic", "spring.ai.deepseek", "spring.ai.openai");

    private final ConfigurableEnvironment environment;
    private final ApplicationContext applicationContext;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CapacityConfigEvidence(ConfigurableEnvironment environment, ApplicationContext applicationContext) {
        this.environment = environment;
        this.applicationContext = applicationContext;
    }

    @Override
    public void run(ApplicationArguments args) {
        String snapshot = captureSnapshot();
        verifyBoundBeans(snapshot);
        log.info("{} {}", LOG_TAG, snapshot);
    }

    public String captureSnapshot() {
        List<String> violations = new ArrayList<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();

        String[] profiles = environment.getActiveProfiles();
        if (profiles.length != 1 || !"capacity-test".equals(profiles[0])) {
            violations.add("active profiles must be exactly [capacity-test], found " + Arrays.toString(profiles));
        }
        snapshot.put("profile", profiles.length == 0 ? "" : profiles[0]);

        requireBean(violations, CapacityStubChatModelRouter.class);
        requireBean(violations, CapacityStubLlmService.class);

        for (String provider : PROVIDERS) {
            requireLoopbackUrl(violations, provider + ".base-url");
            requirePlaceholderKey(violations, provider + ".api-key");
        }
        requireLoopbackUrl(violations, "spring.datasource.url");
        requireUrlPort(violations, "spring.datasource.url", 15432);
        requireLoopbackHost(violations, "spring.data.redis.host");
        requireConfiguredPort(violations, "spring.data.redis.port", 6379);
        requireLoopbackHost(violations, "spring.rabbitmq.host");
        requireConfiguredPort(violations, "spring.rabbitmq.port", 5672);
        scanSpringAiPropertyNames(violations);

        snapshot.put("agentConcurrency", intProperty(violations, "chatagent.mq.consumers.agent-concurrency", 1, null));
        snapshot.put("agentPrefetch", intProperty(violations, "chatagent.mq.consumers.agent-prefetch", 1, null));
        snapshot.put("hikariMaximumPoolSize", intProperty(violations, "spring.datasource.hikari.maximum-pool-size", 1, 10));
        snapshot.put("outboxPollIntervalMs", longProperty(violations, "chatagent.mq.outbox.poll-interval-ms", 1, null));
        snapshot.put("outboxBatchSize", intProperty(violations, "chatagent.mq.outbox.batch-size", 1, null));
        snapshot.put("mockTtftMs", longProperty(violations, "chatagent.capacity-test.mock-ttft-ms", 0, null));
        snapshot.put("mockStreamTotalMs", longProperty(violations, "chatagent.capacity-test.mock-stream-total-ms", 0, null));

        Boolean entryEnabled = readEnabledFlag(violations, "chatagent.rate-limit.entry.enabled");
        Boolean agentRunEnabled = readEnabledFlag(violations, "chatagent.rate-limit.agent-run.enabled");
        if (Boolean.TRUE.equals(entryEnabled) && Boolean.TRUE.equals(agentRunEnabled)) {
            violations.add("chatagent.rate-limit.entry.enabled and chatagent.rate-limit.agent-run.enabled "
                    + "must not both be active under capacity-test");
        }
        snapshot.put("entryEnabled", Boolean.TRUE.equals(entryEnabled));
        snapshot.put("agentRunEnabled", Boolean.TRUE.equals(agentRunEnabled));

        if (!violations.isEmpty()) {
            throw new IllegalStateException("BP-01 capacity configuration rejected: " + String.join("; ", violations));
        }
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("BP-01 capacity snapshot serialization failed", e);
        }
    }

    private void requireBean(List<String> violations, Class<?> type) {
        if (applicationContext.getBeanNamesForType(type).length != 1) {
            violations.add("bean " + type.getSimpleName() + " must be uniquely present under capacity-test");
        }
    }

    private void requirePlaceholderKey(List<String> violations, String key) {
        String value = environment.getProperty(key);
        if (value == null || !PLACEHOLDER_API_KEY.equals(value.trim())) {
            violations.add(key + " must be configured as the test placeholder credential, "
                    + "never a real key or a missing value");
        }
    }

    /**
     * The JDBC URL must state the dedicated load-test infrastructure port explicitly.
     * A missing port falls back to the engine default (5432), which belongs to the
     * daily stack, so an implicit port is a violation rather than an acceptance.
     */
    private void requireUrlPort(List<String> violations, String key, int expected) {
        String value = environment.getProperty(key, "");
        String candidate = value.startsWith("jdbc:") ? value.substring("jdbc:".length()) : value;
        try {
            int port = URI.create(candidate).getPort();
            if (port == -1) {
                violations.add(key + " must state the dedicated local infrastructure port " + expected
                        + " explicitly; omitting it defaults to the daily-stack port");
            } else if (port != expected) {
                violations.add(key + " must target local infrastructure port " + expected + ", found port " + port);
            }
        } catch (IllegalArgumentException e) {
            // URL shape is reported by requireLoopbackUrl.
        }
    }

    private void requireConfiguredPort(List<String> violations, String key, int expected) {
        Integer port = environment.getProperty(key, Integer.class);
        if (port != null && port != expected) {
            violations.add(key + " must be " + expected + ", found " + port);
        }
    }

    private void requireLoopbackUrl(List<String> violations, String key) {
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            violations.add(key + " must be configured");
            return;
        }
        String host = hostOf(value);
        if (host == null) {
            violations.add(key + " is not a parseable URL");
        } else if (!isLoopback(host)) {
            violations.add(key + " must target loopback, found host '" + host + "'");
        }
    }

    private void requireLoopbackHost(List<String> violations, String key) {
        String host = environment.getProperty(key);
        if (host == null || host.isBlank()) {
            violations.add(key + " must be configured");
        } else if (!isLoopback(host.trim())) {
            violations.add(key + " must target loopback, found host '" + host.trim() + "'");
        }
    }

    /**
     * Env-style or profile-forced provider configuration can reintroduce remote
     * endpoints or redirect/proxy behaviour after the YAML override; every visible
     * spring.ai property name is therefore re-checked against the effective values.
     */
    private void scanSpringAiPropertyNames(List<String> violations) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                String normalized = name.toLowerCase().replace('_', '.');
                if (!normalized.startsWith("spring.ai.")) {
                    continue;
                }
                if (normalized.contains("redirect") || normalized.contains("proxy")) {
                    violations.add("provider redirect/proxy configuration is forbidden: " + normalized);
                } else if (normalized.endsWith("-url") || normalized.endsWith(".url")) {
                    requireLoopbackUrl(violations, normalized);
                }
            }
        }
    }

    private Boolean readEnabledFlag(List<String> violations, String key) {
        Boolean value = environment.getProperty(key, Boolean.class);
        if (value == null) {
            violations.add(key + " must be configured");
        }
        return value;
    }

    private void verifyBoundBeans(String snapshot) {
        JsonNode node;
        try {
            node = objectMapper.readTree(snapshot);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("BP-01 capacity snapshot re-read failed", e);
        }
        List<String> mismatches = new ArrayList<>();

        ChatAgentMqProperties mq = requireBoundBean(mismatches, ChatAgentMqProperties.class);
        if (mq != null) {
            requireSnapshotValue(mismatches, node, "agentConcurrency", mq.getConsumers().getAgentConcurrency());
            requireSnapshotValue(mismatches, node, "agentPrefetch", mq.getConsumers().getAgentPrefetch());
            requireSnapshotValue(mismatches, node, "outboxPollIntervalMs", mq.getOutbox().getPollIntervalMs());
            requireSnapshotValue(mismatches, node, "outboxBatchSize", mq.getOutbox().getBatchSize());
        }
        CapacityTestProperties capacity = requireBoundBean(mismatches, CapacityTestProperties.class);
        if (capacity != null) {
            requireSnapshotValue(mismatches, node, "mockTtftMs", capacity.getMockTtftMs());
            requireSnapshotValue(mismatches, node, "mockStreamTotalMs", capacity.getMockStreamTotalMs());
        }
        RateLimitProperties rateLimit = requireBoundBean(mismatches, RateLimitProperties.class);
        if (rateLimit != null) {
            requireSnapshotValue(mismatches, node, "entryEnabled", rateLimit.getEntry().isEnabled());
            requireSnapshotValue(mismatches, node, "agentRunEnabled", rateLimit.getAgentRun().isEnabled());
        }
        String[] dataSourceNames = applicationContext.getBeanNamesForType(DataSource.class);
        if (dataSourceNames.length != 1) {
            mismatches.add("a single DataSource bean must be bound");
        } else if (!(applicationContext.getBean(dataSourceNames[0]) instanceof HikariDataSource hikari)) {
            mismatches.add("the bound DataSource must be a HikariDataSource");
        } else {
            requireSnapshotValue(mismatches, node, "hikariMaximumPoolSize", hikari.getMaximumPoolSize());
        }

        if (!mismatches.isEmpty()) {
            throw new IllegalStateException(
                    "BP-01 capacity bound-bean verification failed: " + String.join("; ", mismatches));
        }
    }

    private <T> T requireBoundBean(List<String> mismatches, Class<T> type) {
        try {
            return applicationContext.getBean(type);
        } catch (NoSuchBeanDefinitionException e) {
            mismatches.add("bean " + type.getSimpleName() + " is not bound in the application context");
            return null;
        }
    }

    private static void requireSnapshotValue(List<String> mismatches, JsonNode snapshot, String field, long bound) {
        JsonNode node = snapshot.get(field);
        if (node == null || !node.canConvertToLong() || node.asLong() != bound) {
            mismatches.add(field + " snapshot does not match the bound bean value " + bound);
        }
    }

    private static void requireSnapshotValue(List<String> mismatches, JsonNode snapshot, String field, boolean bound) {
        JsonNode node = snapshot.get(field);
        if (node == null || !node.isBoolean() || node.booleanValue() != bound) {
            mismatches.add(field + " snapshot does not match the bound bean value " + bound);
        }
    }

    private Integer intProperty(List<String> violations, String key, int minimum, Integer defaultValue) {
        Integer value = environment.getProperty(key, Integer.class, defaultValue);
        if (value == null) {
            violations.add(key + " must be configured");
            return null;
        }
        if (value < minimum) {
            violations.add(key + " must be >= " + minimum);
        }
        return value;
    }

    private Long longProperty(List<String> violations, String key, long minimum, Long defaultValue) {
        Long value = environment.getProperty(key, Long.class, defaultValue);
        if (value == null) {
            violations.add(key + " must be configured");
            return null;
        }
        if (value < minimum) {
            violations.add(key + " must be >= " + minimum);
        }
        return value;
    }

    private static String hostOf(String url) {
        String candidate = url.startsWith("jdbc:") ? url.substring("jdbc:".length()) : url;
        try {
            URI uri = URI.create(candidate);
            String host = uri.getHost();
            if (host != null && host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            return host;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Only literal loopback: localhost, ::1, or a full 127.0.0.0/8 dotted IPv4 address. */
    private static boolean isLoopback(String host) {
        if ("localhost".equalsIgnoreCase(host) || "::1".equals(host)) {
            return true;
        }
        if (!host.startsWith("127.")) {
            return false;
        }
        String[] octets = host.substring("127.".length()).split("\\.", -1);
        if (octets.length != 3) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3 || !octet.chars().allMatch(Character::isDigit)) {
                return false;
            }
            if (Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }
}
