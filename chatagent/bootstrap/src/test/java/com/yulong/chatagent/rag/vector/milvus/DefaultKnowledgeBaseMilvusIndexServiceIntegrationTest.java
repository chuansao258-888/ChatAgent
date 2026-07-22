package com.yulong.chatagent.rag.vector.milvus;

import com.yulong.chatagent.rag.vector.milvus.model.KnowledgeBaseMilvusChunkDocument;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusChunkDocument;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.DropCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Testcontainers(disabledWithoutDocker = true)
class DefaultKnowledgeBaseMilvusIndexServiceIntegrationTest {

    private static final Network NETWORK = Network.newNetwork();

    @Container
    private static final GenericContainer<?> ETCD = new GenericContainer<>(
            DockerImageName.parse("quay.io/coreos/etcd:v3.5.25"))
            .withNetwork(NETWORK)
            .withNetworkAliases("etcd")
            .withExposedPorts(2379)
            .withEnv("ETCD_AUTO_COMPACTION_MODE", "revision")
            .withEnv("ETCD_AUTO_COMPACTION_RETENTION", "1000")
            .withEnv("ETCD_QUOTA_BACKEND_BYTES", "4294967296")
            .withEnv("ETCD_SNAPSHOT_COUNT", "50000")
            .withCommand(
                    "etcd",
                    "-advertise-client-urls=http://etcd:2379",
                    "-listen-client-urls=http://0.0.0.0:2379",
                    "--data-dir=/etcd")
            .waitingFor(Wait.forListeningPort());

    @Container
    private static final GenericContainer<?> MINIO = new GenericContainer<>(
            DockerImageName.parse("minio/minio:RELEASE.2024-12-18T13-15-44Z"))
            .withNetwork(NETWORK)
            .withNetworkAliases("minio")
            .withExposedPorts(9000)
            .withEnv("MINIO_ACCESS_KEY", "minioadmin")
            .withEnv("MINIO_SECRET_KEY", "minioadmin")
            .withCommand("minio", "server", "/minio_data")
            .waitingFor(Wait.forListeningPort());

