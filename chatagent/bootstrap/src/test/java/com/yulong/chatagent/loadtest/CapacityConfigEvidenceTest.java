package com.yulong.chatagent.loadtest;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.chat.ChatClientRegistry;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.ratelimit.RateLimitProperties;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.AnnotationConfigRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BP-01: the capacity-test evidence runner must emit one whitelisted snapshot line of
 * the effective configuration and fail closed on unsafe profiles, remote or redirected
 * provider/infra targets (including lookalike hosts and wrong ports), missing stubs,
 * missing or real credentials instead of the placeholder, both limiters enabled at once
 * and bound-bean divergence from the snapshot — without ever leaking secret values.
 */
class CapacityConfigEvidenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void emitsSingleLineWhitelistSnapshotFromEffectiveConfiguration() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            CapacityConfigEvidence evidence = ctx.getBean(CapacityConfigEvidence.class);
            String json = evidence.captureSnapshot();

            JsonNode node = JSON.readTree(json);
            List<String> fields = new ArrayList<>();
            node.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactly("profile", "agentConcurrency", "agentPrefetch",
                    "hikariMaximumPoolSize", "outboxPollIntervalMs", "outboxBatchSize",
                    "mockTtftMs", "mockStreamTotalMs", "entryEnabled", "agentRunEnabled");
            assertThat(node.get("profile").asText()).isEqualTo("capacity-test");
            assertThat(node.get("agentConcurrency").asInt()).isEqualTo(5);
            assertThat(node.get("agentPrefetch").asInt()).isEqualTo(5);
            assertThat(node.get("hikariMaximumPoolSize").asInt()).isEqualTo(10);
            assertThat(node.get("outboxPollIntervalMs").asLong()).isEqualTo(500);
            assertThat(node.get("outboxBatchSize").asInt()).isEqualTo(10);
            assertThat(node.get("mockTtftMs").asLong()).isEqualTo(100);
            assertThat(node.get("mockStreamTotalMs").asLong()).isEqualTo(200);
            assertThat(node.get("entryEnabled").asBoolean()).isFalse();
            assertThat(node.get("agentRunEnabled").asBoolean()).isFalse();
            assertThat(json).doesNotContain("\n")
                    .doesNotContain("http").doesNotContain("127.0.0.1").doesNotContain("localhost")
                    .doesNotContain("REDACTED").doesNotContain("api-key").doesNotContain("password");

            Logger logger = (Logger) LoggerFactory.getLogger(CapacityConfigEvidence.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                evidence.run(null);
                assertThat(appender.list).hasSize(1);
                assertThat(appender.list.get(0).getFormattedMessage())
                        .isEqualTo("BP_CAPACITY_CONFIG " + json);
            } finally {
                logger.detachAppender(appender);
            }
        }
    }

    @Test
    void reportsMatrixPoolSizeOverrideFromEnvironmentForm() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new SystemEnvironmentPropertySource("test-env",
                    Map.of("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE", "30")));
            JsonNode node = JSON.readTree(ctx.getBean(CapacityConfigEvidence.class).captureSnapshot());
            assertThat(node.get("hikariMaximumPoolSize").asInt()).isEqualTo(30);
        }
    }

    @Test
    void rejectsRemoteProviderBaseUrl() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("spring.ai.openai.base-url", "https://api.z.ai/api/coding/paas/v4")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.openai.base-url")
                    .hasMessageContaining("loopback");
        }
    }

    @Test
    void rejectsEnvStyleRemoteProviderOverride() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new SystemEnvironmentPropertySource("test-env",
                    Map.of("SPRING_AI_DEEPSEEK_BASE_URL", "https://api.deepseek.com")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.deepseek.base-url");
        }
    }

    @Test
    void rejectsProviderRedirectAndProxyConfiguration() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new SystemEnvironmentPropertySource("test-env",
                    Map.of("SPRING_AI_OPENAI_MAX_REDIRECTS", "5")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.openai.max.redirects")
                    .hasMessageContaining("redirect/proxy");
        }
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("spring.ai.anthropic.proxy-url", "http://corp-proxy.internal:8080")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.anthropic.proxy-url");
        }
    }

    @Test
    void rejectsRemoteInfraTargets() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix", Map.of(
                    "spring.datasource.url", "jdbc:postgresql://db.internal:5432/chatagent",
                    "spring.data.redis.host", "redis.prod.internal",
                    "spring.rabbitmq.host", "mq.corp.internal")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.url")
                    .hasMessageContaining("spring.data.redis.host")
                    .hasMessageContaining("spring.rabbitmq.host");
        }
    }

    @Test
    void rejectsRealProviderCredentialWithoutLeakingIt() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("spring.ai.anthropic.api-key", "sk-live-SENTINEL-token-9f3a")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.anthropic.api-key")
                    .hasMessageNotContaining("SENTINEL")
                    .hasMessageNotContaining("sk-live");
        }
    }

    @Test
    void rejectsNonExclusiveProfile() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true, "capacity-test", "resilience-test")) {
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("active profiles must be exactly [capacity-test]");
        }
    }

    @Test
    void rejectsMissingCapacityStubBeans() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(false)) {
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("CapacityStubChatModelRouter")
                    .hasMessageContaining("CapacityStubLlmService");
        }
    }

    @Test
    void rejectsBothRateLimitersActive() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix", Map.of(
                    "chatagent.rate-limit.entry.enabled", "true",
                    "chatagent.rate-limit.agent-run.enabled", "true")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("chatagent.rate-limit.entry.enabled")
                    .hasMessageContaining("chatagent.rate-limit.agent-run.enabled")
                    .hasMessageContaining("both");
        }
    }

    @Test
    void permitsAtMostOneRateLimiterActive() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("chatagent.rate-limit.entry.enabled", "true")));
            JsonNode node = JSON.readTree(ctx.getBean(CapacityConfigEvidence.class).captureSnapshot());
            assertThat(node.get("entryEnabled").asBoolean()).isTrue();
            assertThat(node.get("agentRunEnabled").asBoolean()).isFalse();
        }
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("chatagent.rate-limit.agent-run.enabled", "true")));
            JsonNode node = JSON.readTree(ctx.getBean(CapacityConfigEvidence.class).captureSnapshot());
            assertThat(node.get("entryEnabled").asBoolean()).isFalse();
            assertThat(node.get("agentRunEnabled").asBoolean()).isTrue();
        }
    }

    @Test
    void rejectsLookalikeLoopbackHost() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix", Map.of(
                    "spring.data.redis.host", "127.example.com",
                    "spring.rabbitmq.host", "127.evil.test")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.data.redis.host")
                    .hasMessageContaining("spring.rabbitmq.host");
        }
    }

    @Test
    void rejectsMissingPlaceholderCredential() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix", Map.of("spring.ai.deepseek.api-key", "")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.ai.deepseek.api-key")
                    .hasMessageContaining("placeholder");
        }
    }

    @Test
    void rejectsWrongInfraPorts() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix", Map.of(
                    "spring.datasource.url", "jdbc:postgresql://localhost:5433/chatagent",
                    "spring.data.redis.port", "6380",
                    "spring.rabbitmq.port", "5673")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.url")
                    .hasMessageContaining("spring.data.redis.port")
                    .hasMessageContaining("spring.rabbitmq.port");
        }
    }

    @Test
    void capacityProfilePinsDedicatedPostgresHostPort() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load(
                "capacity-test", new ClassPathResource("application-capacity-test.yaml"));
        assertThat(sources).anySatisfy(source -> assertThat(source.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://127.0.0.1:15432/chatagent"));
    }

    @Test
    void rejectsDailyStackPostgresPortOnLoopback() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/chatagent")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.url")
                    .hasMessageContaining("15432")
                    .hasMessageContaining("5432");
        }
    }

    @Test
    void rejectsImplicitDefaultPostgresPort() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("spring.datasource.url", "jdbc:postgresql://127.0.0.1/chatagent")));
            assertThatThrownBy(() -> ctx.getBean(CapacityConfigEvidence.class).captureSnapshot())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.url")
                    .hasMessageContaining("15432");
        }
    }

    @Test
    void runRejectsWhenBoundBeansDivergeFromSnapshot() throws IOException {
        try (AnnotationConfigApplicationContext ctx = capacityContext(true)) {
            addFirst(ctx, new MapPropertySource("matrix",
                    Map.of("chatagent.mq.consumers.agent-concurrency", "9")));
            CapacityConfigEvidence evidence = ctx.getBean(CapacityConfigEvidence.class);
            assertThatThrownBy(() -> evidence.run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("agentConcurrency");
        }
    }

    @Test
    void evidenceIsScopedToCapacityTestProfileOnly() {
        assertThat(CapacityConfigEvidence.class.isAnnotationPresent(Profile.class)).isTrue();
        assertThat(CapacityConfigEvidence.class.getAnnotation(Profile.class).value())
                .containsExactly("capacity-test");
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ((AnnotationConfigRegistry) ctx).register(CapacityConfigEvidence.class);
        ctx.refresh();
        assertThat(ctx.getBeanNamesForType(CapacityConfigEvidence.class)).isEmpty();
        ctx.close();
    }

    private static AnnotationConfigApplicationContext capacityContext(boolean withStubs, String... profiles)
            throws IOException {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ConfigurableEnvironment env = ctx.getEnvironment();
        env.setActiveProfiles(profiles.length == 0 ? new String[]{"capacity-test"} : profiles);
        addYaml(env, "application-capacity-test.yaml");
        addYaml(env, "application.yaml");
        if (withStubs) {
            ((AnnotationConfigRegistry) ctx).register(
                    CapacityStubLlmService.class, CapacityStubChatModelRouter.class);
            ((DefaultListableBeanFactory) ctx.getBeanFactory()).registerSingleton(
                    "chatClientRegistry", new ChatClientRegistry(Map.of()));
        }
        // Register the configuration beans run() verifies, bound eagerly from the
        // effective environment so they agree with captureSnapshot.
        Binder binder = Binder.get(env);
        DefaultListableBeanFactory factory = (DefaultListableBeanFactory) ctx.getBeanFactory();
        factory.registerSingleton("chatAgentMqProperties",
                binder.bind("chatagent.mq", ChatAgentMqProperties.class).orElseGet(ChatAgentMqProperties::new));
        factory.registerSingleton("rateLimitProperties",
                binder.bind("chatagent.rate-limit", RateLimitProperties.class).orElseGet(RateLimitProperties::new));
        factory.registerSingleton("capacityTestProperties",
                binder.bind("chatagent.capacity-test", CapacityTestProperties.class)
                        .orElseGet(CapacityTestProperties::new));
        HikariDataSource pool = new HikariDataSource(); pool.setMaximumPoolSize(10); factory.registerSingleton("dataSource", pool);
        ((AnnotationConfigRegistry) ctx).register(CapacityConfigEvidence.class);
        ctx.refresh();
        return ctx;
    }

    private static void addYaml(ConfigurableEnvironment env, String location) throws IOException {
        for (PropertySource<?> source :
                new YamlPropertySourceLoader().load(location, new ClassPathResource(location))) {
            env.getPropertySources().addLast(source);
        }
    }

    private static void addFirst(AnnotationConfigApplicationContext ctx, PropertySource<?> source) {
        ctx.getEnvironment().getPropertySources().addFirst(source);
    }
}
