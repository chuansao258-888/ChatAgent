package com.yulong.chatagent.support.config;

import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.TurnContractProperties;
import com.yulong.chatagent.conversation.application.SessionGuardProperties;
import com.yulong.chatagent.conversation.application.SessionRunProperties;
import com.yulong.chatagent.intent.application.IntentOperationalProperties;
import com.yulong.chatagent.mcp.application.McpFeatureFlag;
import com.yulong.chatagent.mcp.application.McpSchemaDriftProperties;
import com.yulong.chatagent.mcp.runtime.McpRolloutProperties;
import com.yulong.chatagent.mcp.runtime.McpRuntimeProtectionProperties;
import com.yulong.chatagent.mcp.transport.McpTransportProperties;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.rag.ingestion.enhance.DocumentEnhancerProperties;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.parser.MinerUProperties;
import com.yulong.chatagent.rag.parser.VdpCacheProperties;
import com.yulong.chatagent.rag.parser.VdpEngineRoutingProperties;
import com.yulong.chatagent.rag.parser.VlmVdpProperties;
import com.yulong.chatagent.rag.retrieve.RerankerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards P3-D02: slimming {@code application.yaml} must not change any effective
 * runtime value. Every key removed from the YAML has to keep resolving to its
 * pre-slimming value through the owning {@code @ConfigurationProperties} bean,
 * while the keys read by {@code @Value}/{@code @Scheduled} or capacity evidence
 * stay explicitly present.
 */
class ConfigurationDefaultsParityTest {