    @Container
    private static final GenericContainer<?> MILVUS = new GenericContainer<>(
            DockerImageName.parse("milvusdb/milvus:v2.6.11"))
            .withNetwork(NETWORK)
            .withNetworkAliases("milvus")
            .withExposedPorts(19530)
            .withEnv("MQ_TYPE", "woodpecker")
            .withEnv("ETCD_ENDPOINTS", "etcd:2379")
            .withEnv("MINIO_ADDRESS", "minio:9000")
            .withCommand("milvus", "run", "standalone")
            .dependsOn(ETCD, MINIO)
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(3)));

    private MilvusClientV2 client;
    private DefaultKnowledgeBaseMilvusIndexService service;
    private DefaultMilvusIndexService sessionService;
    private String collection;
    private String sessionCollection;

    @BeforeEach
    void setUp() {
        client = new MilvusClientV2(ConnectConfig.builder()
                .uri("http://" + MILVUS.getHost() + ":" + MILVUS.getMappedPort(19530))
                .build());
        collection = "rag_parent_child_v2_it_" + UUID.randomUUID().toString().replace("-", "");
        sessionCollection = "rag_session_parent_child_v2_it_" + UUID.randomUUID().toString().replace("-", "");

        MilvusProperties properties = new MilvusProperties();
        properties.setDatabase("default");
        properties.setDimension(4);
        properties.setIndexType("AUTOINDEX");
        properties.setMetricType("COSINE");
        properties.setConsistencyLevel("STRONG");
        properties.setBm25Enabled(true);
        KnowledgeBaseMilvusProperties knowledgeProperties = new KnowledgeBaseMilvusProperties();
        knowledgeProperties.setCollection(collection);
        service = new DefaultKnowledgeBaseMilvusIndexService(client, properties, knowledgeProperties);
        MilvusProperties sessionProperties = new MilvusProperties();
        sessionProperties.setDatabase("default");
        sessionProperties.setCollection(sessionCollection);
        sessionProperties.setDimension(4);
        sessionProperties.setIndexType("AUTOINDEX");
        sessionProperties.setMetricType("COSINE");
        sessionProperties.setConsistencyLevel("STRONG");
        sessionProperties.setBm25Enabled(true);
        sessionService = new DefaultMilvusIndexService(client, sessionProperties);
    }

    @AfterEach
    void tearDown() {
        try {
            if (client != null && client.hasCollection(HasCollectionReq.builder()
                    .databaseName("default")
                    .collectionName(collection)
                    .build())) {
                client.dropCollection(DropCollectionReq.builder()
                        .databaseName("default")
                        .collectionName(collection)
                        .build());
            }
            if (client != null && client.hasCollection(HasCollectionReq.builder()
                    .databaseName("default")
                    .collectionName(sessionCollection)
                    .build())) {
                client.dropCollection(DropCollectionReq.builder()
                        .databaseName("default")
                        .collectionName(sessionCollection)
                        .build());
            }
        } finally {
            if (client != null) {
                client.close();
            }
        }
    }

    @Test
    void shouldRoundTripEvidenceProvenanceScopeAndDeleteThroughV2Collection() {
        service.ensureCollection();
        service.upsertChunks(List.of(
                row("child-a", "kb-a", "doc-a", "parent-a", "carryover policy evidence",
                        "Policy handbook", "Leave > Carryover", "Markdown document > Leave > Carryover",
                        "rev:rag-parent-child-v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        new float[]{1F, 0F, 0F, 0F}),
                row("child-b", "kb-b", "doc-b", "parent-b", "travel policy evidence",
                        "Travel handbook", "Travel > Claims", "Markdown document > Travel > Claims",
                        "rev:rag-parent-child-v1:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                        new float[]{0F, 1F, 0F, 0F})
        ));

        List<MilvusSearchHit> denseHits = service.searchByKnowledgeBaseIds(
                List.of("kb-a"), new float[]{1F, 0F, 0F, 0F}, 5);

        assertThat(denseHits).singleElement().satisfies(hit -> {
            assertThat(hit.chunkId()).isEqualTo("child-a");
            assertThat(hit.sourceId()).isEqualTo("kb-a");
            assertThat(hit.documentId()).isEqualTo("doc-a");
            assertThat(hit.content()).isEqualTo("carryover policy evidence");
            assertThat(hit.retrievalText()).isEqualTo("retrieval: carryover policy evidence");
            assertThat(hit.parentId()).isEqualTo("parent-a");
            assertThat(hit.rawParentContent()).isEqualTo("raw parent: carryover policy evidence");
            assertThat(hit.documentContext()).isEqualTo("document context: Policy handbook");
            assertThat(hit.contextPrefix()).isEqualTo("context prefix: Leave > Carryover");
            assertThat(hit.sourceLocator()).isEqualTo("Markdown document > Leave > Carryover");
            assertThat(hit.ingestionRevision()).startsWith("rev:rag-parent-child-v1:");
        });
        assertThat(service.searchByKnowledgeBaseIds(
                List.of("kb-missing"), new float[]{1F, 0F, 0F, 0F}, 5)).isEmpty();
        assertThat(service.searchByKnowledgeDocumentIds(
                List.of("doc-a"), new float[]{1F, 0F, 0F, 0F}, 5))
                .singleElement()
                .extracting(MilvusSearchHit::chunkId)
                .isEqualTo("child-a");
        assertThat(service.searchByKnowledgeDocumentIds(
                List.of("doc-missing"), new float[]{1F, 0F, 0F, 0F}, 5)).isEmpty();

        service.deleteByKnowledgeDocumentId("doc-a");

        assertThat(service.searchByKnowledgeBaseIds(
                List.of("kb-a"), new float[]{1F, 0F, 0F, 0F}, 5)).isEmpty();
        assertThat(service.searchByKnowledgeBaseIds(
                List.of("kb-b"), new float[]{0F, 1F, 0F, 0F}, 5))
                .singleElement()
                .extracting(MilvusSearchHit::documentId)
                .isEqualTo("doc-b");
    }

    @Test
    void shouldRoundTripBm25ThroughV2CollectionOnUtf8Jvm() {
        assumeTrue(StandardCharsets.UTF_8.equals(Charset.defaultCharset()),
                "Milvus EmbeddedText requires a UTF-8 JVM default charset");
        service.ensureCollection();
        service.upsertChunks(List.of(row(
                "child-bm25", "kb-bm25", "doc-bm25", "parent-bm25", "carryover policy evidence",
                "Policy handbook", "Leave > Carryover", "Markdown document > Leave > Carryover",
                "rev:rag-parent-child-v1:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                new float[]{1F, 0F, 0F, 0F})));

        assertThat(service.searchByKnowledgeBaseIdsBm25(List.of("kb-bm25"), "carryover", 5))
                .singleElement()
                .extracting(MilvusSearchHit::chunkId)
                .isEqualTo("child-bm25");
        assertThat(service.searchByKnowledgeDocumentIdsBm25(List.of("doc-bm25"), "carryover", 5))
                .singleElement()
                .extracting(MilvusSearchHit::chunkId)
                .isEqualTo("child-bm25");
    }

    @Test
    void shouldRoundTripExactTableIdentifierAndNumberThroughDenseAndBm25() {
        assumeTrue(StandardCharsets.UTF_8.equals(Charset.defaultCharset()),
                "Milvus EmbeddedText requires a UTF-8 JVM default charset");
        service.ensureCollection();
        String tableChild = "| Region | Invoice | Amount |\n"
                + "| --- | --- | --- |\n"
                + "| APAC | Q4-APAC-120045 | 120045 |";
        service.upsertChunks(List.of(row(
                "child-table-apac",
                "kb-table",
                "doc-table",
                "parent-table-apac",
                tableChild,
                "financial-report.xlsx",
                "Revenue",
                "Revenue!A12:C12 (header A1:C1)",
                "rev:rag-parent-child-v1:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
                new float[]{0F, 0F, 1F, 0F})));

        assertThat(service.searchByKnowledgeBaseIds(
                List.of("kb-table"), new float[]{0F, 0F, 1F, 0F}, 5))
                .singleElement()
                .satisfies(hit -> {
                    assertThat(hit.chunkId()).isEqualTo("child-table-apac");
                    assertThat(hit.content()).contains("Q4-APAC-120045", "120045");
                    assertThat(hit.sourceLocator()).isEqualTo("Revenue!A12:C12 (header A1:C1)");
                });
        assertThat(service.searchByKnowledgeBaseIdsBm25(
                List.of("kb-table"), "Q4-APAC-120045", 5))
                .singleElement()
                .extracting(MilvusSearchHit::chunkId)
                .isEqualTo("child-table-apac");
    }

    @Test
    void shouldRoundTripSessionParentChildEvidenceScopeAndDeleteThroughV2Collection() {
        sessionService.ensureCollection();
        sessionService.upsertChunks(List.of(
                sessionRow("11111111-1111-5111-8111-111111111111", "session-a", "file-a",
                        "parent-a", "leave evidence", new float[]{1F, 0F, 0F, 0F}),
                sessionRow("22222222-2222-5222-8222-222222222222", "session-b", "file-b",
                        "parent-b", "travel evidence", new float[]{0F, 1F, 0F, 0F})));

        assertThat(sessionService.searchBySessionFileIds(
                List.of("file-a"), new float[]{1F, 0F, 0F, 0F}, 5))
                .singleElement()
                .satisfies(hit -> {
                    assertThat(hit.chunkId()).isEqualTo("11111111-1111-5111-8111-111111111111");
                    assertThat(hit.sourceId()).isEqualTo("file-a");
                    assertThat(hit.documentId()).isEqualTo("file-a");
                    assertThat(hit.parentId()).isEqualTo("parent-a");
                    assertThat(hit.content()).isEqualTo("leave evidence");
                    assertThat(hit.rawParentContent()).isEqualTo("raw parent: leave evidence");
                    assertThat(hit.documentContext()).isEqualTo("Document type: manual");
                    assertThat(hit.contextPrefix()).isEqualTo("context prefix: leave evidence");
                    assertThat(hit.sourceLocator()).isEqualTo("Slide 2 > block 1");
                    assertThat(hit.ingestionRevision()).startsWith("rev:rag-parent-child-v1:");
                });
        assertThat(sessionService.searchBySessionFileIds(
                List.of("file-b"), new float[]{1F, 0F, 0F, 0F}, 5))
                .singleElement()
                .extracting(MilvusSearchHit::documentId)
                .isEqualTo("file-b");

        sessionService.deleteBySessionFileId("file-a");

        assertThat(sessionService.searchBySessionFileIds(
                List.of("file-a"), new float[]{1F, 0F, 0F, 0F}, 5)).isEmpty();
    }

    @Test
    void shouldRoundTripSessionBm25ThroughV2CollectionOnUtf8Jvm() {
        assumeTrue(StandardCharsets.UTF_8.equals(Charset.defaultCharset()),
                "Milvus EmbeddedText requires a UTF-8 JVM default charset");
        sessionService.ensureCollection();
        sessionService.upsertChunks(List.of(sessionRow(
                "33333333-3333-5333-8333-333333333333", "session-bm25", "file-bm25",
                "parent-bm25", "carryover policy evidence", new float[]{1F, 0F, 0F, 0F})));

        assertThat(sessionService.searchBySessionFileIdsBm25(
                List.of("file-bm25"), "carryover", 5))
                .singleElement()
                .extracting(MilvusSearchHit::chunkId)
                .isEqualTo("33333333-3333-5333-8333-333333333333");
    }

    private KnowledgeBaseMilvusChunkDocument row(String childId,
                                                  String knowledgeBaseId,
                                                  String documentId,
                                                  String parentId,
                                                  String rawChild,
                                                  String documentName,
                                                  String sectionPath,
                                                  String sourceLocator,
                                                  String revision,
                                                  float[] embedding) {
        return new KnowledgeBaseMilvusChunkDocument(
                childId,
                knowledgeBaseId,
                documentId,
                0,
                documentName,
                sectionPath,
                rawChild,
                null,
                "retrieval: " + rawChild,
                rawChild,
                true,
                System.currentTimeMillis(),
                embedding,
                parentId,
                "raw parent: " + rawChild,
                "document context: " + documentName,
                sourceLocator,
                revision,
                "context prefix: " + sectionPath);
    }

    private MilvusChunkDocument sessionRow(String childId,
                                            String sessionId,
                                            String sessionFileId,
                                            String parentId,
                                            String rawChild,
                                            float[] embedding) {
        return new MilvusChunkDocument(
                childId,
                sessionId,
                sessionFileId,
                0,
                "slides.pptx",
                rawChild,
                null,
                "retrieval: " + rawChild,
                rawChild,
                true,
                System.currentTimeMillis(),
                embedding,
                parentId,
                "raw parent: " + rawChild,
                "Document type: manual",
                "Slide 2 > block 1",
                "rev:rag-parent-child-v1:" + "a".repeat(64),
                "context prefix: " + rawChild,
                "Slide 2");
    }
}
