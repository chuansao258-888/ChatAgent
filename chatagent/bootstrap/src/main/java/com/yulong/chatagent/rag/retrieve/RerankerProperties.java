package com.yulong.chatagent.rag.retrieve;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "rag.retrieval.reranker")
/**
 * External configuration for retrieval reranking providers.
 */
@Data
public class RerankerProperties {

    private String provider = "none";
    private String modelId = "BAAI/bge-reranker-v2-m3";
    // The sole candidate-count authority is rag.retrieval.candidate-k; rerankers must
    // rank the full caller list. The model input bound lives entirely in the Python
    // FlagEmbedding layer (max_length=8192), so no Java character window remains here.
    private String baseUrl = "http://localhost:7997";
    private String path = "/rerank";
    private String readyPath = "/ready";
    private String apiKey;

    private int maxConnections = 10;
    private int connectTimeoutMs = 300;
    // Full candidate-k=12 requests at the Python max_length=8192 boundary can take
    // several seconds on a local GPU. The client timeout must exceed that model work;
    // otherwise abandoned requests retain server slots and cascade into 503/circuit-open.
    private int responseTimeoutMs = 15000;
    private int readTimeoutMs = 15000;
    private int writeTimeoutMs = 1000;
    private int pendingAcquireTimeoutMs = 200;
    private int readyProbeTimeoutMs = 200;
    private int retryConnectErrors = 1;
    private boolean enableConfidenceFilter = true;
    private double scoreThreshold = 0.08d;

    // Circuit breaker properties
    private int failureThreshold = 5;
    private int failureRateThresholdPercent = 50;
    private int minimumRequestVolume = 10;
    private long openStateMs = 30000;
    private int halfOpenProbeCount = 1;
}
