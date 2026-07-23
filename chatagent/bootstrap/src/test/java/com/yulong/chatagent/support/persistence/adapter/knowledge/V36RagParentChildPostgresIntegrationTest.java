package com.yulong.chatagent.support.persistence.adapter.knowledge;

import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import com.yulong.chatagent.support.persistence.mapper.ChatSessionFileMapper;
import com.yulong.chatagent.support.persistence.mapper.FileChunkMapper;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeChunkMapper;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeDocumentMapper;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeEnrichmentDraftMapper;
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
    private static final String SESSION_FILE_ID = "00000000-0000-0000-0000-000000000201";
    private static final String SESSION_CHILD_ID = "00000000-0000-5000-8000-000000000202";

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
        jdbcTemplate.execute("TRUNCATE TABLE file_chunk, chat_session_file, knowledge_chunk, knowledge_document, knowledge_base CASCADE");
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
    void shouldPersistAndCleanRevisionScopedEnrichmentDrafts() {
        insertDocument("rev-1");
        LocalDateTime now = LocalDateTime.now();
        KnowledgeEnrichmentDraftDTO oldDraft = draft("rev-1", "CHILD", "child-1", "old", now);
        KnowledgeEnrichmentDraftDTO currentDraft = draft("rev-2", "DOCUMENT", "document", "current", now);

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            KnowledgeEnrichmentDraftMapper mapper = session.getMapper(KnowledgeEnrichmentDraftMapper.class);
            assertThat(mapper.upsert(oldDraft)).isEqualTo(1);
            jdbcTemplate.update("UPDATE knowledge_document SET ingestion_revision = 'rev-2' WHERE id = CAST(? AS uuid)",
                    DOCUMENT_ID);
            assertThat(mapper.upsert(currentDraft)).isEqualTo(1);
            assertThat(mapper.upsert(draft("rev-1", "CHILD", "child-2", "stale", now))).isZero();
            assertThat(mapper.selectByDocumentRevisionAndStage(DOCUMENT_ID, "rev-2", "DOCUMENT"))
                    .singleElement()
                    .extracting(KnowledgeEnrichmentDraftDTO::getResult)
                    .isEqualTo("current");

            assertThat(mapper.deleteOtherRevisions(DOCUMENT_ID, "rev-2")).isEqualTo(1);
            assertThat(mapper.selectByDocumentRevisionAndStage(DOCUMENT_ID, "rev-1", "CHILD")).isEmpty();
            assertThat(mapper.deleteRevision(DOCUMENT_ID, "rev-2")).isEqualTo(1);
            assertThat(mapper.selectByDocumentRevisionAndStage(DOCUMENT_ID, "rev-2", "DOCUMENT")).isEmpty();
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

    @Test
    void shouldRoundTripSessionRevisionAndParentChildEvidenceThroughMyBatisMappers() {
        LocalDateTime now = LocalDateTime.now();
        ChatSessionFileDTO sessionFile = ChatSessionFileDTO.builder()
                .id(SESSION_FILE_ID)
                .sessionId("session-1")
                .filename("slides.pptx")
                .originalFilename("slides.pptx")
                .mimeType("application/vnd.openxmlformats-officedocument.presentationml.presentation")
                .sizeBytes(64L)
                .storagePath("sessions/session-1/slides.pptx")
                .status("UPLOADED")
                .parseStatus("PENDING")
                .metadata("{}")
                .contentHash("session-content-hash")
                .ingestionRevision("rev:rag-parent-child-v1:session-content-hash")
                .pipelineVersion("rag-parent-child-v1")
                .createdAt(now)
                .updatedAt(now)
                .build();
        FileChunkDTO child = FileChunkDTO.builder()
                .id(SESSION_CHILD_ID)
                .sessionFileId(SESSION_FILE_ID)
                .chunkIndex(0)
                .content("raw session child")
                .metadata("{\"contextPromptVersion\":\"v2\"}")
                .enabled(true)
                .createdAt(now)
                .updatedAt(now)
                .parentId("b".repeat(64))
                .parentContent("raw session parent")
                .documentContext("Document type: manual")
                .contextPrefix("Session-specific context")
                .sourceLocator("Slide 2 > block 1")
                .ingestionRevision(sessionFile.getIngestionRevision())
                .build();

        try (SqlSession session = sqlSessionFactory.openSession(false)) {
            assertThat(session.getMapper(ChatSessionFileMapper.class).insert(sessionFile)).isEqualTo(1);
            assertThat(session.getMapper(FileChunkMapper.class).insertBatch(List.of(child))).isEqualTo(1);
            session.commit();
        }

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ChatSessionFileDTO loadedFile = session.getMapper(ChatSessionFileMapper.class)
                    .selectById(SESSION_FILE_ID);
            FileChunkDTO loadedChild = session.getMapper(FileChunkMapper.class)
                    .selectBySessionFileId(SESSION_FILE_ID).get(0);
            assertThat(loadedFile.getContentHash()).isEqualTo("session-content-hash");
            assertThat(loadedFile.getIngestionRevision()).isEqualTo(sessionFile.getIngestionRevision());
            assertThat(loadedFile.getPipelineVersion()).isEqualTo("rag-parent-child-v1");
            assertThat(loadedChild.getParentId()).isEqualTo("b".repeat(64));
            assertThat(loadedChild.getParentContent()).isEqualTo("raw session parent");
            assertThat(loadedChild.getDocumentContext()).isEqualTo("Document type: manual");
            assertThat(loadedChild.getContextPrefix()).isEqualTo("Session-specific context");
            assertThat(loadedChild.getSourceLocator()).isEqualTo("Slide 2 > block 1");
            assertThat(loadedChild.getIngestionRevision()).isEqualTo(sessionFile.getIngestionRevision());
        }
    }

    @Test
    void sessionFileRowLockShouldMakeOldPublisherObserveCommittedDetach() throws Exception {
        insertSessionFile("rev-1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection detach = dataSource.getConnection()) {
            detach.setAutoCommit(false);
            try (Statement statement = detach.createStatement()) {
                statement.executeQuery("SELECT id FROM chat_session_file WHERE id = '" + SESSION_FILE_ID + "'::uuid FOR UPDATE");
                statement.executeUpdate("DELETE FROM chat_session_file WHERE id = '" + SESSION_FILE_ID + "'::uuid");
            }

            Future<String> oldPublisherRecheck = executor.submit(() -> {
                try (Connection publisher = dataSource.getConnection()) {
                    publisher.setAutoCommit(false);
                    try (Statement statement = publisher.createStatement();
                         ResultSet rows = statement.executeQuery(
                                 "SELECT ingestion_revision FROM chat_session_file WHERE id = '"
                                         + SESSION_FILE_ID + "'::uuid FOR UPDATE")) {
                        String revision = rows.next() ? rows.getString(1) : null;
                        publisher.commit();
                        return revision;
                    }
                }
            });

            assertThatThrownBy(() -> oldPublisherRecheck.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            detach.commit();
            assertThat(oldPublisherRecheck.get(5, TimeUnit.SECONDS)).isNull();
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
        jdbcTemplate.execute("""
                CREATE TABLE chat_session_file (
                    id UUID PRIMARY KEY, session_id VARCHAR(64) NOT NULL,
                    filename VARCHAR(500) NOT NULL, original_filename VARCHAR(500) NOT NULL,
                    mime_type VARCHAR(255) NOT NULL, size_bytes BIGINT NOT NULL,
                    storage_path VARCHAR(1000) NOT NULL, status VARCHAR(50) NOT NULL,
                    parse_status VARCHAR(50) NOT NULL, metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL)
                """);
        jdbcTemplate.execute("""
                CREATE TABLE file_chunk (
                    id UUID PRIMARY KEY, session_file_id UUID NOT NULL REFERENCES chat_session_file(id),
                    chunk_index INT NOT NULL, content TEXT NOT NULL, token_count INT,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb, enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT file_chunk_session_file_id_chunk_index_key UNIQUE (session_file_id, chunk_index))
                """);
    }

    private static void executeMigration() throws Exception {
        ClassPathResource resource = new ClassPathResource(
                "db/migration/V36__rag_parent_child_evidence_preserving.sql");
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
            ClassPathResource phaseTwo = new ClassPathResource(
                    "db/migration/V37__session_file_parent_child_idempotency.sql");
            statement.execute(new String(phaseTwo.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            ClassPathResource enrichmentDraft = new ClassPathResource(
                    "db/migration/V39__knowledge_enrichment_draft.sql");
            statement.execute(new String(enrichmentDraft.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static SqlSessionFactory buildSqlSessionFactory() throws Exception {
        Configuration configuration = new Configuration(new Environment(
                "v36-test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(KnowledgeDocumentMapper.class);
        configuration.addMapper(KnowledgeChunkMapper.class);
        configuration.addMapper(ChatSessionFileMapper.class);
        configuration.addMapper(FileChunkMapper.class);
        configuration.addMapper(KnowledgeEnrichmentDraftMapper.class);
        for (String resource : List.of(
                "mapper/KnowledgeDocumentMapper.xml", "mapper/KnowledgeChunkMapper.xml",
                "mapper/ChatSessionFileMapper.xml", "mapper/FileChunkMapper.xml",
                "mapper/KnowledgeEnrichmentDraftMapper.xml")) {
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

    private static KnowledgeEnrichmentDraftDTO draft(String revision,
                                                       String stage,
                                                       String itemKey,
                                                       String result,
                                                       LocalDateTime now) {
        return KnowledgeEnrichmentDraftDTO.builder()
                .knowledgeDocumentId(DOCUMENT_ID)
                .ingestionRevision(revision)
                .stage(stage)
                .itemKey(itemKey)
                .inputHash("a".repeat(64))
                .result(result)
                .modelId("model")
                .promptVersion("v1")
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private static void insertSessionFile(String revision) {
        jdbcTemplate.update("""
                INSERT INTO chat_session_file (
                    id, session_id, filename, original_filename, mime_type, size_bytes,
                    storage_path, status, parse_status, metadata, created_at, updated_at,
                    content_hash, ingestion_revision, pipeline_version)
                VALUES (CAST(? AS uuid), 'session-1', 'doc.txt', 'doc.txt', 'text/plain', 4,
                    'sessions/doc.txt', 'UPLOADED', 'PENDING', '{}'::jsonb, NOW(), NOW(),
                    'hash', ?, 'rag-parent-child-v1')
                """, SESSION_FILE_ID, revision);
    }
}