    @Test
    void removedKeysStillResolveToTheirPreSlimmingValues() throws Exception {
        ConfigurableEnvironment environment = applicationEnvironment();

        assertThat(environment.containsProperty("chatagent.mq.exchanges.chat-direct")).isFalse();
        assertThat(environment.containsProperty("chatagent.mq.locks.running-ttl-ms")).isFalse();
        // @Scheduled fallback 86400000 and @Value fallback v1 keep the runtime unchanged.
        assertThat(environment.containsProperty("chatagent.mq.outbox.cleanup-interval-ms")).isFalse();
        assertThat(environment.containsProperty("chatagent.mcp.crypto.key-version")).isFalse();
        assertThat(environment.containsProperty("chatagent.mcp.transport.connect-timeout-ms")).isFalse();
        assertThat(environment.containsProperty("chatagent.mcp.runtime.circuit-breaker-open-state-ms")).isFalse();
        assertThat(environment.containsProperty("chatagent.rag.vdp.cache.enabled")).isFalse();
        assertThat(environment.containsProperty("chatagent.rag.vdp.mineru.backend")).isFalse();
        assertThat(environment.containsProperty("chatagent.rag.vdp.vlm.max-tokens")).isFalse();
        assertThat(environment.containsProperty("chatagent.agent.runtime.react.max-steps")).isFalse();
        assertThat(environment.containsProperty("chatagent.session-guard.enabled")).isFalse();
        assertThat(environment.containsProperty("rag.retrieval.reranker.failure-threshold")).isFalse();

        ChatAgentMqProperties mq = bind(environment, "chatagent.mq", ChatAgentMqProperties.class);
        assertThat(mq.getExchanges().getChatDirect()).isEqualTo("chat.direct");
        assertThat(mq.getExchanges().getRetryDirect()).isEqualTo("retry.direct");
        assertThat(mq.getExchanges().getDlxDirect()).isEqualTo("dlx.direct");
        assertThat(mq.getRoutingKeys().getAgentRun()).isEqualTo("agent.run");
        assertThat(mq.getRoutingKeys().getIngestTask()).isEqualTo("ingest.task");
        assertThat(mq.getRoutingKeys().getRetryAgent()).isEqualTo("retry.agent");
        assertThat(mq.getRoutingKeys().getRetryIngest()).isEqualTo("retry.ingest");
        assertThat(mq.getRoutingKeys().getDeadLetter()).isEqualTo("dead.letter");
        assertThat(mq.getQueues().getChatAgentDispatch()).isEqualTo("chat.agent.dispatch");
        assertThat(mq.getQueues().getKnowledgeIngestTask()).isEqualTo("knowledge.ingest.task");
        assertThat(mq.getQueues().getRetryAgent10s()).isEqualTo("retry.agent.10s");
        assertThat(mq.getQueues().getRetryIngest30s()).isEqualTo("retry.ingest.30s");
        assertThat(mq.getQueues().getChatDlq()).isEqualTo("chat.dlq");
        assertThat(mq.getRetry().getAgentDelayMs()).isEqualTo(10_000);
        assertThat(mq.getRetry().getIngestDelayMs()).isEqualTo(30_000);
        assertThat(mq.getOutbox().getMaxPublishAttempts()).isEqualTo(5);
        assertThat(mq.getOutbox().getPublishRetryDelayMs()).isEqualTo(10_000);
        assertThat(mq.getOutbox().getClaimTimeoutMs()).isEqualTo(60_000);
        assertThat(mq.getOutbox().getConfirmTimeoutMs()).isEqualTo(5_000);
        assertThat(mq.getOutbox().getCleanupIntervalMs()).isEqualTo(86_400_000);
        assertThat(mq.getOutbox().getIdNamespace()).isEqualTo("a41c8a5f-f0d4-58f6-a4f5-bf4a8ef7ca55");
        assertThat(mq.getConsumers().getAgentPrefetch()).isEqualTo(5);
        assertThat(mq.getConsumers().getAgentConcurrency()).isEqualTo(5);
        assertThat(mq.getConsumers().getIngestPrefetch()).isEqualTo(1);
        assertThat(mq.getConsumers().getIngestConcurrency()).isEqualTo(2);
        assertThat(mq.getLocks().getRunningTtlMs()).isEqualTo(60_000);
        assertThat(mq.getLocks().getSessionExecTtlMs()).isEqualTo(120_000);
        assertThat(mq.getLocks().getWatchdogIntervalMs()).isEqualTo(20_000);
        assertThat(mq.getLocks().getCompletedTtlMs()).isEqualTo(86_400_000);
        assertThat(mq.getLocks().getFailedTtlMs()).isEqualTo(3_600_000);
        assertThat(mq.getLocks().getAgentRunPolicy()).isEqualTo(ChatAgentMqProperties.RedisFailurePolicy.FAIL_OPEN);
        assertThat(mq.getLocks().getIngestTaskPolicy()).isEqualTo(ChatAgentMqProperties.RedisFailurePolicy.FAIL_FAST);
        assertThat(mq.isEnabled()).isTrue();
        assertThat(mq.getDispatchers().isAgentRunEnabled()).isTrue();

        McpFeatureFlag mcpFlag = bind(environment, "chatagent.mcp", McpFeatureFlag.class);
        assertThat(mcpFlag.isEnabled()).isTrue();

        McpTransportProperties transport =
                bind(environment, "chatagent.mcp.transport", McpTransportProperties.class);
        assertThat(transport.getClientName()).isEqualTo("ChatAgent");
        assertThat(transport.getClientVersion()).isEqualTo("phase-1b");
        assertThat(transport.getPreferredHttpProtocolVersion()).isEqualTo("2025-06-18");
        assertThat(transport.getPreferredSseProtocolVersion()).isEqualTo("2024-11-05");
        assertThat(transport.getSupportedProtocolVersions())
                .containsExactly("2025-06-18", "2025-03-26", "2024-11-05");
        assertThat(transport.getMaxToolsListPages()).isEqualTo(20);
        assertThat(transport.getConnectTimeoutMs()).isEqualTo(2_000L);
        assertThat(transport.getResponseTimeoutMs()).isEqualTo(10_000L);
        assertThat(transport.getReadTimeoutMs()).isEqualTo(10_000L);
        assertThat(transport.getWriteTimeoutMs()).isEqualTo(10_000L);
        assertThat(transport.getRequestTimeoutMs()).isEqualTo(15_000L);
        assertThat(transport.getMaxInMemorySizeBytes()).isEqualTo(131_072);
        assertThat(transport.getSseConnectTimeoutMs()).isEqualTo(5_000L);
        assertThat(transport.getSseMaxReconnects()).isEqualTo(5);
        assertThat(transport.getSseInitialBackoffMs()).isEqualTo(1_000L);
        assertThat(transport.getSseMaxBackoffMs()).isEqualTo(30_000L);

        McpRuntimeProtectionProperties runtime =
                bind(environment, "chatagent.mcp.runtime", McpRuntimeProtectionProperties.class);
        assertThat(runtime.isRateLimitEnabled()).isTrue();
        assertThat(runtime.getRateLimitRequestsPerSecond()).isEqualTo(10);
        assertThat(runtime.getRateLimitBurstCapacity()).isEqualTo(10);
        assertThat(runtime.isCircuitBreakerEnabled()).isTrue();
        assertThat(runtime.getCircuitBreakerSlidingWindowSize()).isEqualTo(10);
        assertThat(runtime.getCircuitBreakerFailureThreshold()).isEqualTo(5);
        assertThat(runtime.getCircuitBreakerFailureRateThresholdPercent()).isEqualTo(50);
        assertThat(runtime.getCircuitBreakerMinimumRequestVolume()).isEqualTo(10);
        assertThat(runtime.getCircuitBreakerOpenStateMs()).isEqualTo(30_000L);
        assertThat(runtime.getCircuitBreakerHalfOpenProbeCount()).isEqualTo(3);
        assertThat(runtime.getCircuitBreakerSlowCallDurationMs()).isEqualTo(10_000L);
        assertThat(runtime.getCircuitBreakerSlowCallRateThresholdPercent()).isEqualTo(80);

        McpSchemaDriftProperties drift =
                bind(environment, "chatagent.mcp.schema-drift", McpSchemaDriftProperties.class);
        assertThat(drift.isEnabled()).isTrue();
        assertThat(drift.getFixedDelayMs()).isEqualTo(600_000L);

        McpRolloutProperties rollout = bind(environment, "chatagent.mcp.rollout", McpRolloutProperties.class);
        assertThat(rollout.getMode()).isEqualTo("ALL");
        assertThat(rollout.getAllowedAgentIds()).isEmpty();

        VdpCacheProperties cache = bind(environment, "chatagent.rag.vdp.cache", VdpCacheProperties.class);
        assertThat(cache.isEnabled()).isTrue();
        assertThat(cache.getSessionTtlMinutes()).isEqualTo(30L);
        assertThat(cache.getSessionMaxSize()).isEqualTo(512L);
        assertThat(cache.getKnowledgeTtlMinutes()).isEqualTo(1_440L);

        VdpEngineRoutingProperties routing =
                bind(environment, "chatagent.rag.vdp.routing", VdpEngineRoutingProperties.class);
        assertThat(routing.getDisabledEngines()).isEmpty();
        assertThat(routing.getPreferredPageImageEngine()).isNull();

        MinerUProperties minerU = bind(environment, "chatagent.rag.vdp.mineru", MinerUProperties.class);
        assertThat(minerU.isEnabled()).isTrue();
        assertThat(minerU.getBaseUrl()).isEqualTo("http://127.0.0.1:8000");
        assertThat(minerU.getVersion()).isEqualTo("v1");
        assertThat(minerU.getBackend()).isEqualTo("pipeline");
        assertThat(minerU.getParseMethod()).isEqualTo("auto");
        assertThat(minerU.isTableEnable()).isTrue();
        assertThat(minerU.getMaxPdfSizeMb()).isEqualTo(50);
        assertThat(minerU.getPollIntervalMs()).isEqualTo(2_000L);
        assertThat(minerU.getMaxPollAttempts()).isEqualTo(150);
        assertThat(minerU.getSubmitTimeoutMs()).isEqualTo(30_000L);
        assertThat(minerU.getPollTimeoutMs()).isEqualTo(5_000L);

        VlmVdpProperties vlm = bind(environment, "chatagent.rag.vdp.vlm", VlmVdpProperties.class);
        assertThat(vlm.isEnabled()).isTrue();
        assertThat(vlm.getClientId()).isEqualTo("glm-4.6v-flash");
        assertThat(vlm.getModelId()).isEqualTo("glm-4.6v-flash");
        assertThat(vlm.getPromptVersion()).isEqualTo("v2");
        assertThat(vlm.getMaxTokens()).isEqualTo(1_200);
        assertThat(vlm.getTemperature()).isEqualTo(0.1d);
        assertThat(vlm.getTimeoutMs()).isEqualTo(30_000L);
        assertThat(vlm.getCorePoolSize()).isEqualTo(1);
        assertThat(vlm.getMaxPoolSize()).isEqualTo(2);
        assertThat(vlm.getQueueCapacity()).isEqualTo(0);
        assertThat(vlm.getFailurePlaceholder()).isEmpty();

        DocumentEnhancerProperties documentEnhancer = bind(
                environment, "chatagent.rag.ingestion.document-enhancer",
                DocumentEnhancerProperties.class);
        assertThat(documentEnhancer.getModelId()).isEqualTo("glm-5.1");
        assertThat(documentEnhancer.getPromptVersion()).isEqualTo("v2");
        assertThat(documentEnhancer.getMaxKeywords()).isEqualTo(10);
        assertThat(documentEnhancer.getMaxQuestions()).isEqualTo(5);
        assertThat(documentEnhancer.getMaxKeywordChars()).isEqualTo(80);
        assertThat(documentEnhancer.getMaxQuestionChars()).isEqualTo(180);

        ContextualChunkEnricherProperties contextualEnricher = bind(
                environment, "chatagent.rag.ingestion.contextual-enricher",
                ContextualChunkEnricherProperties.class);
        assertThat(contextualEnricher.getModelId()).isEqualTo("glm-5.1");
        assertThat(contextualEnricher.getPromptVersion()).isEqualTo("v2");
        assertThat(contextualEnricher.getMaxContextChars()).isEqualTo(600);

        SessionRunProperties sessionRun =
                bind(environment, "chatagent.agent.session-run", SessionRunProperties.class);
        assertThat(sessionRun.isLocalSerializationEnabled()).isTrue();
        assertThat(sessionRun.getLocalAcquireTimeoutMs()).isEqualTo(120_000L);
        assertThat(sessionRun.getRedisFailurePolicy())
                .isEqualTo(SessionRunProperties.RedisFailurePolicy.LOCAL_FALLBACK);

        TurnContractProperties turnContract =
                bind(environment, "chatagent.agent.turn-contract", TurnContractProperties.class);
        assertThat(turnContract.isEnabled()).isTrue();
        assertThat(turnContract.getRetrievalEnforcement()).isEqualTo("enforce");
        assertThat(turnContract.isEmitDebugMetadata()).isFalse();
        assertThat(turnContract.isIntentKbInheritanceEnabled()).isFalse();

        AgentRunPolicyProperties react =
                bind(environment, "chatagent.agent.runtime", AgentRunPolicyProperties.class);
        assertThat(react.getReact().getMaxSteps()).isEqualTo(20);
        assertThat(react.getReact().getMaxToolCallsPerStep()).isEqualTo(4);
        assertThat(react.getReact().getMaxTotalToolProposals()).isEqualTo(40);
        assertThat(react.getReact().getMaxTotalToolCalls()).isEqualTo(20);
        assertThat(react.getReact().getMaxTotalLlmCalls()).isEqualTo(24);
        assertThat(react.getReact().getMaxElapsedMs()).isEqualTo(300_000L);

        SessionGuardProperties sessionGuard =
                bind(environment, "chatagent.session-guard", SessionGuardProperties.class);
        assertThat(sessionGuard.isEnabled()).isTrue();
        assertThat(sessionGuard.getTtlMs()).isEqualTo(120_000);
        assertThat(sessionGuard.isFailOpen()).isTrue();

        IntentOperationalProperties intent =
                bind(environment, "chatagent.intent", IntentOperationalProperties.class);
        assertThat(intent.getRecentContextTurns()).isEqualTo(4);
        assertThat(intent.getRecentContextMaxChars()).isEqualTo(4_000);
        assertThat(intent.getMaxClarificationAttempts()).isEqualTo(2);

        RerankerProperties reranker =
                bind(environment, "rag.retrieval.reranker", RerankerProperties.class);
        assertThat(reranker.getProvider()).isEqualTo("bge-http");
        assertThat(reranker.getModelId()).isEqualTo("BAAI/bge-reranker-v2-m3");
        assertThat(reranker.getBaseUrl()).isEqualTo("http://127.0.0.1:7997");
        assertThat(reranker.getPath()).isEqualTo("/rerank");
        assertThat(reranker.getReadyPath()).isEqualTo("/ready");
        assertThat(reranker.getMaxConnections()).isEqualTo(10);
        assertThat(reranker.getConnectTimeoutMs()).isEqualTo(300);
        assertThat(reranker.getResponseTimeoutMs()).isEqualTo(15_000);
        assertThat(reranker.getReadTimeoutMs()).isEqualTo(15_000);
        assertThat(reranker.getWriteTimeoutMs()).isEqualTo(1_000);
        assertThat(reranker.getPendingAcquireTimeoutMs()).isEqualTo(200);
        assertThat(reranker.getReadyProbeTimeoutMs()).isEqualTo(200);
        assertThat(reranker.getRetryConnectErrors()).isEqualTo(1);
        assertThat(reranker.getFailureThreshold()).isEqualTo(5);
        assertThat(reranker.getFailureRateThresholdPercent()).isEqualTo(50);
        assertThat(reranker.getMinimumRequestVolume()).isEqualTo(10);
        assertThat(reranker.getOpenStateMs()).isEqualTo(30_000L);
        assertThat(reranker.getHalfOpenProbeCount()).isEqualTo(1);
    }

