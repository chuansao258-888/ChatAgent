package com.yulong.chatagent.support.persistence.adapter.knowledge;

import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeChunkMapper;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeDocumentMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class V36RagParentChildPostgresIntegrationTest {

    private static final String KNOWLEDGE_BASE_ID = "00000000-0000-0000-0000-000000000101";
    private static final String DOCUMENT_ID = "00000000-0000-0000-0000-000000000102";
    private static final String CHILD_ID = "00000000-0000-5000-8000-000000000103";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    private static DataSource dataSource;
    private static JdbcTemplate jdbcTemplate;
    private static SqlSessionFactory sqlSessionFactory;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        createPreV36Schema();
        executeMigration();
        sqlSessionFactory = buildSqlSessionFactory();
    }

    @BeforeEach
    void resetRows() {
        jdbcTemplate.execute("TRUNCATE TABLE knowledge_chunk, knowledge_document, knowledge_base CASCADE");
        jdbcTemplate.update("INSERT INTO knowledge_base (id) VALUES (CAST(? AS uuid))", KNOWLEDGE_BASE_ID);
    }

    @Test
    void shouldRoundTripRevisionAndEvidenceFieldsThroughMyBatisMappers() {
        LocalDateTime now = LocalDateTime.now();
        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id(DOCUMENT_ID)
                .knowledgeBaseId(KNOWLEDGE_BASE_ID)
                .filename("policy.md")
                .originalFilename("policy.md")
                .mimeType("text/markdown")
                .sizeBytes(42L)
                .storagePath("knowledge/policy.md")
                .parseStatus("PENDING")
                .contentHash("content-hash")
                .retryCount(0)
                .metadata("{}")
                .deleted(false)
                .createdAt(now)
                .updatedAt(now)
                .ingestionRevision("rev:rag-parent-child-v1:content-hash")
                .pipelineVersion("rag-parent-child-v1")
                .build();
        KnowledgeChunkDTO chunk = KnowledgeChunkDTO.builder()
                .id(CHILD_ID)
                .knowledgeDocumentId(DOCUMENT_ID)
                .chunkIndex(0)
                .content("raw child")
                .metadata("{\"documentModelId\":\"doc-model\",\"contextPromptVersion\":\"v2\"}")
                .enabled(true)
                .createdAt(now)
                .updatedAt(now)
                .parentId("a".repeat(64))
                .parentContent("raw parent")
                .documentContext("Document type: policy")
                .contextPrefix("Policy rule context")
                .sourceLocator("Benefits > block 1")
                .ingestionRevision(document.getIngestionRevision())
                .build();

        try (SqlSession session = sqlSessionFactory.openSession(false)) {
            assertThat(session.getMapper(KnowledgeDocumentMapper.class).insert(document)).isEqualTo(1);
            assertThat(session.getMapper(KnowledgeChunkMapper.class).insert(chunk)).isEqualTo(1);
            session.commit();
        }

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            KnowledgeDocumentDTO loadedDocument = session.getMapper(KnowledgeDocumentMapper.class)
                    .selectById(DOCUMENT_ID);
            KnowledgeChunkDTO loadedChunk = session.getMapper(KnowledgeChunkMapper.class)
                    .selectByKnowledgeDocumentId(DOCUMENT_ID).get(0);
            assertThat(loadedDocument.getIngestionRevision()).isEqualTo(document.getIngestionRevision());
            assertThat(loadedDocument.getPipelineVersion()).isEqualTo("rag-parent-child-v1");
            assertThat(loadedChunk.getId()).isEqualTo(CHILD_ID);
            assertThat(loadedChunk.getParentId()).isEqualTo("a".repeat(64));
            assertThat(loadedChunk.getParentContent()).isEqualTo("raw parent");
            assertThat(loadedChunk.getDocumentContext()).isEqualTo("Document type: policy");
            assertThat(loadedChunk.getContextPrefix()).isEqualTo("Policy rule context");
            assertThat(loadedChunk.getSourceLocator()).isEqualTo("Benefits > block 1");
            assertThat(loadedChunk.getIngestionRevision()).isEqualTo(document.getIngestionRevision());
            assertThat(loadedChunk.getMetadata()).contains("documentModelId", "contextPromptVersion");
        }
    }

    @Test
    void documentRowLockShouldSerializeReplacementBeforeOldFinalPublishRecheck() throws Exception {
        insertDocument("rev-1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection replacement = dataSource.getConnection()) {
            replacement.setAutoCommit(false);
            try (Statement statement = replacement.createStatement()) {
                statement.executeQuery("SELECT id FROM knowledge_document WHERE id = '" + DOCUMENT_ID + "'::uuid FOR UPDATE");
                statement.executeUpdate("UPDATE knowledge_document SET ingestion_revision = 'rev-2' WHERE id = '" + DOCUMENT_ID + "'::uuid");
            }

            Future<String> oldPublisherRecheck = executor.submit(() -> {
                try (Connection publisher = dataSource.getConnection()) {
                    publisher.setAutoCommit(false);
                    try (Statement statement = publisher.createStatement();
                         ResultSet rows = statement.executeQuery(
                                 "SELECT ingestion_revision FROM knowledge_document WHERE id = '"
                                         + DOCUMENT_ID + "'::uuid FOR UPDATE")) {
                        String revision = rows.next() ? rows.getString(1) : null;
                        publisher.commit();
                        return revision;
                    }
                }
            });

            assertThatThrownBy(() -> oldPublisherRecheck.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            replacement.commit();
            assertThat(oldPublisherRecheck.get(5, TimeUnit.SECONDS)).isEqualTo("rev-2");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void createPreV36Schema() {
        jdbcTemplate.execute("CREATE TABLE knowledge_base (id UUID PRIMARY KEY)");
        jdbcTemplate.execute("""
                CREATE TABLE knowledge_document (
                    id UUID PRIMARY KEY,
                    knowledge_base_id UUID NOT NULL REFERENCES knowledge_base(id),
                    filename VARCHAR(500) NOT NULL,
                    original_filename VARCHAR(500), mime_type VARCHAR(200), size_bytes BIGINT,
                    storage_path VARCHAR(1000), parse_status VARCHAR(20) NOT NULL,
                    content_hash VARCHAR(128), failed_reason TEXT, indexed_at TIMESTAMP,
                    retry_count INT NOT NULL DEFAULT 0, metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    deleted BOOLEAN NOT NULL DEFAULT FALSE, created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL)
                """);
        jdbcTemplate.execute("""
                CREATE TABLE knowledge_chunk (
                    id UUID PRIMARY KEY, knowledge_document_id UUID NOT NULL REFERENCES knowledge_document(id),
                    chunk_index INT NOT NULL, content TEXT NOT NULL, token_count INT,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb, enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT knowledge_chunk_document_chunk_key UNIQUE (knowledge_document_id, chunk_index))
                """);
        jdbcTemplate.execute("CREATE TABLE chat_session_file (id UUID PRIMARY KEY)");
        jdbcTemplate.execute("CREATE TABLE file_chunk (id UUID PRIMARY KEY)");
    }

    private static void executeMigration() throws Exception {
        ClassPathResource resource = new ClassPathResource(
                "db/migration/V36__rag_parent_child_evidence_preserving.sql");
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static SqlSessionFactory buildSqlSessionFactory() throws Exception {
        Configuration configuration = new Configuration(new Environment(
                "v36-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(KnowledgeDocumentMapper.class);
        configuration.addMapper(KnowledgeChunkMapper.class);
        for (String resource : List.of("mapper/KnowledgeDocumentMapper.xml", "mapper/KnowledgeChunkMapper.xml")) {
            try (InputStream stream = Resources.getResourceAsStream(resource)) {
                new XMLMapperBuilder(stream, configuration, resource, configuration.getSqlFragments()).parse();
            }
        }
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    private static void insertDocument(String revision) {
        jdbcTemplate.update("""
                INSERT INTO knowledge_document
                    (id, knowledge_base_id, filename, parse_status, retry_count, metadata,
                     deleted, created_at, updated_at, ingestion_revision, pipeline_version)
                VALUES (CAST(? AS uuid), CAST(? AS uuid), 'policy.md', 'PENDING', 0, '{}'::jsonb,
                        FALSE, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, 'rag-parent-child-v1')
                """, DOCUMENT_ID, KNOWLEDGE_BASE_ID, revision);
    }
}