    @Test
    void criticalValueAndScheduledKeysStayExplicitInApplicationYaml() throws Exception {
        ConfigurableEnvironment environment = applicationEnvironment();

        assertThat(environment.getProperty("chatagent.memory.l1-window-turns", Integer.class))
                .isEqualTo(48);
        assertThat(environment.getProperty("chatagent.memory.compaction.v2.segment-max-chars", Integer.class))
                .isEqualTo(6_000);
        assertThat(environment.getProperty("chatagent.memory.compaction.v2.synopsis-max-chars", Integer.class))
                .isEqualTo(16_000);
        assertThat(environment.getProperty("chatagent.memory.compaction.v2.tool-result-max-chars", Integer.class))
                .isEqualTo(12_000);
        assertThat(environment.getProperty("chatagent.memory.l3.recall-min-score", Double.class))
                .isEqualTo(0.55d);

        assertThat(environment.getProperty("chatagent.mq.outbox.poll-interval-ms", Integer.class))
                .isEqualTo(500);
        assertThat(environment.getProperty("chatagent.mq.outbox.batch-size", Integer.class))
                .isEqualTo(10);
        assertThat(environment.getProperty("chatagent.mq.outbox.cleanup-retention-days", Integer.class))
                .isEqualTo(7);
        assertThat(environment.getProperty("chatagent.mq.consumers.agent-concurrency", Integer.class))
                .isEqualTo(5);
        assertThat(environment.getProperty("chatagent.mq.consumers.agent-prefetch", Integer.class))
                .isEqualTo(5);

        assertThat(environment.containsProperty("chatagent.mq.exchanges.chat-direct")).isFalse();
    }

    private static ConfigurableEnvironment applicationEnvironment() throws Exception {
        ConfigurableEnvironment environment = new StandardEnvironment();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load(
                "application", new ClassPathResource("application.yaml"));
        for (PropertySource<?> source : sources) {
            environment.getPropertySources().addFirst(source);
        }
        return environment;
    }

    private static <T> T bind(ConfigurableEnvironment environment, String prefix, Class<T> type) {
        // A prefix with every key removed binds nothing; the real bean keeps its
        // class defaults, so fall back to a default instance to assert that contract.
        return Binder.get(environment).bind(prefix, type).orElseGet(() -> instantiate(type));
    }

    private static <T> T instantiate(Class<T> type) {
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate " + type.getName(), e);
        }
    }
}