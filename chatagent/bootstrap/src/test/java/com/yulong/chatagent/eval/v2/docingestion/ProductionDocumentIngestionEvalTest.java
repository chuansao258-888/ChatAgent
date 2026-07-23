package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.yulong.chatagent.context.LoginUser;
import com.yulong.chatagent.context.UserContext;
import com.yulong.chatagent.knowledge.application.KnowledgeDocumentFacadeService;
import com.yulong.chatagent.knowledge.model.response.UploadKnowledgeDocumentResponse;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeChunkRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.mq.outbox.OutboxPollingPublisher;
import com.yulong.chatagent.mq.outbox.OutboxRepository;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.application.FormattedRetrievalPrompt;
import com.yulong.chatagent.rag.application.RetrievalHitFormatter;
import com.yulong.chatagent.rag.embedding.OllamaEmbeddingClient;
import com.yulong.chatagent.rag.ingestion.enhance.DocumentEnhancerProperties;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.model.RetrievalHit;
import com.yulong.chatagent.rag.retrieve.KnowledgeBaseSimilaritySearcher;
import com.yulong.chatagent.rag.retrieve.KnowledgeBaseSimilaritySearcher.RankedCandidateHit;
import com.yulong.chatagent.rag.retrieve.RerankerProperties;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexService;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import com.yulong.chatagent.support.dto.KnowledgeBaseDTO;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import com.yulong.chatagent.support.persistence.entity.MqOutbox;
import com.yulong.chatagent.user.model.dto.UserDTO;
import com.yulong.chatagent.user.port.UserRepository;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.opentest4j.TestAbortedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Production document-ingestion real-retrieval evaluation.
 *
 * <p>The accepted-size path downloads 200+ real public documents across SEC HTML,
 * PDF, DOCX, XLSX, and web/Markdown families, uploads them through the production
 * administrator facade, publishes ingestion through outbox/RabbitMQ, lets
 * {@code KnowledgeIngestTaskListener} call the production ingestion service, verifies
 * chunks/Milvus, generates grounded retrieval rows, and exports a Phase 3-compatible
 * dataset root for {@code tune-suite --suite doc-ingestion-retrieval}.</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "chatagent.mq.dispatchers.agent-run-enabled=false",
                "rag.retrieval.top-k=${chatagent.eval.docIngestion.topK:3}",
                "rag.retrieval.candidate-k=${chatagent.eval.docIngestion.candidateK:12}",
                "rag.retrieval.rrf-k=${chatagent.eval.docIngestion.rrfK:60}"
        }
)
@ActiveProfiles("eval-real-doc-ingestion")
@Tag("eval-v2")
@Tag("eval-real")
@ExtendWith(ProductionDocumentIngestionInfrastructureCondition.class)
class ProductionDocumentIngestionEvalTest {

    private static final String ACCEPTED_PROVIDER = "zai";
    private static final String ACCEPTED_MODEL_ID = "glm-5.1";
    private static final String ACCEPTED_CLIENT_KEY = "glm-5.1";
    private static final String ACCEPTED_API_KEY_ENV = "CHATAGENT_ZAI_CODING_API_KEY";
    private static final String RUN_ID = resolveRunId();
    private static final String DATASET_ID = "doc-ingestion-retrieval-v1";
    // B3.3 final evaluation contract: candidateK=12 is the sole candidate-count authority
    // and rerank input identity (RAG-RR-AC-008). rerankerMaxCandidates is no longer an
    // independent input; it is recorded only as candidateK-derived compatibility evidence
    // so historical artifact-schema readers keep validating.
    private static final int TOP_K = Integer.getInteger("chatagent.eval.docIngestion.topK", 3);
    private static final int CANDIDATE_K = Integer.getInteger("chatagent.eval.docIngestion.candidateK", 12);
    private static final int RRF_K = Integer.getInteger("chatagent.eval.docIngestion.rrfK", 60);
    private static final Duration DOCUMENT_TIMEOUT = Duration.ofSeconds(
            Long.getLong("chatagent.eval.docIngestion.documentTimeoutSeconds", 300L));
    private static final Duration INDEX_SETTLE_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern HREF_PATTERN = Pattern.compile("href=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final String DEFAULT_MANUAL_QUESTION_SET =
            "/eval/v2/datasets/doc-ingestion/manual-smoke-questions-v1.json";
    private static final String DEFAULT_ACCEPTED_QUESTION_SET =
            "/eval/v2/datasets/doc-ingestion/manual-accepted-questions-v1.json";
    private static final String DEFAULT_ACCEPTED_QUESTION_MANIFEST =
            "/eval/v2/datasets/doc-ingestion/manual-accepted-questions-v1.manifest.json";
    private static final Path FROZEN_SOURCE_MANIFEST_PATH = Path.of(
            "..", "artifacts", "eval", "phase10a", "doc-ingestion-full-ee056c79", "source-manifest.json");
    private static final String FROZEN_SOURCE_MANIFEST_HASH =
            "sha256:f190f7af6eb36959954937afef3540566a1e20d46d9f2e8f548fa48c22a29238";
    private static final Map<String, String> FROZEN_SOURCE_REPLAY_OVERRIDES = Map.of(
            "https://www.cms.gov/files/document/cmd-public-directory-october-2025.xlsx",
            "https://web.archive.org/web/20251120223742id_/https://www.cms.gov/files/document/"
                    + "cmd-public-directory-october-2025.xlsx",
            "https://raw.githubusercontent.com/json-schema-org/json-schema-spec/main/README.md",
            "https://raw.githubusercontent.com/json-schema-org/json-schema-spec/"
                    + "3493890217c8f1f1b5247ae9bd7317cb9f68ddb9/README.md",
            "https://raw.githubusercontent.com/cncf/toc/main/README.md",
            "https://raw.githubusercontent.com/cncf/toc/"
                    + "d91c7ecf8d77de8dc864a1884cb735142185c11d/README.md");
    private static final Set<String> FROZEN_PARSED_SPREADSHEET_REPLAYS = Set.of(
            "https://www.cms.gov/files/document/"
                    + "800-002-cms-fiscal-year-forecast-opportunities-04june2026.xlsx");
    private static final Path BASELINE_DATASET_PATH = Path.of(
            "..", "artifacts", "eval", "phase10a", "doc-ingestion-full-ee056c79",
            "datasets", "doc-ingestion", "doc-ingestion-retrieval-v1.jsonl");
    private static final String BASELINE_DATASET_HASH =
            "sha256:cf63e75c1d242211771e4634640354287c762fe95d387a1a0a358cd0ddda4da5";
    private static final int FROZEN_SOURCE_COUNT = 200;
    private static final int BASELINE_DATASET_ROW_COUNT = 585;
    private static final Map<String, Double> BASELINE_ORACLE_RECALL_BY_FORMAT = Map.of(
            "PDF", 0.946,
            "DOCX", 0.904,
            "XLSX", 0.791
    );
    private static final double NON_HTML_ORACLE_REGRESSION_TOLERANCE = 0.03;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final Map<String, Integer> ACCEPTED_FORMAT_TARGETS = Map.of(
            "SEC_HTML", 50,
            "PDF", 20,
            "DOCX", 40,
            "XLSX", 45,
            "WEB_MD", 45
    );
    private static final Set<String> EVALUATION_FORMATS = parseEvaluationFormats(
            System.getProperty("chatagent.eval.docIngestion.formats"));

    private static final List<SourceFile> SMOKE_CATALOG = List.of(
            direct("https://www.rfc-editor.org/rfc/rfc7540.txt", "rfc7540-http2.txt", "text/plain",
                    "ietf-rfc", "WEB_MD", "Trust Legal Provisions - freely distributable (IETF, 2015)", "calibration"),
            direct("https://www.rfc-editor.org/rfc/rfc9110.txt", "rfc9110-http-semantics.txt", "text/plain",
                    "ietf-rfc", "WEB_MD", "Trust Legal Provisions - freely distributable (IETF, 2022)", "development"),
            direct("https://www.irs.gov/pub/irs-pdf/p1.pdf", "irs-publication-1-taxpayer-rights.pdf", "application/pdf",
                    "irs-publications", "PDF", "Public domain (U.S. Internal Revenue Service)", "calibration"),
            direct("https://www.irs.gov/pub/irs-pdf/p501.pdf", "irs-publication-501-dependents.pdf", "application/pdf",
                    "irs-publications", "PDF", "Public domain (U.S. Internal Revenue Service)", "development"),
            direct("https://www.w3.org/TR/WCAG22/", "wcag-22.html", "text/html",
                    "w3c", "WEB_MD", "W3C Software and Document License", "calibration"),
            direct("https://www.w3.org/TR/png-3/", "png-third-edition.html", "text/html",
                    "w3c", "WEB_MD", "W3C Software and Document License", "holdout"),
            direct("https://raw.githubusercontent.com/asyncapi/spec/v2.6.0/spec/asyncapi.md", "asyncapi-spec.md", "text/markdown",
                    "asyncapi", "WEB_MD", "CC-BY-4.0 (AsyncAPI Initiative)", "calibration"),
            direct("https://raw.githubusercontent.com/OAI/OpenAPI-Specification/main/README.md", "openapi-readme.md", "text/markdown",
                    "oai", "WEB_MD", "Apache-2.0 (OpenAPI Initiative)", "holdout"),
            direct("https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/expanded-tables/wfl-girls-zscore-expanded-table.xlsx",
                    "wfl-girls-zscore-expanded-table.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "who-child-growth", "XLSX", "CC-BY-3.0-IGO (WHO Child Growth Standards)", "calibration"),
            direct("https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/expanded-tables/wfl-boys-zscore-expanded-table.xlsx",
                    "wfl-boys-zscore-expanded-table.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "who-child-growth", "XLSX", "CC-BY-3.0-IGO (WHO Child Growth Standards)", "development"),
            direct("https://www.cms.gov/files/document/determination-lis-ineligibility.docx",
                    "determination-lis-ineligibility.docx",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "cms-model-materials", "DOCX", "Public CMS model material", "holdout"),
            fixture("phase05-representative-slides.pptx",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "PPTX"),
            fixture("phase05-representative-table.csv", "text/csv", "CSV")
    );

    private static final List<SourceFile> PHASE05_REPRESENTATIVE_CATALOG = List.of(
            fixture("phase05-representative.pdf", "application/pdf", "PDF"),
            fixture("phase05-representative.docx",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "DOCX"),
            fixture("phase05-representative-slides.pptx",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation", "PPTX"),
            fixture("phase05-representative.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "XLSX"),
            fixture("phase05-representative-table.csv", "text/csv", "CSV"),
            fixture("phase05-representative.html", "text/html", "WEB_MD"),
            fixture("phase05-representative.md", "text/markdown", "WEB_MD")
    );

    @Autowired
    private KnowledgeDocumentFacadeService knowledgeDocumentFacadeService;

    @Autowired
    private OutboxPollingPublisher outboxPollingPublisher;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private KnowledgeBaseRepository knowledgeBaseRepository;

    @Autowired
    private KnowledgeDocumentRepository knowledgeDocumentRepository;

    @Autowired
    private KnowledgeChunkRepository knowledgeChunkRepository;

    @Autowired
    private DocumentStorageService documentStorageService;

    @Autowired
    private KnowledgeBaseSimilaritySearcher kbSearcher;

    @Autowired
    private RetrievalHitFormatter retrievalHitFormatter;

    @Autowired
    private RerankerProperties rerankerProperties;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private KnowledgeBaseMilvusIndexer milvusIndexer;

    @Autowired
    private KnowledgeBaseMilvusIndexService milvusIndexService;

    @Autowired
    private OllamaEmbeddingClient embeddingClient;

    @Autowired
    private DocumentEnhancerProperties documentEnhancerProperties;

    @Autowired
    private ContextualChunkEnricherProperties contextualChunkEnricherProperties;

    @Autowired
    private UserRepository userRepository;

    private final List<String> evalKbIds = new ArrayList<>();
    private final List<String> evalDocIds = new ArrayList<>();
    private final List<String> evalStoragePaths = new ArrayList<>();
    private String evalUserId;
    private Map<String, String> frozenSourceHashes = Map.of();
    private boolean resumableRun;
    private boolean evaluationSucceeded;
    private boolean explicitCleanupRequested;
    private Path artifactsDir;
    private DocumentIngestionRunStateStore runStateStore;
    private DocumentIngestionRunStateStore.RunState runState;
    private int discardedVlmTriggerAttempts;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final ObjectMapper jsonlMapper = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    @BeforeEach
    void prepareEvalKnowledgeBase(TestInfo testInfo) throws Exception {
        String methodName = testInfo.getTestMethod().orElseThrow().getName();
        resumableRun = methodName.equals("productionDocumentIngestionMqMineruRetrievalExport")
                || methodName.equals("cleanupDocumentIngestionRun");
        if (!resumableRun) {
            createEvalKnowledgeBase();
            return;
        }

        artifactsDir = artifactsDirForRun();
        Files.createDirectories(artifactsDir);
        runStateStore = new DocumentIngestionRunStateStore(artifactsDir, objectMapper);
        Optional<DocumentIngestionRunStateStore.RunState> stored = methodName.equals("cleanupDocumentIngestionRun")
                ? runStateStore.load(RUN_ID)
                : runStateStore.load(RUN_ID, evaluationIdentity());

        if (methodName.equals("cleanupDocumentIngestionRun")) {
            assertThat(stored)
                    .as("No resumable document-ingestion run exists for runId=%s", RUN_ID)
                    .isPresent();
            runState = stored.orElseThrow();
            discardedVlmTriggerAttempts = runState.discardedVlmTriggerAttempts();
            trackKnowledgeBaseResources(runState.knowledgeBaseId());
            return;
        }

        if (stored.isPresent()) {
            DocumentIngestionRunStateStore.RunState candidate = stored.orElseThrow();
            KnowledgeBaseDTO knowledgeBase = knowledgeBaseRepository.findById(candidate.knowledgeBaseId());
            if (knowledgeBase != null) {
                assertThat(knowledgeBase.getName())
                        .as("run-state knowledge base must belong to runId=%s", RUN_ID)
                        .isEqualTo(evalKnowledgeBaseName());
                runState = candidate;
                discardedVlmTriggerAttempts = candidate.discardedVlmTriggerAttempts();
                trackKnowledgeBaseResources(candidate.knowledgeBaseId());
                System.out.printf("[%s] Resuming knowledge base %s with %d completed source checkpoints%n",
                        RUN_ID, candidate.knowledgeBaseId(), candidate.sources().size());
                return;
            }
            System.out.printf("[%s] Run-state knowledge base is absent; starting a fresh corpus%n", RUN_ID);
        }

        String kbId = createEvalKnowledgeBase();
        runState = runStateStore.create(RUN_ID, kbId, evaluationIdentity());
    }

    private String evaluationIdentity() {
        return DocumentIngestionRunStateStore.sha256(String.join("\n",
                "acceptedSize=" + acceptedSizeRun(),
                "b3BaselineReplay=" + b3BaselineReplayRun(),
                "sourceManifestHash=" + FROZEN_SOURCE_MANIFEST_HASH,
                "topK=" + TOP_K,
                "candidateK=" + CANDIDATE_K,
                "rrfK=" + RRF_K,
                "evaluationFormats=" + EVALUATION_FORMATS.stream().sorted().collect(Collectors.joining(",")),
                "pdfVlmGate=persisted-aggregate-zero-v1",
                "documentModel=" + documentEnhancerProperties.getModelId(),
                "documentPrompt=" + documentEnhancerProperties.getPromptVersion(),
                "childModel=" + contextualChunkEnricherProperties.getModelId(),
                "childPrompt=" + contextualChunkEnricherProperties.getPromptVersion(),
                "gitSha=" + evalEvidenceProperty("gitSha"),
                "workingTreeContentSha256=" + evalEvidenceProperty("workingTreeContentSha256")));
    }

    private String createEvalKnowledgeBase() {
        String kbId = UUID.randomUUID().toString();
        KnowledgeBaseDTO kb = KnowledgeBaseDTO.builder()
                .id(kbId)
                .createdBy(evalUserId())
                .name(evalKnowledgeBaseName())
                .description("Phase 10a production document ingestion full-chain eval")
                .visibility("private")
                .status("ACTIVE")
                .metadata("{}")
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        knowledgeBaseRepository.save(kb);
        evalKbIds.add(kbId);
        return kbId;
    }

    @AfterEach
    void cleanupEvalResources() {
        UserContext.clear();
        if (resumableRun && !evaluationSucceeded && !explicitCleanupRequested) {
            System.out.printf("[%s] Evaluation did not finish; preserving KB and checkpoints for resume%n", RUN_ID);
            return;
        }
        for (String docId : evalDocIds) {
            try {
                milvusIndexer.deleteByKnowledgeDocumentId(docId);
            } catch (Exception ignored) {
            }
            try {
                knowledgeChunkRepository.deleteByKnowledgeDocumentId(docId);
            } catch (Exception ignored) {
            }
        }
        for (String storagePath : evalStoragePaths) {
            try {
                documentStorageService.deleteFile(storagePath);
            } catch (Exception ignored) {
            }
        }
        for (String docId : evalDocIds) {
            try {
                knowledgeDocumentRepository.deleteById(docId);
            } catch (Exception ignored) {
            }
        }
        for (String kbId : evalKbIds) {
            try {
                knowledgeBaseRepository.deleteById(kbId);
            } catch (Exception ignored) {
            }
        }
        if (resumableRun && runStateStore != null
                && runState != null
                && knowledgeBaseRepository.findById(runState.knowledgeBaseId()) == null) {
            try {
                runStateStore.delete();
                new DocumentIngestionQueryCheckpointStore(
                        artifactsDir.resolve("b3.2-query-checkpoint.jsonl"), jsonlMapper).delete();
                new DocumentIngestionQueryCheckpointStore(
                        artifactsDir.resolve("b3.3-query-checkpoint.jsonl"), jsonlMapper).delete();
                new DocumentIngestionQueryCheckpointStore(
                        artifactsDir.resolve("b3-clean-question").resolve("b3.3-query-checkpoint.jsonl"), jsonlMapper).delete();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "chatagent.eval.docIngestion.cleanup", matches = "true")
    void cleanupDocumentIngestionRun() {
        explicitCleanupRequested = true;
        assertThat(evalKbIds).containsExactly(runState.knowledgeBaseId());
    }

    @Test
    void productionDocumentIngestionMqMineruRetrievalExport() throws Exception {
        boolean acceptedSize = acceptedSizeRun();
        String kbId = runState.knowledgeBaseId();

        List<SourceFile> catalog = acceptedSize
                ? selectEvaluationCatalog(buildAcceptedCatalog(), EVALUATION_FORMATS)
                : SMOKE_CATALOG;
        if (acceptedSize) {
            frozenSourceHashes = loadFrozenSourceHashes();
        }
        List<IngestedDocument> ingestedDocs = new ArrayList<>();
        List<DocumentFailure> failures = new ArrayList<>();
        Map<String, byte[]> archiveCache = new HashMap<>();
        Map<String, Integer> successByFormat = new LinkedHashMap<>();
        Map<String, Integer> targets = acceptedSize
                ? selectEvaluationTargets(EVALUATION_FORMATS)
                : smokeTargets();

        for (SourceFile source : catalog) {
            if (acceptedSize && successByFormat.getOrDefault(source.format(), 0) >= targets.getOrDefault(source.format(), 0)) {
                continue;
            }
            try {
                IngestedDocument ingested = ingestWithZeroVlmRetry(kbId, source, archiveCache);
                ingestedDocs.add(ingested);
                successByFormat.merge(source.format(), 1, Integer::sum);
                if (acceptedSize && targetsSatisfied(successByFormat, targets)) {
                    break;
                }
            } catch (TestAbortedException e) {
                throw e;
            } catch (Exception e) {
                failures.add(new DocumentFailure(source, e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }

        if (acceptedSize) {
            assertAcceptedSourceCoverage(successByFormat, targets, failures);
            if (EVALUATION_FORMATS.contains("PDF")) {
                assertAcceptedMineruCoverage(ingestedDocs);
            }
            if (EVALUATION_FORMATS.contains("SEC_HTML")) {
                assertB3EvidenceExportGate(ingestedDocs);
            }

            if (b3BaselineReplayRun()) {
                if (completedB3BaselineReplayExists(artifactsDir)) {
                    System.out.printf("[%s] Resume SKIP completed B3.2 export (200 sources / 585 queries)%n", RUN_ID);
                } else {
                    runB3BaselineReplay(ingestedDocs, failures, kbId, artifactsDir);
                }
                runB3CleanQuestionEvaluation(
                        ingestedDocs,
                        failures,
                        kbId,
                        artifactsDir.resolve("b3-clean-question"));
            } else {
                runB3CleanQuestionEvaluation(ingestedDocs, failures, kbId, artifactsDir);
            }
        } else {
            assertThat(ingestedDocs).hasSizeGreaterThanOrEqualTo(5);
            assertRepresentativeFormatRetrievalAndCitation(ingestedDocs, kbId);

            ManualQuestionSet manualQuestionSet = loadManualQuestionSet();
            List<GroundedQuery> allQueries = bindManualQuestions(ingestedDocs, manualQuestionSet);
            assertManualQuestionsSafe(allQueries);
            assertThat(allQueries).hasSize(manualQuestionSet.questions().size());

            List<QueryResult> results = performRetrieval(allQueries, kbId);
            double hitAtK = computeFinalHitAtK(results, TOP_K);
            double contextRecallAtK = computeFinalContextRecallAtK(results, TOP_K);
            double mrr = computeFinalMrr(results);

            exportDatasetRoot(results, ingestedDocs, failures, kbId, artifactsDir);

            assertThat(hitAtK)
                    .as("post-rerank hit@K should be > 0; a real retrieval export with all misses is not useful")
                    .isGreaterThan(0.0);

            System.out.printf("[%s] Phase 10a smoke complete: files=%d, queries=%d, hit@K=%.3f, recall@K=%.3f, MRR=%.3f%n",
                    RUN_ID, ingestedDocs.size(), allQueries.size(), hitAtK, contextRecallAtK, mrr);
            System.out.printf("[%s] Artifacts at: %s%n", RUN_ID, artifactsDir);
        }
        evaluationSucceeded = true;
    }

    private boolean completedB3BaselineReplayExists(Path root) throws Exception {
        Path exportManifestPath = root.resolve("b3-export-manifest.json");
        Path datasetManifestPath = root.resolve(
                Path.of("manifests", "datasets", DATASET_ID + ".json"));
        Path metricsPath = root.resolve("metrics.json");
        if (!Files.isRegularFile(exportManifestPath)
                || !Files.isRegularFile(datasetManifestPath)
                || !Files.isRegularFile(metricsPath)) {
            return false;
        }
        JsonNode exportManifest = objectMapper.readTree(exportManifestPath.toFile());
        JsonNode datasetManifest = objectMapper.readTree(datasetManifestPath.toFile());
        JsonNode metrics = objectMapper.readTree(metricsPath.toFile());
        String datasetHash = exportManifest.path("datasetHash").asText();
        Path datasetPath = root.resolve(datasetManifest.path("localPath").asText()).normalize();
        assertThat(exportManifest.path("runId").asText()).isEqualTo(RUN_ID);
        assertThat(datasetManifest.path("recordCount").asInt()).isEqualTo(BASELINE_DATASET_ROW_COUNT);
        assertThat(datasetManifest.path("groupCount").asInt()).isEqualTo(FROZEN_SOURCE_COUNT);
        assertThat(datasetManifest.path("datasetHash").asText()).isEqualTo(datasetHash);
        assertThat(datasetPath).isRegularFile();
        assertThat(manifestHash(datasetPath)).isEqualTo(datasetHash);
        assertThat(metrics.path("queryCount").asInt()).isEqualTo(BASELINE_DATASET_ROW_COUNT);
        assertThat(metrics.path("documentCount").asInt()).isEqualTo(FROZEN_SOURCE_COUNT);
        assertThat(metrics.path("topK").asInt()).isEqualTo(TOP_K);
        return true;
    }

    @Test
    @Tag("phase04-pdf-smoke")
    void productionPdfIngestionSubset() throws Exception {
        SourceFile pdfSource = SMOKE_CATALOG.stream()
                .filter(source -> "PDF".equals(source.format()))
                .findFirst()
                .orElseThrow();

        IngestedDocument ingested = ingestWithZeroVlmRetry(
                evalKbIds.get(0), pdfSource, new HashMap<>());

        assertThat(ingested.mqTrace().consumerCompleted()).isTrue();
        assertThat(ingested.mqTrace().parseStatus()).isEqualTo("COMPLETED");
        assertThat(ingested.milvusEvidence()).isTrue();
        assertThat(ingested.mineru().selected()).isTrue();
        assertThat(ingested.mineru().engineId()).isEqualTo("mineru");
        assertThat(ingested.mineru().fallbackEvidenceValid()).isTrue();
        assertThat(ingested.mineru().pageLlmFallbackCount()).isZero();
        assertThat(ingested.mineru().evidenceFields())
                .contains("engineId", "vdpStatus", "contentOrigin", "pageState",
                        "pageLlmFallback", "pageLlmFallbackCount");
        assertThat(ingested.chunks())
                .isNotEmpty()
                .anySatisfy(chunk -> assertThat(chunk.getSourceLocator()).startsWith("Page "));
    }

    @Test
    @Tag("phase05-representative-smoke")
    void productionPhase05RepresentativeFormats() throws Exception {
        assertThat(documentEnhancerProperties.getModelId()).isEqualTo(ACCEPTED_CLIENT_KEY);
        assertThat(contextualChunkEnricherProperties.getModelId()).isEqualTo(ACCEPTED_CLIENT_KEY);
        assertThat(parserForSource(fixture("legacy.doc", "application/msword", "DOC")))
                .isEqualTo("TikaDocumentParser");
        assertThat(parserForSource(fixture("legacy.xls", "application/vnd.ms-excel", "XLS")))
                .isEqualTo("SpreadsheetDocumentParser");
        assertThat(parserForSource(fixture("slides.pptx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation", "PPTX")))
                .isEqualTo("PowerPointDocumentParser");
        assertThat(parserForSource(fixture("table.csv", "text/csv", "CSV")))
                .isEqualTo("CsvDocumentParser");

        String kbId = evalKbIds.get(0);
        List<IngestedDocument> ingestedDocs = new ArrayList<>();
        Map<String, byte[]> archiveCache = new HashMap<>();
        for (SourceFile source : PHASE05_REPRESENTATIVE_CATALOG) {
            ingestedDocs.add(ingestWithZeroVlmRetry(kbId, source, archiveCache));
        }

        assertThat(ingestedDocs).hasSize(PHASE05_REPRESENTATIVE_CATALOG.size());
        assertThat(ingestedDocs).allSatisfy(document -> assertThat(document.chunks())
                .isNotEmpty()
                .allSatisfy(chunk -> {
                    assertThat(chunk.getDocumentContext()).isNotBlank();
                    assertThat(chunk.getContextPrefix()).isNotBlank();
                    assertExpectedGlmIngestionProvenance(chunk);
                }));
        assertRepresentativeFormatRetrievalAndCitation(ingestedDocs, kbId);
    }

    private void runB3BaselineReplay(List<IngestedDocument> ingestedDocs,
                                     List<DocumentFailure> failures,
                                     String kbId,
                                     Path artifactsDir) throws Exception {
        Path baselineDatasetPath = baselineDatasetPath();
        assertPinnedBaselineDataset(baselineDatasetPath);

        List<ReferenceRebinder.NewChunk> chunkInventory = buildChunkInventory(ingestedDocs);
        Path inventoryPath = artifactsDir.resolve("chunk-inventory.json");
        writeChunkInventory(chunkInventory, ingestedDocs, inventoryPath);
        Path chunkEvidencePath = artifactsDir.resolve("chunk-evidence.json");
        writeChunkEvidence(chunkInventory, ingestedDocs, chunkEvidencePath);

        List<BaselineDatasetRow> baselineRows = loadBaselineDatasetRows(baselineDatasetPath);
        List<ReferenceRebinder.RebindOutput> rebindResults = ReferenceRebinder.rebind(
                baselineRows.stream().map(BaselineDatasetRow::toRebindInput).toList(),
                chunkInventory);
        Path receiptPath = artifactsDir.resolve("reference-rebind-receipt.json");
        writeRebindReceipt(rebindResults, baselineRows, receiptPath, baselineDatasetPath, inventoryPath);
        assertRebindGate(rebindResults);

        System.out.printf("[%s] B3.2 rebind: %d/%d bound, %d missing%n",
                RUN_ID,
                rebindResults.stream().filter(r -> "bound".equals(r.status())).count(),
                rebindResults.size(),
                rebindResults.stream().filter(r -> "missing".equals(r.status())).count());

        List<GroundedQuery> allQueries = buildReboundQueries(baselineRows, rebindResults);
        assertThat(allQueries).as("B3.2 must produce one query per baseline row").hasSize(baselineRows.size());

        List<QueryResult> results = performRetrieval(
                allQueries, kbId, artifactsDir.resolve("b3.2-query-checkpoint.jsonl"));
        assertAcceptedHybridCandidateCoverage(results.stream().map(QueryResult::candidates).toList());
        double hitAtK = computeFinalHitAtK(results, TOP_K);
        double contextRecallAtK = computeFinalContextRecallAtK(results, TOP_K);
        double mrr = computeFinalMrr(results);

        exportDatasetRoot(results, ingestedDocs, failures, kbId, artifactsDir);
        writeB3ExportManifest(receiptPath, inventoryPath, chunkEvidencePath, artifactsDir);

        assertThat(hitAtK)
                .as("post-rerank hit@K should be > 0; a real retrieval export with all misses is not useful")
                .isGreaterThan(0.0);
        System.out.printf("[%s] B3.2 legacy-query oracle diagnostics: %s%n", RUN_ID, oracleRecallByFormat(results));
        System.out.printf("[%s] B3.2 accepted-size complete: files=%d, chunks=%d, queries=%d, topK=%d, hit@K=%.3f, recall@K=%.3f, MRR=%.3f%n",
                RUN_ID, ingestedDocs.size(), ingestedDocs.stream().mapToInt(d -> d.chunks.size()).sum(),
                allQueries.size(), TOP_K, hitAtK, contextRecallAtK, mrr);
        System.out.printf("[%s] Artifacts at: %s%n", RUN_ID, artifactsDir);
    }

    private void runB3CleanQuestionEvaluation(List<IngestedDocument> ingestedDocs,
                                              List<DocumentFailure> failures,
                                              String kbId,
                                              Path artifactsDir) throws Exception {
        Files.createDirectories(artifactsDir);
        AcceptedQuestionRuntime accepted = loadAcceptedQuestionSet();
        ManualQuestionSet selectedQuestionSet =
                selectManualQuestionsForFormats(accepted.questionSet(), EVALUATION_FORMATS);
        List<GroundedQuery> allQueries = bindManualQuestions(ingestedDocs, selectedQuestionSet);
        assertManualQuestionsSafe(allQueries);
        assertAcceptedQueryCoverage(allQueries, EVALUATION_FORMATS);
        validateBoundOverlayReceipt(accepted.validation(), allQueries);
        writeAcceptedQuestionRuntimeManifest(accepted, artifactsDir);

        List<QueryResult> results = performRetrieval(
                allQueries, kbId, artifactsDir.resolve("b3.3-query-checkpoint.jsonl"));
        assertAcceptedHybridCandidateCoverage(results.stream().map(QueryResult::candidates).toList());
        double hitAtK = computeFinalHitAtK(results, TOP_K);
        double contextRecallAtK = computeFinalContextRecallAtK(results, TOP_K);
        double mrr = computeFinalMrr(results);
        exportDatasetRoot(results, ingestedDocs, failures, kbId, artifactsDir);

        assertThat(hitAtK)
                .as("post-rerank hit@K should be > 0; a real retrieval export with all misses is not useful")
                .isGreaterThan(0.0);
        Map<String, Double> oracleRecall = oracleRecallByFormat(results);
        assertCleanQuestionOracleRecallGate(oracleRecall, EVALUATION_FORMATS);
        System.out.printf("[%s] B3.3 clean-question accepted-size complete: files=%d, queries=%d, hit@K=%.3f, recall@K=%.3f, MRR=%.3f, oracle=%s%n",
                RUN_ID, ingestedDocs.size(), allQueries.size(), hitAtK, contextRecallAtK, mrr, oracleRecall);
        System.out.printf("[%s] Artifacts at: %s%n", RUN_ID, artifactsDir);
    }

    private IngestedDocument ingestWithZeroVlmRetry(String kbId,
                                                    SourceFile source,
                                                    Map<String, byte[]> archiveCache) throws Exception {
        Optional<EvaluatedSource<SourceAttempt>> resumed = resumableRun
                ? resumeCompletedSource(kbId, source)
                : Optional.empty();
        SourceAttempt accepted = executePdfSourceAttempts(
                source.filename(),
                resumed,
                () -> {
                    IngestedDocument ingested = ingestThroughFacadeOutbox(kbId, source, archiveCache);
                    PdfVlmGate gate = pdfVlmGate(ingested.mineru());
                    KnowledgeDocumentDTO document = knowledgeDocumentRepository.findById(ingested.docId());
                    assertThat(document).as("Ingested source document must still exist before evaluation")
                            .isNotNull();
                    return new EvaluatedSource<>(
                            new SourceAttempt(ingested, document.getIngestionRevision()), gate);
                },
                (attempt, gate) -> discardRejectedPdfSource(
                        kbId, source, attempt.document().docId(), gate),
                attempt -> checkpointCompletedSource(attempt.document(), attempt.ingestionRevision()));
        if (resumed.isPresent() && resumed.orElseThrow().value().equals(accepted)) {
            System.out.printf("[%s] Resume SKIP source=%s document=%s chunks=%d%n",
                    RUN_ID, source.filename(), accepted.document().docId(), accepted.document().chunks().size());
        }
        return accepted.document();
    }

    /**
     * Evaluator-local orchestration seam. This is the authoritative control flow used by
     * the real evaluation, not a second retry implementation or a runtime retry service.
     */
    static <T> T executePdfSourceAttempts(String sourceLabel,
                                          Optional<EvaluatedSource<T>> resumed,
                                          CheckedSupplier<EvaluatedSource<T>> freshIngestion,
                                          CheckedBiConsumer<T, PdfVlmGate> facadeDelete,
                                          CheckedConsumer<T> checkpoint) throws Exception {
        EvaluatedSource<T> current = resumed.isPresent()
                ? resumed.orElseThrow()
                : freshIngestion.get();
        if (current.gate() == PdfVlmGate.ACCEPT) {
            checkpoint.accept(current.value());
            return current.value();
        }

        facadeDelete.accept(current.value(), current.gate());
        if (current.gate() == PdfVlmGate.INVALID_EVIDENCE) {
            throw new TestAbortedException(
                    "PDF source has invalid fallback evidence and remains uncheckpointed; resume this run: "
                            + sourceLabel);
        }

        EvaluatedSource<T> retry = freshIngestion.get();
        if (retry.gate() == PdfVlmGate.ACCEPT) {
            checkpoint.accept(retry.value());
            return retry.value();
        }

        facadeDelete.accept(retry.value(), retry.gate());
        throw new TestAbortedException(
                "PDF source remains uncheckpointed after one immediate retry; resume this run: "
                        + sourceLabel + " gate=" + retry.gate());
    }

    private Optional<EvaluatedSource<SourceAttempt>> resumeCompletedSource(
            String kbId, SourceFile source) throws Exception {
        String sourceKey = sourceCheckpointKey(source);
        DocumentIngestionRunStateStore.SourceCheckpoint checkpoint = runState.sources().get(sourceKey);
        List<KnowledgeDocumentDTO> matchingDocuments = findSourceDocuments(kbId, source, checkpoint);

        for (KnowledgeDocumentDTO document : matchingDocuments) {
            DocumentIngestionRunStateStore.SourceCheckpoint applicableCheckpoint =
                    checkpoint != null && checkpoint.documentId().equals(document.getId())
                            ? checkpoint
                            : null;
            Optional<IngestedDocument> reconciled = reconcileCompletedSource(
                    kbId, source, applicableCheckpoint, document);
            if (reconciled.isPresent()) {
                for (KnowledgeDocumentDTO duplicate : matchingDocuments) {
                    if (!duplicate.getId().equals(document.getId())) {
                        deleteIncompleteSource(kbId, duplicate);
                    }
                }
                IngestedDocument ingested = reconciled.orElseThrow();
                return Optional.of(new EvaluatedSource<>(
                        new SourceAttempt(ingested, document.getIngestionRevision()),
                        pdfVlmGate(ingested.mineru())));
            }
        }

        for (KnowledgeDocumentDTO incomplete : matchingDocuments) {
            deleteIncompleteSource(kbId, incomplete);
        }
        removeSourceCheckpoint(source);
        return Optional.empty();
    }

    void discardRejectedPdfSource(String kbId,
                                  SourceFile source,
                                  String documentId,
                                  PdfVlmGate gate) throws IOException {
        KnowledgeDocumentDTO document = knowledgeDocumentRepository.findById(documentId);
        if (document != null) {
            deleteIncompleteSource(kbId, document);
        }
        recordRejectedPdfSource(source, gate);
        System.out.printf("[%s] PDF zero-trigger gate discarded source=%s gate=%s; source remains uncheckpointed%n",
                RUN_ID, source.filename(), gate);
    }

    private void recordRejectedPdfSource(SourceFile source, PdfVlmGate gate) throws IOException {
        boolean vlmTriggered = gate == PdfVlmGate.VLM_TRIGGERED;
        if (vlmTriggered) {
            discardedVlmTriggerAttempts++;
        }
        if (resumableRun) {
            runState = runState.withoutSource(sourceCheckpointKey(source));
            if (vlmTriggered) {
                runState = runState.withDiscardedVlmTriggerAttempt();
            }
            runStateStore.save(runState);
        }
    }

    private void removeSourceCheckpoint(SourceFile source) throws IOException {
        if (!resumableRun) {
            return;
        }
        String sourceKey = sourceCheckpointKey(source);
        if (runState.sources().containsKey(sourceKey)) {
            runState = runState.withoutSource(sourceKey);
            runStateStore.save(runState);
        }
    }

    private Optional<IngestedDocument> reconcileCompletedSource(
            String kbId,
            SourceFile source,
            DocumentIngestionRunStateStore.SourceCheckpoint checkpoint,
            KnowledgeDocumentDTO document) throws Exception {
        List<KnowledgeChunkDTO> chunks = knowledgeChunkRepository.findByKnowledgeDocumentId(document.getId());
        if (!isDatabaseStateCompatible(kbId, source, checkpoint, document, chunks)) {
            return Optional.empty();
        }
        MilvusProbe milvusProbe = awaitMilvusProbe(chunks);
        if (!milvusProbe.complete()) {
            return Optional.empty();
        }

        trackDocumentResource(document);
        String sourceSha256 = isFrozenParsedSpreadsheetReplay(source)
                ? source.expectedSha256()
                : checkpoint == null
                    ? firstNonBlank(document.getContentHash(), source.expectedSha256())
                    : checkpoint.sourceSha256();
        String downloadedAt = checkpoint == null
                ? document.getCreatedAt() == null ? null : document.getCreatedAt().toString()
                : checkpoint.downloadedAt();
        int sizeBytes = checkpoint == null
                ? document.getSizeBytes() == null ? 0 : Math.toIntExact(document.getSizeBytes())
                : checkpoint.sizeBytes();
        MqTrace mqTrace = mqTraceForExisting(document);
        return Optional.of(new IngestedDocument(
                source,
                document.getId(),
                sourceSha256,
                sizeBytes,
                downloadedAt,
                chunks,
                mqTrace,
                mineruTrace(source, chunks),
                milvusProbe));
    }

    static boolean isDatabaseStateCompatible(
            String knowledgeBaseId,
            SourceFile source,
            DocumentIngestionRunStateStore.SourceCheckpoint checkpoint,
            KnowledgeDocumentDTO document,
            List<KnowledgeChunkDTO> chunks) {
        return knowledgeBaseId.equals(document.getKnowledgeBaseId())
                && "COMPLETED".equalsIgnoreCase(document.getParseStatus())
                && StringUtils.hasText(document.getIngestionRevision())
                && (checkpoint == null || checkpoint.documentId().equals(document.getId()))
                && (checkpoint == null
                    || checkpoint.ingestionRevision().equals(document.getIngestionRevision()))
                && (checkpoint == null
                    || checkpoint.sourceSha256().equals(document.getContentHash()))
                && (!StringUtils.hasText(source.expectedSha256())
                    || source.expectedSha256().equals(document.getContentHash())
                    || isFrozenParsedSpreadsheetReplay(source))
                && !chunks.isEmpty()
                && (checkpoint == null || checkpoint.chunkCount() == chunks.size())
                && chunks.stream().allMatch(chunk ->
                    document.getIngestionRevision().equals(chunk.getIngestionRevision()));
    }

    private List<KnowledgeDocumentDTO> findSourceDocuments(
            String kbId,
            SourceFile source,
            DocumentIngestionRunStateStore.SourceCheckpoint checkpoint) {
        return knowledgeDocumentRepository.findByKnowledgeBaseId(kbId).stream()
                .filter(document -> matchesSourceDocument(source, checkpoint, document))
                .sorted(Comparator.comparing(document ->
                        checkpoint != null && checkpoint.documentId().equals(document.getId()) ? 0 : 1))
                .toList();
    }

    static boolean matchesSourceDocument(
            SourceFile source,
            DocumentIngestionRunStateStore.SourceCheckpoint checkpoint,
            KnowledgeDocumentDTO document) {
        if (checkpoint != null && checkpoint.documentId().equals(document.getId())) {
            return true;
        }
        boolean filenameMatches = source.filename().equals(document.getOriginalFilename())
                || source.filename().equals(document.getFilename());
        return filenameMatches
                && (!StringUtils.hasText(source.expectedSha256())
                    || source.expectedSha256().equals(document.getContentHash())
                    || isFrozenParsedSpreadsheetReplay(source));
    }

    private void deleteIncompleteSource(String kbId, KnowledgeDocumentDTO document) {
        UserContext.set(evalLoginUser());
        try {
            knowledgeDocumentFacadeService.deleteKnowledgeDocument(kbId, document.getId());
        } finally {
            UserContext.clear();
        }
        evalDocIds.remove(document.getId());
        if (StringUtils.hasText(document.getStoragePath())) {
            evalStoragePaths.remove(document.getStoragePath());
        }
    }

    private void checkpointCompletedSource(IngestedDocument document, String ingestionRevision) throws IOException {
        if (!resumableRun) {
            return;
        }
        String sourceKey = sourceCheckpointKey(document.source());
        String checkpointSourceSha256 = document.sha256();
        if (isFrozenParsedSpreadsheetReplay(document.source())) {
            KnowledgeDocumentDTO persisted = knowledgeDocumentRepository.findById(document.docId());
            assertThat(persisted).as("Parsed replay document must exist before checkpoint").isNotNull();
            checkpointSourceSha256 = persisted.getContentHash();
        }
        DocumentIngestionRunStateStore.SourceCheckpoint checkpoint =
                new DocumentIngestionRunStateStore.SourceCheckpoint(
                        sourceKey,
                        document.source().filename(),
                        document.docId(),
                        ingestionRevision,
                        checkpointSourceSha256,
                        document.sizeBytes(),
                        document.downloadedAt(),
                        document.chunks().size(),
                        document.milvusProbe().denseFound(),
                        document.milvusProbe().bm25Found(),
                        document.mqTrace().parseStatus());
        runState = runState.withSource(sourceKey, checkpoint);
        runStateStore.save(runState);
    }

    private MqTrace mqTraceForExisting(KnowledgeDocumentDTO document) {
        String idempotencyKey = document.getId() + ":" + document.getIngestionRevision();
        List<MqOutbox> rows = outboxRepository.findRecent(null, idempotencyKey, null, 5);
        MqOutbox observed = rows.isEmpty() ? null : rows.get(0);
        return new MqTrace(
                observed == null ? null : observed.getId(),
                idempotencyKey,
                observed == null ? null : observed.getStatus(),
                true,
                document.getParseStatus(),
                observed == null ? null : observed.getCreatedAt());
    }

    private String sourceCheckpointKey(SourceFile source) {
        return DocumentIngestionRunStateStore.sha256(String.join("\u0000",
                source.sourceUrl(),
                firstNonBlank(source.expectedSha256(), ""),
                source.filename()));
    }

    private IngestedDocument ingestThroughFacadeOutbox(String kbId,
                                                       SourceFile source,
                                                       Map<String, byte[]> archiveCache) throws Exception {
        DownloadedFile downloaded = downloadSource(source, archiveCache);
        String sha256 = sha256Hex(downloaded.bytes());

        if (acceptedSizeRun() && !source.expectedSha256().equals(sha256)) {
            String replayUrl = FROZEN_SOURCE_REPLAY_OVERRIDES.get(source.url());
            if (StringUtils.hasText(replayUrl)) {
                downloaded = new DownloadedFile(
                        downloadDirectFile(replayUrl, 30_000_000), Instant.now().toString());
                sha256 = sha256Hex(downloaded.bytes());
            }
        }

        // B3.2: Verify SHA-256 against frozen manifest when available.
        if (acceptedSizeRun()) {
            assertThat(source.expectedSha256())
                    .as("Frozen source manifest must pin SHA-256 for %s", source.filename())
                    .isNotBlank();
            String identity = ReferenceRebinder.sourceIdentity(source.sourceUrl(), source.expectedSha256(), source.filename());
            assertThat(frozenSourceHashes)
                    .as("Frozen source hash map must contain stable identity %s", identity)
                    .containsEntry(identity, source.expectedSha256());
            if (!isFrozenParsedSpreadsheetReplay(source)) {
                assertThat(sha256)
                        .as("Frozen source SHA-256 mismatch for %s — source bytes changed since baseline", source.filename())
                        .isEqualTo(source.expectedSha256());
            }
        }

        UserContext.set(evalLoginUser());
        UploadKnowledgeDocumentResponse response = knowledgeDocumentFacadeService.uploadKnowledgeDocument(
                kbId,
                new MockMultipartFile("file", source.filename(), source.mimeType(), downloaded.bytes())
        );
        UserContext.clear();

        String docId = response.getDocumentId();
        evalDocIds.add(docId);
        KnowledgeDocumentDTO created = knowledgeDocumentRepository.findById(docId);
        assertThat(created).as("Uploaded document should exist: %s", source.filename()).isNotNull();
        if (StringUtils.hasText(created.getStoragePath())) {
            evalStoragePaths.add(created.getStoragePath());
        }

        assertThat(created.getIngestionRevision())
                .as("Uploaded document should carry the revision used by the outbox identity")
                .isNotBlank();
        String idempotencyKey = docId + ":" + created.getIngestionRevision();
        MqTrace mqTrace = waitForMqCompletion(docId, idempotencyKey);
        KnowledgeDocumentDTO updated = knowledgeDocumentRepository.findById(docId);
        assertThat(updated.getParseStatus())
                .as("Document %s (%s) should complete MQ-backed ingestion", docId, source.filename())
                .isEqualTo("COMPLETED");

        List<KnowledgeChunkDTO> chunks = knowledgeChunkRepository.findByKnowledgeDocumentId(docId);
        assertThat(chunks)
                .as("Document %s (%s) should produce chunks", docId, source.filename())
                .isNotEmpty();
        MilvusProbe milvusProbe = awaitMilvusProbe(chunks);
        assertThat(milvusProbe.complete())
                .as("Document %s should be discoverable through both dense and BM25 paths", docId)
                .isTrue();

        MineruTrace mineru = mineruTrace(source, chunks);
        String evidenceSha256 = isFrozenParsedSpreadsheetReplay(source)
                ? source.expectedSha256()
                : sha256;
        IngestedDocument ingested = new IngestedDocument(
                source, docId, evidenceSha256, downloaded.bytes().length, downloaded.downloadedAt(),
                chunks, mqTrace, mineru, milvusProbe);
        return ingested;
    }

    private MqTrace waitForMqCompletion(String docId, String idempotencyKey) throws Exception {
        Instant deadline = Instant.now().plus(DOCUMENT_TIMEOUT);
        MqOutbox observed = null;
        String parseStatus = "PENDING";
        while (Instant.now().isBefore(deadline)) {
            outboxPollingPublisher.publishDueRows();
            List<MqOutbox> rows = outboxRepository.findRecent(null, idempotencyKey, null, 5);
            if (!rows.isEmpty()) {
                observed = rows.get(0);
            }
            KnowledgeDocumentDTO document = knowledgeDocumentRepository.findById(docId);
            if (document != null && StringUtils.hasText(document.getParseStatus())) {
                parseStatus = document.getParseStatus();
            }
            if ("COMPLETED".equalsIgnoreCase(parseStatus)) {
                return new MqTrace(
                        observed == null ? null : observed.getId(),
                        idempotencyKey,
                        observed == null ? null : observed.getStatus(),
                        true,
                        parseStatus,
                        observed == null ? null : observed.getCreatedAt()
                );
            }
            // FAILED is an intermediate observable state while the production retry queue owns
            // another attempt. beginAttempt moves the same revision back to PENDING, so the
            // existing document deadline remains the single terminal-failure boundary here.
            if ("REJECTED".equalsIgnoreCase(parseStatus)) {
                throw new IllegalStateException("MQ ingestion ended with parseStatus=" + parseStatus + ", docId=" + docId);
            }
            Thread.sleep(250L);
        }
        throw new IllegalStateException("Timed out waiting for MQ ingestion completion: docId=" + docId + ", lastStatus=" + parseStatus);
    }

    private MilvusProbe awaitMilvusProbe(List<KnowledgeChunkDTO> chunks) throws InterruptedException {
        List<String> insertedChunkIds = chunks.stream()
                .map(KnowledgeChunkDTO::getId)
                .toList();
        String documentId = chunks.isEmpty() ? null : chunks.get(0).getKnowledgeDocumentId();
        if (!StringUtils.hasText(documentId)) {
            return new MilvusProbe(false, false);
        }
        List<KnowledgeChunkDTO> probes = chunks.stream()
                .filter(chunk -> StringUtils.hasText(chunk.getContent()) && chunk.getContent().length() >= 20)
                .limit(5)
                .toList();
        if (probes.isEmpty() && !chunks.isEmpty()) {
            probes = List.of(chunks.get(0));
        }
        Instant deadline = Instant.now().plus(INDEX_SETTLE_TIMEOUT);
        boolean denseFound = false;
        boolean bm25Found = false;
        while (Instant.now().isBefore(deadline)) {
            for (KnowledgeChunkDTO probe : probes) {
                String query = extractFirstSentence(probe.getContent());
                int topK = Math.max(1, insertedChunkIds.size());
                List<MilvusSearchHit> denseHits = milvusIndexService.searchByKnowledgeDocumentIds(
                        List.of(documentId), embeddingClient.embed(query), topK);
                List<MilvusSearchHit> bm25Hits = milvusIndexService.searchByKnowledgeDocumentIdsBm25(
                        List.of(documentId), query, topK);
                denseFound |= denseHits.stream().anyMatch(hit -> insertedChunkIds.contains(hit.chunkId()));
                bm25Found |= bm25Hits.stream().anyMatch(hit -> insertedChunkIds.contains(hit.chunkId()));
                if (denseFound && bm25Found) {
                    return new MilvusProbe(true, true);
                }
            }
            Thread.sleep(250L);
        }
        return new MilvusProbe(denseFound, bm25Found);
    }

    private void assertRepresentativeFormatRetrievalAndCitation(List<IngestedDocument> ingestedDocs,
                                                                String kbId) throws Exception {
        Map<String, IngestedDocument> representatives = new LinkedHashMap<>();
        for (IngestedDocument document : ingestedDocs) {
            String key = switch (document.source().mimeType()) {
                case "application/pdf" -> "PDF";
                case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "DOCX";
                case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "PPTX";
                case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "XLSX";
                case "text/csv" -> "CSV";
                case "text/html" -> "HTML";
                case "text/markdown" -> "MARKDOWN";
                default -> null;
            };
            if (key != null) {
                representatives.putIfAbsent(key, document);
            }
        }
        assertThat(representatives.keySet())
                .containsExactlyInAnyOrder("PDF", "DOCX", "PPTX", "XLSX", "CSV", "HTML", "MARKDOWN");

        for (Map.Entry<String, IngestedDocument> entry : representatives.entrySet()) {
            IngestedDocument document = entry.getValue();
            assertThat(document.mqTrace().consumerCompleted()).as("%s MQ ingestion", entry.getKey()).isTrue();
            assertThat(document.mqTrace().eventId()).as("%s outbox event", entry.getKey()).isNotBlank();
            assertThat(document.mqTrace().outboxStatus()).as("%s outbox settlement", entry.getKey())
                    .isEqualTo("SENT");
            assertThat(document.milvusEvidence()).as("%s hybrid retrieval probe", entry.getKey()).isTrue();

            KnowledgeChunkDTO probe = document.chunks().stream()
                    .filter(chunk -> StringUtils.hasText(chunk.getContent()))
                    .findFirst()
                    .orElseThrow();
            String query = probe.getContent().length() > 500
                    ? probe.getContent().substring(0, 500)
                    : probe.getContent();
            RetrievalHit hit = awaitRepresentativeHit(kbId, query, document.docId(), entry.getKey());
            FormattedRetrievalPrompt formatted = retrievalHitFormatter.formatWithCitations(List.of(hit));
            assertThat(formatted.citations()).hasSize(1);
            assertThat(formatted.promptText()).contains("[1] Source:", "Location:", "Matched Passage:");
            assertThat(formatted.citations().get(0).childId()).isEqualTo(hit.childId()).isNotBlank();
            assertThat(formatted.citations().get(0).parentId()).isEqualTo(hit.parentId()).isNotBlank();
            assertThat(formatted.citations().get(0).sourceLocator())
                    .isEqualTo(hit.sourceLocator())
                    .isNotBlank();
            assertThat(hit.content().replaceAll("\\s+", " ").trim())
                    .startsWith(formatted.citations().get(0).snippet().replace("...", ""));
        }
    }

    private RetrievalHit awaitRepresentativeHit(String kbId,
                                                 String query,
                                                 String documentId,
                                                 String format) throws Exception {
        Instant deadline = Instant.now().plus(INDEX_SETTLE_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            Optional<RetrievalHit> hit = kbSearcher.searchByKnowledgeBaseIds(List.of(kbId), query).stream()
                    .filter(candidate -> documentId.equals(candidate.documentId()))
                    .findFirst();
            if (hit.isPresent()) {
                return hit.get();
            }
            Thread.sleep(250L);
        }
        throw new AssertionError(format + " representative source missing from final Parent retrieval");
    }

    private ManualQuestionSet loadManualQuestionSet() throws IOException {
        String resourcePath = System.getProperty(
                "chatagent.eval.docIngestion.manualQuestionSet",
                DEFAULT_MANUAL_QUESTION_SET
        );
        try (InputStream input = ProductionDocumentIngestionEvalTest.class.getResourceAsStream(resourcePath)) {
            assertThat(input).as("manual question set resource %s", resourcePath).isNotNull();
            ManualQuestionSet questionSet = objectMapper.readValue(input, ManualQuestionSet.class);
            assertThat(questionSet.version()).isNotBlank();
            assertThat(questionSet.questions()).isNotEmpty();
            assertThat(questionSet.questions().stream().map(ManualQuestion::id).toList())
                    .doesNotHaveDuplicates();
            return questionSet;
        }
    }

    private AcceptedQuestionRuntime loadAcceptedQuestionSet() throws Exception {
        String baseLocation = System.getProperty(
                "chatagent.eval.docIngestion.acceptedQuestionSet",
                DEFAULT_ACCEPTED_QUESTION_SET);
        String manifestLocation = System.getProperty(
                "chatagent.eval.docIngestion.acceptedQuestionManifest",
                DEFAULT_ACCEPTED_QUESTION_MANIFEST);
        JsonNode base = readJsonLocation(baseLocation);
        JsonNode manifest = readJsonLocation(manifestLocation);

        String overlayLocation = System.getProperty("chatagent.eval.docIngestion.acceptedQuestionOverlay");
        List<JsonNode> overlayRows = StringUtils.hasText(overlayLocation)
                ? readJsonLines(Path.of(overlayLocation).toAbsolutePath().normalize())
                : List.of();
        String receiptLocation = System.getProperty("chatagent.eval.docIngestion.acceptedQuestionOverlayReceipt");
        assertThat(!StringUtils.hasText(receiptLocation) || StringUtils.hasText(overlayLocation))
                .as("overlay validation receipt cannot be configured without an overlay")
                .isTrue();
        JsonNode receipt = StringUtils.hasText(receiptLocation) ? readJsonLocation(receiptLocation) : null;
        AcceptedQuestionSetContract.ValidatedQuestionSet validation =
                AcceptedQuestionSetContract.validate(base, manifest, overlayRows, receipt);
        verifyAcceptedEvidenceIdentity(manifest, validation.evidenceExportDatasetHash());

        ManualQuestionSet questionSet =
                objectMapper.treeToValue(validation.effectiveBase(), ManualQuestionSet.class);
        assertThat(questionSet.version()).isEqualTo("manual-accepted-questions-v1");
        assertThat(questionSet.questions()).isNotEmpty();
        assertThat(questionSet.questions().stream().map(ManualQuestion::id).toList()).doesNotHaveDuplicates();
        return new AcceptedQuestionRuntime(
                questionSet,
                validation,
                baseLocation,
                manifestLocation,
                StringUtils.hasText(overlayLocation) ? overlayLocation : null);
    }

    private JsonNode readJsonLocation(String location) throws IOException {
        if (location.startsWith("/")) {
            try (InputStream input = ProductionDocumentIngestionEvalTest.class.getResourceAsStream(location)) {
                assertThat(input).as("required JSON resource %s", location).isNotNull();
                return objectMapper.readTree(input);
            }
        }
        Path path = Path.of(location).toAbsolutePath().normalize();
        assertThat(path).as("required JSON file %s", path).exists();
        return objectMapper.readTree(path.toFile());
    }

    private List<JsonNode> readJsonLines(Path path) throws IOException {
        assertThat(path).as("required JSONL file %s", path).exists();
        List<JsonNode> rows = new ArrayList<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                rows.add(objectMapper.readTree(line));
            }
        }
        assertThat(rows).as("overlay file must contain at least one entry").isNotEmpty();
        return rows;
    }

    private void verifyAcceptedEvidenceIdentity(JsonNode manifest, String expectedDatasetHash) throws IOException {
        Path configured = Path.of(manifest.path("evidenceExportManifestPath").asText());
        Path evidenceManifest = resolveExistingWorkspacePath(configured);
        AcceptedQuestionSetContract.validateEvidenceExportIdentity(evidenceManifest, expectedDatasetHash);
    }

    private Path resolveExistingWorkspacePath(Path configured) {
        if (configured.isAbsolute()) {
            return configured.normalize();
        }
        Path current = Path.of("").toAbsolutePath().normalize();
        for (int depth = 0; depth <= 2; depth++) {
            Path candidate = current.resolve(configured).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
            if (current == null) {
                break;
            }
        }
        return configured.toAbsolutePath().normalize();
    }

    private void validateBoundOverlayReceipt(AcceptedQuestionSetContract.ValidatedQuestionSet validation,
                                             List<GroundedQuery> queries) {
        if (validation.overlayHash() == null) {
            return;
        }
        Set<String> modifiedIds = validation.receiptRows().keySet();
        Map<String, AcceptedQuestionSetContract.BoundEvidence> boundById = queries.stream()
                .filter(query -> modifiedIds.contains(query.questionId()))
                .collect(Collectors.toMap(
                        GroundedQuery::questionId,
                        query -> new AcceptedQuestionSetContract.BoundEvidence(
                                query.queryText(), query.referenceAnswer(), query.referenceContent())));
        AcceptedQuestionSetContract.validateBoundReceipt(validation, boundById);
    }

    private void writeAcceptedQuestionRuntimeManifest(AcceptedQuestionRuntime accepted, Path artifactsDir)
            throws IOException {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("questionSetVersion", accepted.questionSet().version());
        manifest.put("questionSetLocation", accepted.baseLocation());
        manifest.put("questionSetManifestLocation", accepted.manifestLocation());
        manifest.put("baseHash", accepted.validation().baseHash());
        manifest.put("evidenceExportDatasetHash", accepted.validation().evidenceExportDatasetHash());
        if (accepted.validation().overlayHash() != null) {
            manifest.put("overlayLocation", accepted.overlayLocation());
            manifest.put("overlayHash", accepted.validation().overlayHash());
        }
        objectMapper.writeValue(artifactsDir.resolve("accepted-question-runtime-manifest.json").toFile(), manifest);
    }

    static List<GroundedQuery> bindManualQuestions(List<IngestedDocument> docs, ManualQuestionSet questionSet) {
        List<GroundedQuery> queries = new ArrayList<>();
        for (ManualQuestion manual : questionSet.questions()) {
            List<IngestedDocument> matchingDocs = StringUtils.hasText(manual.sourceSha256())
                    ? docs.stream().filter(doc -> manual.sourceSha256().equals(doc.sha256())).toList()
                    : docs.stream().filter(doc -> manual.filename().equals(doc.source.filename())).toList();
            assertThat(matchingDocs)
                    .as("manual question %s must bind exactly one ingested document", manual.id())
                    .hasSize(1);
            IngestedDocument doc = matchingDocs.get(0);
            if (StringUtils.hasText(manual.format())) {
                assertThat(doc.source.format())
                        .as("manual question %s format must match source format", manual.id())
                        .isEqualTo(manual.format());
            }
            assertThat(doc.source.split())
                    .as("manual question %s split must match source split", manual.id())
                    .isEqualTo(manual.split());
            List<KnowledgeChunkDTO> sourceChunks = doc.chunks.stream()
                    .filter(chunk -> StringUtils.hasText(chunk.getContent()))
                    .toList();
            List<KnowledgeChunkDTO> matchingChunks = sourceChunks.stream()
                    .filter(chunk -> normalizedEvidenceMatchText(chunk.getContent())
                            .contains(normalizedEvidenceMatchText(manual.referenceNeedle())))
                    .toList();
            KnowledgeChunkDTO chunk;
            if (!matchingChunks.isEmpty()) {
                chunk = matchingChunks.stream()
                        .min(Comparator.<KnowledgeChunkDTO>comparingInt(
                                        candidate -> chunkIndexDistance(candidate, manual.chunkIndex()))
                                .thenComparingInt(KnowledgeChunkDTO::getChunkIndex))
                        .orElseThrow();
            } else {
                assertThat(manual.format())
                        .as("only structurally reparsed PDF questions may use best-overlap binding: %s", manual.id())
                        .isEqualTo("PDF");
                chunk = sourceChunks.stream()
                        .max(Comparator.comparingDouble(
                                        (KnowledgeChunkDTO candidate) -> manualEvidenceCoverage(manual, candidate))
                                .thenComparingInt(candidate -> -chunkIndexDistance(candidate, manual.chunkIndex()))
                                .thenComparingInt(candidate -> -candidate.getChunkIndex()))
                        .orElseThrow();
                assertThat(manualEvidenceCoverage(manual, chunk))
                        .as("manual PDF question %s must retain non-zero raw-Child overlap", manual.id())
                        .isPositive();
            }
            queries.add(new GroundedQuery(
                    manual.question(),
                    chunk.getId(),
                    doc.docId,
                    doc.source.filename(),
                    doc.source.format(),
                    chunk.getContent(),
                    firstNonBlank(manual.generationMethod(), "manual-reviewed-no-source-v1"),
                    manual.auditStatus(),
                    manual.llmProvenance(),
                    doc.source.split(),
                    querySourceHint(doc.source),
                    manual.id(),
                    questionSet.version(),
                    manual.referenceAnswer(),
                    null,
                    null,
                    null,
                    doc.source.sourceUrl(),
                    doc.sha256(),
                    doc.source.sourceGroup(),
                    doc.source.license()));
        }
        return queries;
    }

    static ManualQuestionSet selectManualQuestionsForFormats(ManualQuestionSet questionSet, Set<String> formats) {
        return new ManualQuestionSet(
                questionSet.version(),
                questionSet.questions().stream()
                        .filter(question -> formats.contains(question.format()))
                        .toList());
    }

    private static void assertManualQuestionsSafe(List<GroundedQuery> queries) {
        assertThat(queries).allSatisfy(query -> {
            assertThat(query.queryText()).isNotBlank();
            assertThat(query.referenceAnswer()).isNotBlank();
            assertThat(normalizedMatchText(query.queryText()))
                    .doesNotContain(normalizedMatchText(query.referenceAnswer()));
            assertThat(query.queryText()).doesNotContainIgnoringCase(query.referenceDocFilename());
            assertThat(query.queryText()).doesNotContainIgnoringCase(query.sourceHint());
            assertThat(query.queryText()).doesNotContain("http://", "https://", "\\");
        });
    }

    private static String normalizedMatchText(String value) {
        return StringUtils.hasText(value)
                ? value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim()
                : "";
    }

    private static String normalizedEvidenceMatchText(String value) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        String normalized = value
                .replaceAll("(?i)(?<=[a-z])-\\s+(?=[a-z])", "")
                .replaceAll("([a-z])([A-Z])", "$1 $2")
                .replaceAll("([A-Za-z])([0-9])", "$1 $2")
                .replaceAll("([0-9])([A-Za-z])", "$1 $2");
        return normalized.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static int chunkIndexDistance(KnowledgeChunkDTO chunk, Integer legacyChunkIndex) {
        return legacyChunkIndex == null ? chunk.getChunkIndex() : Math.abs(chunk.getChunkIndex() - legacyChunkIndex);
    }

    private static double manualEvidenceCoverage(ManualQuestion manual, KnowledgeChunkDTO chunk) {
        String expected = normalizedEvidenceMatchText(manual.referenceNeedle() + " " + manual.referenceAnswer());
        return ReferenceRebinder.tokenMultisetCoverage(
                ReferenceRebinder.tokenFrequencies(expected),
                ReferenceRebinder.tokenFrequencies(normalizedEvidenceMatchText(chunk.getContent())));
    }

    private static String querySourceHint(SourceFile source) {
        List<String> parts = new ArrayList<>();
        addSourceHintPart(parts, source.format());
        addSourceHintPart(parts, source.sourceGroup());
        addSourceHintPart(parts, source.filename().replaceFirst("\\.[^.]+$", ""));
        String hint = parts.stream()
                .distinct()
                .collect(Collectors.joining(" / "));
        return hint.length() <= 160 ? hint : hint.substring(0, 160);
    }

    private static void addSourceHintPart(List<String> parts, String value) {
        if (!StringUtils.hasText(value)) {
            return;
        }
        String cleaned = value.replaceAll("[_\\-]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (StringUtils.hasText(cleaned)) {
            parts.add(cleaned);
        }
    }

    private static String extractFirstSentence(String content) {
        if (!StringUtils.hasText(content)) {
            return "";
        }
        String cleaned = content.replaceAll("\\s+", " ").trim();
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if ((c == '.' || c == '!' || c == '?') && i + 1 < cleaned.length()) {
                char next = cleaned.charAt(i + 1);
                if (Character.isWhitespace(next)) {
                    return cleaned.substring(0, i + 1).strip();
                }
            }
        }
        return cleaned.length() > 220 ? cleaned.substring(0, 220) : cleaned;
    }

    private static double computeCandidateHitAtK(List<QueryResult> results, int k) {
        if (results.isEmpty()) {
            return 0.0;
        }
        long hits = results.stream()
                .filter(r -> r.candidates.stream().limit(k)
                        .anyMatch(candidate -> {
                            MilvusSearchHit hit = candidate.hit();
                            return hit.chunkId() != null && hit.chunkId().equals(r.query.referenceChunkId());
                        }))
                .count();
        return (double) hits / results.size();
    }

    private static double computeCandidateContextRecallAtK(List<QueryResult> results, int k) {
        return computeCandidateHitAtK(results, k);
    }

    static Map<String, Double> oracleRecallByFormat(List<QueryResult> results) {
        return results.stream()
                .collect(Collectors.groupingBy(r -> r.query.format(), LinkedHashMap::new, Collectors.toList()))
                .entrySet()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> computeCandidateContextRecallAtK(entry.getValue(), CANDIDATE_K),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    static void assertCleanQuestionOracleRecallGate(Map<String, Double> oracleRecallByFormat) {
        assertCleanQuestionOracleRecallGate(oracleRecallByFormat, ACCEPTED_FORMAT_TARGETS.keySet());
    }

    static void assertCleanQuestionOracleRecallGate(Map<String, Double> oracleRecallByFormat,
                                                     Set<String> evaluatedFormats) {
        assertThat(oracleRecallByFormat.keySet())
                .as("B3.3 oracle metrics must contain exactly the formats selected for this run")
                .containsExactlyInAnyOrderElementsOf(evaluatedFormats);
        if (evaluatedFormats.contains("SEC_HTML")) {
            assertThat(oracleRecallByFormat.getOrDefault("SEC_HTML", 0.0))
                    .as("Post-B3.3 clean-question hard gate: SEC_HTML oracle recall >= 0.80")
                    .isGreaterThanOrEqualTo(0.80);
        }
        if (evaluatedFormats.contains("WEB_MD")) {
            assertThat(oracleRecallByFormat.getOrDefault("WEB_MD", 0.0))
                    .as("Post-B3.3 clean-question hard gate: WEB_MD oracle recall >= 0.85")
                    .isGreaterThanOrEqualTo(0.85);
        }
        for (Map.Entry<String, Double> baseline : BASELINE_ORACLE_RECALL_BY_FORMAT.entrySet()) {
            if (!evaluatedFormats.contains(baseline.getKey()) || "PDF".equals(baseline.getKey())) {
                // RAG-DEC-044 explicitly preserves the historical PDF 0.870 result as a
                // named waiver, not as a passing 0.916 gate. RAG-DEC-045 changes only the
                // reranker execution contract and does not revoke that waiver.
                continue;
            }
            double minimum = baseline.getValue() - NON_HTML_ORACLE_REGRESSION_TOLERANCE;
            assertThat(oracleRecallByFormat.getOrDefault(baseline.getKey(), 0.0))
                    .as("Post-B3.3 clean-question hard gate: %s oracle recall must not regress by more than %.2f absolute from %.3f",
                            baseline.getKey(), NON_HTML_ORACLE_REGRESSION_TOLERANCE, baseline.getValue())
                    .isGreaterThanOrEqualTo(minimum);
        }
    }

    static Set<String> parseEvaluationFormats(String configured) {
        if (!StringUtils.hasText(configured)) {
            return Set.copyOf(ACCEPTED_FORMAT_TARGETS.keySet());
        }
        LinkedHashSet<String> selected = Arrays.stream(configured.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        assertThat(selected).as("At least one B3.3 evaluation format must be selected").isNotEmpty();
        assertThat(selected).as("B3.3 evaluation formats must be supported accepted formats")
                .allMatch(ACCEPTED_FORMAT_TARGETS::containsKey);
        return Set.copyOf(selected);
    }

    static List<SourceFile> selectEvaluationCatalog(List<SourceFile> catalog,
                                                    Set<String> evaluatedFormats) {
        return catalog.stream()
                .filter(source -> evaluatedFormats.contains(source.format()))
                .toList();
    }

    static Map<String, Integer> selectEvaluationTargets(Set<String> evaluatedFormats) {
        return ACCEPTED_FORMAT_TARGETS.entrySet().stream()
                .filter(entry -> evaluatedFormats.contains(entry.getKey()))
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    static int expectedEvaluationSourceCount(Set<String> evaluatedFormats) {
        return selectEvaluationTargets(evaluatedFormats).values().stream()
                .mapToInt(Integer::intValue)
                .sum();
    }

    static Map<String, Object> oracleRecallWaivers(Map<String, Double> oracleRecallByFormat) {
        if (!oracleRecallByFormat.containsKey("PDF")) {
            return Map.of();
        }
        Map<String, Object> pdfWaiver = new LinkedHashMap<>();
        pdfWaiver.put("decision", "RAG-DEC-044");
        pdfWaiver.put("status", "waived-not-passed");
        pdfWaiver.put("actualOracleRecall", oracleRecallByFormat.getOrDefault("PDF", 0.0));
        pdfWaiver.put("historicalObservedOracleRecall", 0.870);
        pdfWaiver.put("supersededMinimum", 0.916);
        pdfWaiver.put("reason", "Accepted PDF retrieval exception retained by RAG-DEC-045");
        return Map.of("PDF", pdfWaiver);
    }

    static void assertAcceptedHybridCandidateCoverage(List<List<RankedCandidateHit>> candidateLists) {
        assertThat(candidateLists)
                .as("Accepted-size evaluation must produce candidate lists")
                .isNotEmpty();
        assertThat(candidateLists)
                .as("Accepted-size candidate export must include raw dense and BM25 rank signals for every query")
                .allSatisfy(candidates -> {
                    assertThat(candidates).isNotEmpty();
                    assertThat(candidates).allSatisfy(candidate ->
                            assertThat(candidate.hit().content())
                                    .as("accepted-size candidate evidence must be raw Child content")
                                    .isNotBlank());
                    assertThat(candidates).anyMatch(candidate -> candidate.denseRank() != null);
                    assertThat(candidates).anyMatch(candidate -> candidate.bm25Rank() != null);
                });
    }

    private double computeCandidateMrr(List<QueryResult> results) {
        if (results.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (QueryResult r : results) {
            for (int i = 0; i < r.candidates.size(); i++) {
                MilvusSearchHit hit = r.candidates.get(i).hit();
                if (hit.chunkId() != null && hit.chunkId().equals(r.query.referenceChunkId())) {
                    sum += 1.0 / (i + 1);
                    break;
                }
            }
        }
        return sum / results.size();
    }

    private double computeFinalHitAtK(List<QueryResult> results, int k) {
        if (results.isEmpty()) {
            return 0.0;
        }
        long hits = results.stream()
                .filter(r -> r.finalHits.stream().limit(k)
                        .map(hit -> finalChunkId(hit, r.candidates))
                        .anyMatch(r.query.referenceChunkId()::equals))
                .count();
        return (double) hits / results.size();
    }

    private double computeFinalContextRecallAtK(List<QueryResult> results, int k) {
        return computeFinalHitAtK(results, k);
    }

    private double computeFinalMrr(List<QueryResult> results) {
        if (results.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (QueryResult r : results) {
            for (int i = 0; i < r.finalHits.size(); i++) {
                if (r.query.referenceChunkId().equals(finalChunkId(r.finalHits.get(i), r.candidates))) {
                    sum += 1.0 / (i + 1);
                    break;
                }
            }
        }
        return sum / results.size();
    }

    private double computeFinalPhraseRecall(List<QueryResult> results) {
        if (results.isEmpty()) {
            return 0.0;
        }
        return results.stream()
                .mapToDouble(this::finalPhraseRecall)
                .average()
                .orElse(0.0);
    }

    private double finalPhraseRecall(QueryResult result) {
        Set<String> meaningful = Arrays.stream(result.query.referenceContent().toLowerCase(Locale.ROOT).split("\\s+"))
                .filter(word -> word.length() >= 4)
                .collect(Collectors.toSet());
        if (meaningful.isEmpty()) {
            return 1.0;
        }
        String combined = result.finalHits.stream()
                .map(RetrievalHit::content)
                .filter(Objects::nonNull)
                .collect(Collectors.joining(" "))
                .toLowerCase(Locale.ROOT);
        long found = meaningful.stream().filter(combined::contains).count();
        return (double) found / meaningful.size();
    }

    private String finalChunkId(RetrievalHit hit, List<RankedCandidateHit> candidates) {
        return findCandidateMatch(hit, candidates)
                .map(match -> match.hit().chunkId())
                .orElse("");
    }

    private void exportDatasetRoot(List<QueryResult> results,
                                   List<IngestedDocument> docs,
                                   List<DocumentFailure> failures,
                                   String kbId,
                                   Path root) throws Exception {
        Map<String, IngestedDocument> docMap = docs.stream()
                .collect(Collectors.toMap(d -> d.docId, d -> d));
        Map<String, IngestedDocument> docBySourceIdentity = docs.stream()
                .collect(Collectors.toMap(
                        d -> ReferenceRebinder.sourceIdentity(d.source.sourceUrl(), d.sha256(), d.source.filename()),
                        d -> d,
                        (left, right) -> left,
                        LinkedHashMap::new));

        Path datasetPath = root.resolve(Path.of("datasets", "doc-ingestion", DATASET_ID + ".jsonl"));
        Files.createDirectories(datasetPath.getParent());

        List<Map<String, Object>> datasetRows = new ArrayList<>();
        try (var writer = Files.newBufferedWriter(datasetPath, StandardCharsets.UTF_8)) {
            for (QueryResult r : results) {
                IngestedDocument doc = docForQuery(r.query, docMap, docBySourceIdentity);
                Map<String, Object> metadata = rowMetadata(r, doc, kbId);

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sampleId", firstNonBlank(r.query.sampleId(), UUID.randomUUID().toString()));
                row.put("datasetId", DATASET_ID);
                row.put("sourceGroupId", firstNonBlank(r.query.sourceGroupId(), r.query.referenceDocId()));
                row.put("split", firstNonBlank(r.query.split(), doc != null ? doc.source.split() : "calibration"));
                row.put("fileId", firstNonBlank(r.query.fileId(), r.query.referenceDocId()));
                row.put("fileFormat", r.query.format());
                row.put("sourceUrl", firstNonBlank(r.query.sourceUrl(), doc != null ? doc.source.sourceUrl() : null));
                row.put("userInput", r.query.queryText());
                row.put("referenceContextIds", List.of(r.query.referenceChunkId()));
                row.put("metadata", metadata);

                writer.write(jsonlMapper.writeValueAsString(row));
                writer.newLine();
                datasetRows.add(row);
            }
        }

        Map<String, Object> splitManifest = buildSplitManifest(datasetRows);
        Path splitPath = root.resolve(Path.of("manifests", "splits", DATASET_ID + ".json"));
        Files.createDirectories(splitPath.getParent());
        objectMapper.writeValue(splitPath.toFile(), splitManifest);
        String splitManifestHash = manifestHash(splitPath);

        String datasetHash = manifestHash(datasetPath);
        Map<String, Object> datasetManifest = buildDatasetManifest(datasetRows, datasetHash, splitManifest, splitManifestHash);
        Path manifestPath = root.resolve(Path.of("manifests", "datasets", DATASET_ID + ".json"));
        Files.createDirectories(manifestPath.getParent());
        objectMapper.writeValue(manifestPath.toFile(), datasetManifest);

        writeMetrics(results, docs, root, datasetHash, splitManifest);
        writeSourceManifest(docs, failures, root);
        writeIngestionModelProvenance(docs, failures, root);
    }

    private IngestedDocument docForQuery(GroundedQuery query,
                                         Map<String, IngestedDocument> docMap,
                                         Map<String, IngestedDocument> docBySourceIdentity) {
        IngestedDocument doc = docMap.get(query.referenceDocId());
        if (doc != null) {
            return doc;
        }
        if (StringUtils.hasText(query.sourceUrl())
                && StringUtils.hasText(query.sourceSha256())
                && StringUtils.hasText(query.referenceDocFilename())) {
            return docBySourceIdentity.get(ReferenceRebinder.sourceIdentity(
                    query.sourceUrl(), query.sourceSha256(), query.referenceDocFilename()));
        }
        return null;
    }

    private Map<String, Object> rowMetadata(QueryResult r, IngestedDocument doc, String kbId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("format", r.query.format());
        metadata.put("referenceContent", r.query.referenceContent());
        metadata.put("generationMethod", r.query.generationMethod());
        metadata.put("queryDisambiguation", Map.of(
                "enabled", false,
                "method", "metadata-only-source-identity",
                "sourceHint", r.query.sourceHint()
        ));
        metadata.putAll(questionAuthorshipMetadata(r.query));
        if (StringUtils.hasText(r.query.referenceAnswer())) {
            metadata.put("referenceAnswer", r.query.referenceAnswer());
        }
        metadata.put("sourceUrl", firstNonBlank(r.query.sourceUrl(), doc != null ? doc.source.sourceUrl() : null));
        metadata.put("sourceSha256", firstNonBlank(r.query.sourceSha256(), doc != null ? doc.sha256 : null));
        metadata.put("sourceGroup", firstNonBlank(r.query.sourceGroup(), doc != null ? doc.source.sourceGroup() : null));
        metadata.put("license", firstNonBlank(r.query.license(), doc != null ? doc.source.license() : null));
        metadata.put("knowledgeBaseId", kbId);
        metadata.put("referenceDocId", r.query.referenceDocId());
        if (doc != null) {
            metadata.put("newReferenceDocId", doc.docId());
        }
        metadata.put("referenceDocFilename", r.query.referenceDocFilename());
        metadata.put("parser", doc != null ? parserForSource(doc.source) : parserForFormat(r.query.format()));
        addChunkerMetadata(metadata, doc != null ? doc.source : null, r.query.format());
        metadata.put("embeddingModel", "bge-m3");
        metadata.put("embeddingProvider", "ollama");
        metadata.put("embeddingDimension", 1024);
        metadata.put("vectorIndex", "milvus");
        metadata.put("vectorMetric", "COSINE");
        metadata.put("ingestionPath", "mq-outbox");
        metadata.put("mqEnabled", true);
        metadata.put("mineruEnabled", doc != null && doc.mineru.enabled());
        if (doc != null) {
            metadata.put("sourceBytes", doc.sizeBytes());
            metadata.put("downloadedAt", doc.downloadedAt());
            metadata.put("mq", mqMetadata(doc.mqTrace(), doc.chunks().size(), doc.milvusEvidence()));
            metadata.put("mineru", mineruMetadata(doc.mineru()));
        }
        metadata.put("candidateContexts", candidateContexts(r.candidates));
        metadata.put("retrievedContexts", retrievedContextsFromFinalHits(r.finalHits, r.candidates));
        Map<String, Object> retrievalProvenance = new LinkedHashMap<>();
        retrievalProvenance.put("candidateK", CANDIDATE_K);
        retrievalProvenance.put("finalTopK", TOP_K);
        retrievalProvenance.put("rrfK", RRF_K);
        retrievalProvenance.put("finalPath", "KnowledgeBaseSimilaritySearcher.searchByKnowledgeBaseIds");
        retrievalProvenance.put("candidatePath", "KnowledgeBaseSimilaritySearcher.searchRankedCandidateHitsByKnowledgeBaseIds");
        retrievalProvenance.put("rerankerExpected", true);
        retrievalProvenance.put("rerankerMaxCandidates", CANDIDATE_K);
        retrievalProvenance.put("rerankerProvider", rerankerProperties.getProvider());
        retrievalProvenance.put("rerankerModel", rerankerProperties.getModelId());
        retrievalProvenance.put("primaryMetricsSource", "post-rerank-final-hits");
        if (r.rerankExecution() != null) {
            retrievalProvenance.put("rerankerInputCandidateCount", r.rerankExecution().inputCandidateCount());
            retrievalProvenance.put("rerankerOutcome", r.rerankExecution().outcome());
            retrievalProvenance.put("rerankerFallback", r.rerankExecution().fallback());
        }
        metadata.put("retrievalProvenance", retrievalProvenance);
        metadata.put("retrievalLatency", Map.of(
                "candidatePathMs", r.candidatePathMs,
                "finalProductionPathMs", r.finalPathMs
        ));
        return metadata;
    }

    static Map<String, Object> questionAuthorshipMetadata(GroundedQuery query) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if ("manual-reviewed-no-source-v1".equals(query.generationMethod())
                || "llm-generated-llm-reviewed-v1".equals(query.generationMethod())
                || "codex-manual-assisted-llm-reviewed-v1".equals(query.generationMethod())) {
            metadata.put("questionProvenance", Map.of(
                    "method", "codex-manual-assisted-llm-reviewed-v1".equals(query.generationMethod())
                            ? "codex-manual-assisted-no-source-v1"
                            : "llm-generated-llm-reviewed-v1".equals(query.generationMethod())
                                    ? "llm-assisted-no-source-v1"
                                    : "manual-reviewed-no-source-v1",
                    "questionId", query.questionId(),
                    "questionSetVersion", query.questionSetVersion(),
                    "sourceIdentityInjected", false,
                    "referenceNeedleInjected", false,
                    "referenceAnswerInjected", false
            ));
        }
        if (query.llmProvenance() != null) {
            metadata.put("llmProvenance", Map.of(
                    "generatorModel", query.llmProvenance().generatorModel(),
                    "generatorTool", query.llmProvenance().generatorTool(),
                    "reviewerModel", query.llmProvenance().reviewerModel(),
                    "reviewerTool", query.llmProvenance().reviewerTool(),
                    "reviewerPromptVersion", query.llmProvenance().reviewerPromptVersion()
            ));
        }
        if (StringUtils.hasText(query.auditStatus())) {
            metadata.put("auditStatus", query.auditStatus());
        }
        return metadata;
    }

    private List<Map<String, Object>> candidateContexts(List<RankedCandidateHit> candidates) {
        List<Map<String, Object>> contexts = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            RankedCandidateHit candidate = candidates.get(i);
            MilvusSearchHit hit = candidate.hit();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", hit.chunkId());
            m.put("chunkId", hit.chunkId());
            m.put("documentId", hit.documentId());
            m.put("documentName", hit.documentName());
            m.put("chunkIndex", hit.chunkIndex());
            m.put("sourceLocator", hit.sourceLocator());
            m.put("score", hit.score());
            m.put("content", hit.content());
            Map<String, Object> rankSignals = new LinkedHashMap<>();
            rankSignals.put("candidateRank", i + 1);
            rankSignals.put("denseRank", candidate.denseRank());
            rankSignals.put("bm25Rank", candidate.bm25Rank());
            rankSignals.put("denseScore", candidate.denseScore());
            rankSignals.put("bm25Score", candidate.bm25Score());
            rankSignals.put("fusedScore", candidate.fusedScore());
            m.put("rankSignals", rankSignals);
            contexts.add(m);
        }
        return contexts;
    }

    private List<Map<String, Object>> retrievedContexts(List<RankedCandidateHit> candidates) {
        return candidates.stream()
                .map(RankedCandidateHit::hit)
                .map(h -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("chunkId", h.chunkId());
                    m.put("documentId", h.documentId());
                    m.put("documentName", h.documentName());
                    m.put("chunkIndex", h.chunkIndex());
                    m.put("sourceLocator", h.sourceLocator());
                    m.put("score", h.score());
                    m.put("content", h.content());
                    return m;
                })
                .toList();
    }

    private List<Map<String, Object>> retrievedContextsFromFinalHits(List<RetrievalHit> hits, List<RankedCandidateHit> candidates) {
        List<Map<String, Object>> contexts = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            RetrievalHit h = hits.get(i);
            Optional<CandidateMatch> candidateMatch = findCandidateMatch(h, candidates);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("chunkId", firstNonBlank(
                    h.childId(),
                    candidateMatch.map(match -> match.hit().chunkId())
                            .orElseGet(() -> "unmatched-final-hit:" + h.documentId() + ":" + h.chunkIndex())));
            m.put("documentId", h.documentId());
            m.put("documentName", h.documentName());
            m.put("chunkIndex", h.chunkIndex());
            m.put("sourceLocator", h.sourceLocator());
            m.put("score", h.score());
            m.put("scoreType", h.scoreType());
            m.put("finalRank", i + 1);
            m.put("candidateRank", candidateMatch.map(CandidateMatch::candidateRank).orElse(null));
            m.put("rerankerRank", i + 1);
            m.put("rerankerScore", h.score());
            m.put("rerankerScoreType", h.scoreType());
            m.put("reranked", "reranker".equals(h.scoreType()));
            m.put("fallbackReason", candidateMatch.isEmpty()
                    ? "candidate-match-missing"
                    : ("reranker".equals(h.scoreType()) ? null : h.scoreType()));
            m.put("content", h.content());
            contexts.add(m);
        }
        return contexts;
    }

    private Optional<CandidateMatch> findCandidateMatch(RetrievalHit hit, List<RankedCandidateHit> candidates) {
        String content = hit.content();
        for (int i = 0; i < candidates.size(); i++) {
            MilvusSearchHit candidate = candidates.get(i).hit();
            if (!Objects.equals(candidate.documentId(), hit.documentId())) {
                continue;
            }
            Integer candidateChunkIndex = candidate.chunkIndex() != null && candidate.chunkIndex() >= 0
                    ? candidate.chunkIndex()
                    : null;
            if (!Objects.equals(candidateChunkIndex, hit.chunkIndex())) {
                continue;
            }
            if (!Objects.equals(
                    candidate.content(),
                    content
            )) {
                continue;
            }
            return Optional.of(new CandidateMatch(i + 1, candidate));
        }
        return Optional.empty();
    }

    private Map<String, Object> mqMetadata(MqTrace trace, int chunkCount, boolean milvusEvidence) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("outboxEventId", trace.eventId());
        metadata.put("idempotencyKey", trace.idempotencyKey());
        metadata.put("outboxStatus", trace.outboxStatus());
        metadata.put("consumerCompleted", trace.consumerCompleted());
        metadata.put("parseStatus", trace.parseStatus());
        metadata.put("chunkCount", chunkCount);
        metadata.put("milvusInserted", chunkCount > 0);
        metadata.put("milvusRetrievalProbeMatched", milvusEvidence);
        metadata.put("outboxCreatedAt", trace.createdAt() == null ? null : trace.createdAt().toString());
        return metadata;
    }

    static Map<String, Object> sanitizedMqMetadata(MqTrace trace, int chunkCount, boolean milvusEvidence) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (StringUtils.hasText(trace.eventId())) {
            metadata.put("outboxEventIdHash", DocumentIngestionRunStateStore.sha256(trace.eventId()));
        }
        if (StringUtils.hasText(trace.idempotencyKey())) {
            metadata.put("idempotencyKeyHash", DocumentIngestionRunStateStore.sha256(trace.idempotencyKey()));
        }
        metadata.put("outboxStatus", trace.outboxStatus());
        metadata.put("consumerCompleted", trace.consumerCompleted());
        metadata.put("parseStatus", trace.parseStatus());
        metadata.put("chunkCount", chunkCount);
        metadata.put("milvusInserted", chunkCount > 0);
        metadata.put("milvusRetrievalProbeMatched", milvusEvidence);
        metadata.put("outboxCreatedAt", trace.createdAt() == null ? null : trace.createdAt().toString());
        return metadata;
    }

    private Map<String, Object> mineruMetadata(MineruTrace trace) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("enabled", trace.enabled());
        metadata.put("selected", trace.selected());
        metadata.put("engineId", trace.engineId());
        metadata.put("pageChunkCount", trace.pageChunkCount());
        metadata.put("evidenceFields", trace.evidenceFields());
        metadata.put("pageLlmFallbackCount", trace.pageLlmFallbackCount());
        metadata.put("fallbackEvidenceValid", trace.fallbackEvidenceValid());
        metadata.put("fallbackEvidenceError", trace.fallbackEvidenceError());
        return metadata;
    }

    private void writeMetrics(List<QueryResult> results,
                              List<IngestedDocument> docs,
                              Path root,
                              String datasetHash,
                              Map<String, Object> splitManifest) throws Exception {
        Map<String, String> splitHashes = splitHashes(splitManifest);
        writeMetricsArtifact(results, docs, root.resolve("metrics.json"), datasetHash, splitHashes);
        List<QueryResult> searchResults = results.stream()
                .filter(result -> Set.of("calibration", "development").contains(result.query.split()))
                .toList();
        if (!searchResults.isEmpty()) {
            writeMetricsArtifact(
                    searchResults,
                    docs,
                    root.resolve("metrics-calibration-development.json"),
                    datasetHash,
                    splitHashes
            );
        }
        List<QueryResult> holdoutResults = results.stream()
                .filter(result -> "holdout".equals(result.query.split()))
                .toList();
        if (!holdoutResults.isEmpty()) {
            writeMetricsArtifact(
                    holdoutResults,
                    docs,
                    root.resolve("metrics-holdout.json"),
                    datasetHash,
                    splitHashes
            );
        }
    }

    private void writeMetricsArtifact(List<QueryResult> results,
                                      List<IngestedDocument> docs,
                                      Path path,
                                      String datasetHash,
                                      Map<String, String> allSplitHashes) throws Exception {
        Map<String, Long> filesByFormat = docs.stream()
                .collect(Collectors.groupingBy(d -> d.source.format(), LinkedHashMap::new, Collectors.counting()));
        Map<String, Long> queriesByFormat = results.stream()
                .collect(Collectors.groupingBy(r -> r.query.format(), LinkedHashMap::new, Collectors.counting()));
        Set<String> splits = results.stream().map(result -> result.query.split()).collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("runId", RUN_ID);
        metrics.put("acceptedSize", acceptedSizeRun());
        metrics.put("datasetHash", datasetHash);
        metrics.put("splits", splits);
        metrics.put("splitHashes", allSplitHashes.entrySet().stream()
                .filter(entry -> splits.contains(entry.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (left, right) -> left, LinkedHashMap::new)));
        metrics.put("documentCount", docs.size());
        metrics.put("queryCount", results.size());
        metrics.put("evaluationFormats", EVALUATION_FORMATS.stream().sorted().toList());
        metrics.put("evaluationScope", EVALUATION_FORMATS.size() == ACCEPTED_FORMAT_TARGETS.size()
                ? "full-format"
                : "targeted-format-regression");
        metrics.put("chunkCount", docs.stream().mapToInt(d -> d.chunks.size()).sum());
        metrics.put("hitAt3", computeFinalHitAtK(results, 3));
        metrics.put("contextRecallAt3", computeFinalContextRecallAtK(results, 3));
        metrics.put("hitAtK", computeFinalHitAtK(results, TOP_K));
        metrics.put("contextRecallAtK", computeFinalContextRecallAtK(results, TOP_K));
        metrics.put("mrr", computeFinalMrr(results));
        metrics.put("preRerankHitAtK", computeCandidateHitAtK(results, TOP_K));
        metrics.put("preRerankContextRecallAtK", computeCandidateContextRecallAtK(results, TOP_K));
        metrics.put("preRerankMrr", computeCandidateMrr(results));
        metrics.put("phraseRecall", computeFinalPhraseRecall(results));
        long finalHitCount = results.stream().mapToLong(result -> result.finalHits().size()).sum();
        long rerankedFinalHitCount = results.stream()
                .flatMap(result -> result.finalHits().stream())
                .filter(hit -> "reranker".equals(hit.scoreType()))
                .count();
        long fullyRerankedQueryCount = results.stream()
                .map(QueryResult::rerankExecution)
                .filter(Objects::nonNull)
                .filter(evidence -> !evidence.fallback())
                .count();
        long rerankFallbackQueryCount = results.stream()
                .map(QueryResult::rerankExecution)
                .filter(Objects::nonNull)
                .filter(RerankExecutionEvidence::fallback)
                .count();
        Map<Integer, Long> rerankerInputCandidateCounts = results.stream()
                .map(QueryResult::rerankExecution)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(
                        RerankExecutionEvidence::inputCandidateCount,
                        LinkedHashMap::new,
                        Collectors.counting()));
        metrics.put("finalHitCount", finalHitCount);
        metrics.put("rerankedFinalHitCount", rerankedFinalHitCount);
        metrics.put("rerankFallbackHitCount", finalHitCount - rerankedFinalHitCount);
        metrics.put("fullyRerankedQueryCount", fullyRerankedQueryCount);
        metrics.put("rerankFallbackQueryCount", rerankFallbackQueryCount);
        metrics.put("rerankerInputCandidateCounts", rerankerInputCandidateCounts);
        metrics.put("topK", TOP_K);
        metrics.put("candidateK", CANDIDATE_K);
        metrics.put("rrfK", RRF_K);
        metrics.put("rerankerMaxCandidates", CANDIDATE_K);
        metrics.put("retrievalConfig", retrievalConfig());
        Map<String, Double> oracleRecall = oracleRecallByFormat(results);
        metrics.put("oracleRecallAtCandidateKByFormat", oracleRecall);
        metrics.put("oracleRecallWaivers", oracleRecallWaivers(oracleRecall));
        metrics.put("perFormat", finalMetricsByFormat(results));
        metrics.put("filesByFormat", filesByFormat);
        metrics.put("queriesByFormat", queriesByFormat);
        metrics.put("timestamp", LocalDateTime.now().toString());
        objectMapper.writeValue(path.toFile(), metrics);
    }

    private Map<String, Object> retrievalConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("topK", TOP_K);
        config.put("candidateK", CANDIDATE_K);
        config.put("rrfK", RRF_K);
        config.put("evaluationFormats", EVALUATION_FORMATS.stream().sorted().toList());
        config.put("embeddingProvider", "ollama");
        config.put("embeddingModel", "bge-m3");
        config.put("vectorProvider", "milvus");
        config.put("rerankerProvider", rerankerProperties.getProvider());
        config.put("rerankerModel", rerankerProperties.getModelId());
        // rerankerMaxCandidates is candidateK-derived compatibility evidence, not an
        // independent override; rerankerMaxChunkChars records that Java no longer applies a
        // character window (0 = unbounded; the Python max_length=8192 token bound is the
        // sole model input authority). RAG-RR-AC-008 / RAG-RR-AC-004.
        config.put("rerankerMaxCandidates", CANDIDATE_K);
        config.put("rerankerMaxChunkChars", 0);
        config.put("rerankerConfidenceFilterEnabled", rerankerProperties.isEnableConfidenceFilter());
        config.put("rerankerScoreThreshold", rerankerProperties.getScoreThreshold());
        return config;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> splitHashes(Map<String, Object> splitManifest) {
        Map<String, Object> splits = (Map<String, Object>) splitManifest.get("splits");
        return splits.entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> String.valueOf(((Map<String, Object>) entry.getValue()).get("groupHash")),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    private Map<String, Map<String, Double>> finalMetricsByFormat(List<QueryResult> results) {
        return results.stream()
                .collect(Collectors.groupingBy(r -> r.query.format(), LinkedHashMap::new, Collectors.toList()))
                .entrySet()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> Map.of(
                                "hitAtK", computeFinalHitAtK(entry.getValue(), TOP_K),
                                "contextRecallAtK", computeFinalContextRecallAtK(entry.getValue(), TOP_K),
                                "oracleRecallAtCandidateK", computeCandidateContextRecallAtK(entry.getValue(), CANDIDATE_K),
                                "mrr", computeFinalMrr(entry.getValue()),
                                "phraseRecall", computeFinalPhraseRecall(entry.getValue())
                        ),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    private void writeSourceManifest(List<IngestedDocument> docs, List<DocumentFailure> failures, Path root) throws Exception {
        List<Map<String, Object>> sources = new ArrayList<>();
        for (IngestedDocument doc : docs) {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("documentIdHash", DocumentIngestionRunStateStore.sha256(doc.docId()));
            source.put("sourceUrl", doc.source().sourceUrl());
            source.put("filename", doc.source().filename());
            source.put("mimeType", doc.source().mimeType());
            source.put("sourceGroup", doc.source().sourceGroup());
            source.put("format", doc.source().format());
            source.put("license", doc.source().license());
            source.put("split", doc.source().split());
            source.put("archiveEntry", doc.source().archiveEntry());
            source.put("sha256", doc.sha256());
            if (isFrozenParsedSpreadsheetReplay(doc.source())) {
                source.put("sourceReplay", "frozen-parsed-context-v1");
            }
            source.put("sizeBytes", doc.sizeBytes());
            source.put("downloadedAt", doc.downloadedAt());
            source.put("parser", parserForSource(doc.source()));
            source.put("chunkCount", doc.chunks().size());
            source.put("mq", sanitizedMqMetadata(doc.mqTrace(), doc.chunks().size(), doc.milvusEvidence()));
            source.put("mineru", mineruMetadata(doc.mineru()));
            sources.add(source);
        }
        List<Map<String, Object>> failureRows = failures.stream()
                .map(failure -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sourceUrl", failure.source().sourceUrl());
                    row.put("filename", failure.source().filename());
                    row.put("format", failure.source().format());
                    row.put("split", failure.source().split());
                    row.put("error", failure.error());
                    return row;
                })
                .toList();
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("runId", RUN_ID);
        manifest.put("acceptedSize", acceptedSizeRun());
        manifest.put("discardedVlmTriggerAttempts", discardedVlmTriggerAttempts);
        manifest.put("sources", sources);
        manifest.put("failures", failureRows);
        objectMapper.writeValue(root.resolve("source-manifest.json").toFile(), manifest);
    }

    private void writeIngestionModelProvenance(List<IngestedDocument> docs,
                                               List<DocumentFailure> failures,
                                               Path root) throws Exception {
        String gitSha = evalEvidenceProperty("gitSha");
        String workingTreeContentSha256 = evalEvidenceProperty("workingTreeContentSha256");
        String gitBranch = System.getProperty(
                "chatagent.eval.docIngestion.gitBranch",
                "feat/rag-ingestion-parent-child-refactor");
        LocalDateTime artifactWriteTime = LocalDateTime.now();
        Optional<LocalDateTime> runStartedAt = docs.stream()
                .map(IngestedDocument::mqTrace)
                .map(MqTrace::createdAt)
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder());
        Long runWallClockElapsedMs = runStartedAt
                .map(start -> Math.max(0L, Duration.between(start, artifactWriteTime).toMillis()))
                .orElse(null);
        long persistedChildren = docs.stream().mapToLong(doc -> doc.chunks().size()).sum();
        long childrenWithDocumentContext = docs.stream()
                .flatMap(doc -> doc.chunks().stream())
                .filter(chunk -> StringUtils.hasText(chunk.getDocumentContext()))
                .count();
        long childrenWithContextPrefix = docs.stream()
                .flatMap(doc -> doc.chunks().stream())
                .filter(chunk -> StringUtils.hasText(chunk.getContextPrefix()))
                .count();
        long childrenWithMatchingProvenance = docs.stream()
                .flatMap(doc -> doc.chunks().stream())
                .filter(this::hasExpectedGlmIngestionProvenance)
                .count();
        if (acceptedSizeRun()) {
            int expectedSourceCount = expectedEvaluationSourceCount(EVALUATION_FORMATS);
            assertThat(documentEnhancerProperties.getModelId())
                    .as("accepted document enrichment must use the normal Z.AI Coding client")
                    .isEqualTo(ACCEPTED_CLIENT_KEY);
            assertThat(contextualChunkEnricherProperties.getModelId())
                    .as("accepted Child enrichment must use the normal Z.AI Coding client")
                    .isEqualTo(ACCEPTED_CLIENT_KEY);
            assertThat(gitSha).as("accepted GLM run must record the code revision")
                    .isNotBlank()
                    .doesNotStartWith("not-recorded");
            assertThat(workingTreeContentSha256)
                    .as("accepted GLM run must bind the exact dirty-worktree content")
                    .matches("(?:sha256:)?[a-fA-F0-9]{64}");
            assertThat(docs).as("accepted GLM run must complete the selected frozen sources")
                    .hasSize(expectedSourceCount);
            assertThat(failures).as("accepted GLM run cannot publish source failures").isEmpty();
            assertThat(persistedChildren).isPositive();
            assertThat(childrenWithDocumentContext).isEqualTo(persistedChildren);
            assertThat(childrenWithContextPrefix).isEqualTo(persistedChildren);
            assertThat(childrenWithMatchingProvenance).isEqualTo(persistedChildren);
            assertThat(docs.stream()
                    .filter(doc -> "PDF".equals(doc.source().format()))
                    .map(IngestedDocument::mineru)
                    .allMatch(trace -> pdfVlmGate(trace) == PdfVlmGate.ACCEPT))
                    .as("accepted PDF revisions must have persisted zero VLM fallback evidence")
                    .isTrue();
            assertThat(runStartedAt).as("accepted GLM run must retain an outbox/document start time").isPresent();
        }

        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("model", Map.of(
                "provider", ACCEPTED_PROVIDER,
                "id", ACCEPTED_MODEL_ID,
                "clientKey", ACCEPTED_CLIENT_KEY));
        provenance.put("gitBranch", gitBranch);
        provenance.put("gitSha", gitSha);
        provenance.put("workingTreeContentSha256", workingTreeContentSha256);
        provenance.put("sourceManifestHash", acceptedSizeRun()
                ? FROZEN_SOURCE_MANIFEST_HASH
                : manifestHash(root.resolve("source-manifest.json")));
        provenance.put("sourceCount", docs.size() + failures.size());
        provenance.put("documentPromptVersion", documentEnhancerProperties.getPromptVersion());
        provenance.put("contextPromptVersion", contextualChunkEnricherProperties.getPromptVersion());
        provenance.put("completedSources", docs.size());
        provenance.put("failedSources", failures.size());
        provenance.put("persistedChildren", persistedChildren);
        provenance.put("childrenWithDocumentContext", childrenWithDocumentContext);
        provenance.put("childrenWithContextPrefix", childrenWithContextPrefix);
        provenance.put("childrenWithMatchingProvenance", childrenWithMatchingProvenance);
        provenance.put("discardedVlmTriggerAttempts", discardedVlmTriggerAttempts);
        provenance.put("runStartedAt", runStartedAt.map(LocalDateTime::toString).orElse(null));
        provenance.put("artifactWriteTime", artifactWriteTime.toString());
        provenance.put("runWallClockElapsedMs", runWallClockElapsedMs);
        provenance.put("normalRuntimeAssignmentChanged", false);
        objectMapper.writeValue(root.resolve("ingestion-model-provenance.json").toFile(), provenance);
    }

    private void assertExpectedGlmIngestionProvenance(KnowledgeChunkDTO chunk) {
        Map<String, Object> metadata = parseMetadata(chunk.getMetadata());
        assertThat(metadata)
                .containsEntry("documentModelId", ACCEPTED_CLIENT_KEY)
                .containsEntry("documentPromptVersion", documentEnhancerProperties.getPromptVersion())
                .containsEntry("contextModelId", ACCEPTED_CLIENT_KEY)
                .containsEntry("contextPromptVersion", contextualChunkEnricherProperties.getPromptVersion());
    }

    private boolean hasExpectedGlmIngestionProvenance(KnowledgeChunkDTO chunk) {
        if (!StringUtils.hasText(chunk.getDocumentContext()) || !StringUtils.hasText(chunk.getContextPrefix())) {
            return false;
        }
        Map<String, Object> metadata = parseMetadata(chunk.getMetadata());
        return Objects.equals(metadata.get("documentModelId"), ACCEPTED_CLIENT_KEY)
                && Objects.equals(metadata.get("documentPromptVersion"), documentEnhancerProperties.getPromptVersion())
                && Objects.equals(metadata.get("contextModelId"), ACCEPTED_CLIENT_KEY)
                && Objects.equals(metadata.get("contextPromptVersion"), contextualChunkEnricherProperties.getPromptVersion());
    }

    private String evalEvidenceProperty(String suffix) {
        String value = System.getProperty("chatagent.eval.docIngestion." + suffix);
        return StringUtils.hasText(value) ? value.trim() : "not-recorded-smoke";
    }

    private Map<String, Object> buildSplitManifest(List<Map<String, Object>> rows) {
        Map<String, LinkedHashSet<String>> groupsBySplit = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            groupsBySplit.computeIfAbsent(row.get("split").toString(), ignored -> new LinkedHashSet<>())
                    .add(row.get("sourceGroupId").toString());
        }
        Map<String, Object> splits = new LinkedHashMap<>();
        groupsBySplit.forEach((split, groupIds) -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("groupIds", new ArrayList<>(groupIds));
            details.put("groupHash", manifestHash(groupIds));
            splits.put(split, details);
        });
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", 1);
        manifest.put("datasetId", DATASET_ID);
        manifest.put("splits", splits);
        return manifest;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildDatasetManifest(List<Map<String, Object>> rows,
                                                     String datasetHash,
                                                     Map<String, Object> splitManifest,
                                                     String splitManifestHash) {
        Map<String, Object> splitDetails = (Map<String, Object>) splitManifest.get("splits");
        Map<String, Object> splits = new LinkedHashMap<>();
        splitDetails.forEach((split, detailsValue) -> {
            Map<String, Object> details = (Map<String, Object>) detailsValue;
            long recordCount = rows.stream().filter(row -> split.equals(row.get("split"))).count();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("recordCount", recordCount);
            summary.put("groupCount", ((List<?>) details.get("groupIds")).size());
            summary.put("groupHash", details.get("groupHash"));
            splits.put(split, summary);
        });

        Set<String> groupIds = new LinkedHashSet<>();
        Set<String> sourceIds = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            groupIds.add(row.get("sourceGroupId").toString());
            Map<String, Object> meta = (Map<String, Object>) row.get("metadata");
            if (meta != null && meta.get("sourceGroup") != null) {
                sourceIds.add(meta.get("sourceGroup").toString());
            }
        }

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", 1);
        manifest.put("datasetId", DATASET_ID);
        manifest.put("version", 1);
        manifest.put("sourceIds", List.copyOf(sourceIds));
        manifest.put("recordSchema", "eval-doc-ingestion-dataset-record.schema.json");
        manifest.put("localPath", "datasets/doc-ingestion/" + DATASET_ID + ".jsonl");
        manifest.put("datasetHash", datasetHash);
        manifest.put("splitManifestPath", "manifests/splits/" + DATASET_ID + ".json");
        manifest.put("splitManifestHash", splitManifestHash);
        manifest.put("recordCount", rows.size());
        manifest.put("groupCount", groupIds.size());
        manifest.put("splits", splits);
        manifest.put("provenance", Map.of(
                "provider", "ollama",
                "modelName", "bge-m3",
                "embeddingModel", "bge-m3",
                "exportTimestamp", LocalDateTime.now().toString()
        ));
        return manifest;
    }

    private static List<SourceFile> buildAcceptedCatalog() throws Exception {
        // B3.2 fail-closed: frozen source manifest is mandatory for accepted-size runs.
        // Dynamic discovery is not permitted — recall gate must compare against Phase 10 baseline.
        Path manifestPath = frozenSourceManifestPath();
        assertPinnedSourceManifest(manifestPath);
        return buildFrozenSourceCatalog(manifestPath);
    }

    // -----------------------------------------------------------------------
    // B3.2: Frozen-source replay mode
    // -----------------------------------------------------------------------

    /**
     * Loads the frozen source catalog from a pinned manifest, preserving exact
     * source-group/split/format mapping from the baseline run. Returns source files
     * with their expected SHA-256 hashes stored for verification during download.
     */
    private static List<SourceFile> buildFrozenSourceCatalog(Path manifestPath) throws Exception {
        assertPinnedSourceManifest(manifestPath);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(manifestPath.toFile());
        JsonNode sources = root.path("sources");
        assertThat(sources.isArray())
                .as("Frozen source manifest must contain a sources array")
                .isTrue();

        List<SourceFile> catalog = new ArrayList<>();
        for (JsonNode src : sources) {
            String url = src.path("sourceUrl").asText();
            String filename = src.path("filename").asText();
            String mimeType = src.path("mimeType").asText();
            String sourceGroup = src.path("sourceGroup").asText();
            String format = src.path("format").asText();
            String license = src.path("license").asText();
            String split = src.path("split").asText();
            String sha256 = src.path("sha256").asText();
            String archiveEntry = src.path("archiveEntry").asText(null);
            if (archiveEntry != null && archiveEntry.isEmpty()) {
                archiveEntry = null;
            }

            SourceFile sourceFile = archiveEntry != null
                    ? archive(frozenArchiveDownloadUrl(url, archiveEntry), archiveEntry,
                            filename, mimeType, sourceGroup, format, license, split)
                    : direct(url, filename, mimeType, sourceGroup, format, license, split);
            catalog.add(sourceFile.withExpectedSha256(sha256));
        }
        assertThat(catalog).as("Frozen source manifest must contain exactly 200 sources for B3.2 reproducible gate")
                .hasSize(FROZEN_SOURCE_COUNT);
        return catalog;
    }

    /**
     * Loads expected SHA-256 hashes from the frozen source manifest for download verification.
     * Fail-closed: throws if the manifest is missing.
     */
    private static Map<String, String> loadFrozenSourceHashes() throws Exception {
        return loadFrozenSourceHashes(frozenSourceManifestPath());
    }

    static Map<String, String> loadFrozenSourceHashes(Path manifestPath) throws Exception {
        assertPinnedSourceManifest(manifestPath);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(manifestPath.toFile());
        Map<String, String> hashes = new LinkedHashMap<>();
        for (JsonNode src : root.path("sources")) {
            String sourceUrl = src.path("sourceUrl").asText();
            String archiveEntry = src.path("archiveEntry").asText(null);
            if (StringUtils.hasText(archiveEntry)) {
                frozenArchiveDownloadUrl(sourceUrl, archiveEntry);
            }
            String filename = src.path("filename").asText();
            String sha256 = src.path("sha256").asText(null);
            String identity = ReferenceRebinder.sourceIdentity(sourceUrl, sha256, filename);
            hashes.put(identity, sha256);
        }
        assertThat(hashes)
                .as("Frozen source hash map must verify all 200 source identities")
                .hasSize(FROZEN_SOURCE_COUNT);
        return hashes;
    }

    private static Path frozenSourceManifestPath() {
        return configuredPath(
                "chatagent.eval.docIngestion.frozenSourceManifestPath",
                FROZEN_SOURCE_MANIFEST_PATH);
    }

    private static Path baselineDatasetPath() {
        return configuredPath(
                "chatagent.eval.docIngestion.baselineDatasetPath",
                BASELINE_DATASET_PATH);
    }

    private static Path configuredPath(String propertyName, Path defaultPath) {
        String configured = System.getProperty(propertyName);
        return StringUtils.hasText(configured) ? Path.of(configured) : defaultPath;
    }

    static void assertPinnedSourceManifest(Path manifestPath) throws Exception {
        assertThat(Files.exists(manifestPath))
                .as("B3.2 accepted-size run requires frozen source manifest at %s; "
                        + "dynamic discovery is not permitted for reproducible recall gate", manifestPath)
                .isTrue();
        assertThat(manifestHash(manifestPath))
                .as("Frozen source manifest must match pinned Phase 10a bytes")
                .isEqualTo(FROZEN_SOURCE_MANIFEST_HASH);

        ObjectMapper mapper = new ObjectMapper();
        JsonNode sources = mapper.readTree(manifestPath.toFile()).path("sources");
        assertThat(sources.isArray())
                .as("Frozen source manifest must contain a sources array")
                .isTrue();
        assertThat(sources.size())
                .as("Frozen source manifest must contain exactly 200 sources")
                .isEqualTo(FROZEN_SOURCE_COUNT);
        Set<String> identities = new LinkedHashSet<>();
        for (JsonNode src : sources) {
            String sourceUrl = src.path("sourceUrl").asText();
            String archiveEntry = src.path("archiveEntry").asText(null);
            if (StringUtils.hasText(archiveEntry)) {
                frozenArchiveDownloadUrl(sourceUrl, archiveEntry);
            }
            String filename = src.path("filename").asText();
            String sha256 = src.path("sha256").asText();
            assertThat(sourceUrl).as("sourceUrl is required for frozen source").isNotBlank();
            assertThat(filename).as("filename is required for frozen source").isNotBlank();
            assertThat(src.path("mimeType").asText()).as("mimeType is required for frozen source").isNotBlank();
            assertThat(src.path("sourceGroup").asText()).as("sourceGroup is required for frozen source").isNotBlank();
            assertThat(src.path("format").asText()).as("format is required for frozen source").isNotBlank();
            assertThat(src.path("license").asText()).as("license is required for frozen source").isNotBlank();
            assertThat(src.path("split").asText()).as("split is required for frozen source").isNotBlank();
            assertThat(sha256).as("sha256 is required for frozen source %s", filename).isNotBlank();
            identities.add(ReferenceRebinder.sourceIdentity(sourceUrl, sha256, filename));
        }
        assertThat(identities)
                .as("Frozen source manifest must have 200 unique stable identities")
                .hasSize(FROZEN_SOURCE_COUNT);
    }

    static String frozenArchiveDownloadUrl(String sourceUrl, String archiveEntry) {
        String suffix = "#" + archiveEntry;
        assertThat(sourceUrl)
                .as("Frozen archive sourceUrl must end with its archiveEntry")
                .endsWith(suffix);
        String archiveUrl = sourceUrl.substring(0, sourceUrl.length() - suffix.length());
        assertThat(archiveUrl)
                .as("Frozen archive download URL is required")
                .isNotBlank();
        return archiveUrl;
    }

    static void assertPinnedBaselineDataset(Path datasetPath) throws Exception {
        assertThat(Files.exists(datasetPath))
                .as("B3.2 accepted-size run requires baseline dataset at %s", datasetPath)
                .isTrue();
        assertThat(manifestHash(datasetPath))
                .as("Baseline dataset must match pinned Phase 10a bytes")
                .isEqualTo(BASELINE_DATASET_HASH);
        List<BaselineDatasetRow> rows = loadBaselineDatasetRows(datasetPath);
        assertThat(rows)
                .as("Baseline dataset must contain exactly 585 frozen rows")
                .hasSize(BASELINE_DATASET_ROW_COUNT);
        assertThat(rows)
                .as("Baseline dataset rows must remain single-reference")
                .allSatisfy(row -> {
                    assertThat(row.referenceContextCount()).isEqualTo(1);
                    assertThat(row.oldReferenceChunkId()).isNotBlank();
                });
    }

    // -----------------------------------------------------------------------
    // B3.2: Chunk inventory, rebinding, and receipt writing
    // -----------------------------------------------------------------------

    /**
     * Builds a deterministic chunk inventory sorted by source identity then chunkIndex.
     */
    private static List<ReferenceRebinder.NewChunk> buildChunkInventory(List<IngestedDocument> docs) {
        List<ReferenceRebinder.NewChunk> inventory = new ArrayList<>();
        for (IngestedDocument doc : docs) {
            for (KnowledgeChunkDTO chunk : doc.chunks) {
                inventory.add(new ReferenceRebinder.NewChunk(
                        doc.source.sourceUrl(),
                        doc.sha256,
                        doc.source.filename(),
                        chunk.getId(),
                        chunk.getChunkIndex(),
                        chunk.getContent()));
            }
        }
        inventory.sort(Comparator
                .comparing(ReferenceRebinder.NewChunk::sourceUrl)
                .thenComparing(ReferenceRebinder.NewChunk::sourceSha256)
                .thenComparing(ReferenceRebinder.NewChunk::filename)
                .thenComparingInt(ReferenceRebinder.NewChunk::chunkIndex));
        return inventory;
    }

    /**
     * Writes the deterministic chunk inventory as a JSON array.
     */
    private void writeChunkInventory(List<ReferenceRebinder.NewChunk> inventory,
                                     List<IngestedDocument> docs,
                                     Path path) throws Exception {
        // Build lookup from (sourceUrl, sourceSha256, filename) → document metadata.
        Map<String, IngestedDocument> docByKey = docs.stream()
                .collect(Collectors.toMap(
                        d -> ReferenceRebinder.sourceIdentity(d.source.sourceUrl(), d.sha256, d.source.filename()),
                        d -> d,
                        (a, b) -> a));
        objectMapper.writeValue(path.toFile(), inventory.stream()
                .map(chunk -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("sourceUrl", chunk.sourceUrl());
                    entry.put("sourceSha256", chunk.sourceSha256());
                    entry.put("filename", chunk.filename());
                    entry.put("chunkId", chunk.chunkId());
                    entry.put("chunkIndex", chunk.chunkIndex());
                    entry.put("contentLength", chunk.content().length());
                    entry.put("contentHash", manifestHashOrThrow(chunk.content().getBytes(StandardCharsets.UTF_8)));
                    String key = ReferenceRebinder.sourceIdentity(chunk.sourceUrl(), chunk.sourceSha256(), chunk.filename());
                    IngestedDocument doc = docByKey.get(key);
                    if (doc != null) {
                        entry.put("parser", parserForSource(doc.source));
                        Map<String, Object> chunkerMeta = new LinkedHashMap<>();
                        addChunkerMetadata(chunkerMeta, doc.source, doc.source.format());
                        entry.put("chunker", chunkerMeta.get("chunker"));
                    }
                    return entry;
                })
                .toList());
    }

    /**
     * Writes exact pre-retrieval chunk content for B3.3 evidence-only generation.
     */
    void writeChunkEvidence(List<ReferenceRebinder.NewChunk> inventory,
                            List<IngestedDocument> docs,
                            Path path) throws Exception {
        Map<String, IngestedDocument> docByKey = docs.stream()
                .collect(Collectors.toMap(
                        d -> ReferenceRebinder.sourceIdentity(d.source.sourceUrl(), d.sha256, d.source.filename()),
                        d -> d,
                        (a, b) -> a));
        objectMapper.writeValue(path.toFile(), inventory.stream()
                .map(chunk -> {
                    String key = ReferenceRebinder.sourceIdentity(chunk.sourceUrl(), chunk.sourceSha256(), chunk.filename());
                    IngestedDocument doc = Objects.requireNonNull(
                            docByKey.get(key), "Chunk evidence must resolve to an ingested source");
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("sourceUrl", chunk.sourceUrl());
                    entry.put("sourceSha256", chunk.sourceSha256());
                    entry.put("filename", chunk.filename());
                    entry.put("sourceGroup", doc.source.sourceGroup());
                    entry.put("format", doc.source.format());
                    entry.put("split", doc.source.split());
                    entry.put("chunkId", chunk.chunkId());
                    entry.put("chunkIndex", chunk.chunkIndex());
                    entry.put("contentLength", chunk.content().length());
                    entry.put("contentHash", manifestHashOrThrow(chunk.content().getBytes(StandardCharsets.UTF_8)));
                    entry.put("content", chunk.content());
                    entry.put("parser", parserForSource(doc.source));
                    Map<String, Object> chunkerMeta = new LinkedHashMap<>();
                    addChunkerMetadata(chunkerMeta, doc.source, doc.source.format());
                    entry.put("chunker", chunkerMeta.get("chunker"));
                    return entry;
                })
                .toList());
    }

    /**
     * Loads baseline dataset rows as narrow RebindInput records for reference rebinding.
     * Only carries source identity + reference content — no query/retrieval/scoring fields.
     */
    static List<BaselineDatasetRow> loadBaselineDatasetRows(Path datasetPath) throws Exception {
        List<BaselineDatasetRow> rows = new ArrayList<>();
        try (var reader = Files.newBufferedReader(datasetPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = new ObjectMapper().readTree(line);
                JsonNode meta = node.path("metadata");
                JsonNode referenceContextIds = node.path("referenceContextIds");
                rows.add(new BaselineDatasetRow(
                        node.path("sampleId").asText(),
                        node.path("sourceGroupId").asText(null),
                        node.path("split").asText(null),
                        node.path("fileId").asText(null),
                        node.path("fileFormat").asText(null),
                        node.path("sourceUrl").asText(null),
                        node.path("userInput").asText(null),
                        meta.path("sourceSha256").asText(null),
                        meta.path("referenceDocFilename").asText(null),
                        meta.path("sourceGroup").asText(null),
                        meta.path("license").asText(null),
                        meta.path("generationMethod").asText(null),
                        referenceContextIds.path(0).asText(null),
                        referenceContextIds.isArray() ? referenceContextIds.size() : 0,
                        meta.path("referenceContent").asText(null),
                        meta.path("referenceAnswer").asText(null)));
            }
        }
        return rows;
    }

    /**
     * Writes the reference-rebind receipt sorted by sampleId, with per-row details
     * and aggregate hashes for the baseline dataset, source manifest, and chunk inventory.
     */
    private void writeRebindReceipt(List<ReferenceRebinder.RebindOutput> results,
                                     List<BaselineDatasetRow> baselineRows,
                                     Path receiptPath,
                                     Path baselinePath,
                                     Path inventoryPath) throws Exception {
        Map<String, Object> receipt = buildRebindReceipt(
                results,
                baselineRows,
                manifestHash(baselinePath),
                manifestHash(frozenSourceManifestPath()),
                manifestHash(inventoryPath));
        objectMapper.writeValue(receiptPath.toFile(), receipt);
    }

    static Map<String, Object> buildRebindReceipt(List<ReferenceRebinder.RebindOutput> results,
                                                   List<BaselineDatasetRow> baselineRows,
                                                   String baselineDatasetHash,
                                                   String sourceManifestHash,
                                                   String chunkInventoryHash) {
        long bound = results.stream().filter(r -> "bound".equals(r.status())).count();
        long missing = results.stream().filter(r -> "missing".equals(r.status())).count();

        Map<String, BaselineDatasetRow> rowBySampleId = baselineRows.stream()
                .collect(Collectors.toMap(BaselineDatasetRow::sampleId, r -> r));

        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("baselineDatasetHash", baselineDatasetHash);
        receipt.put("sourceManifestHash", sourceManifestHash);
        receipt.put("chunkInventoryHash", chunkInventoryHash);
        receipt.put("totalRows", results.size());
        receipt.put("bound", bound);
        receipt.put("missing", missing);
        receipt.put("rows", results.stream()
                .sorted(Comparator.comparing(ReferenceRebinder.RebindOutput::sampleId))
                .map(r -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sampleId", r.sampleId());
            row.put("status", r.status());
            row.put("sourceIdentity", r.sourceIdentity());
            BaselineDatasetRow input = rowBySampleId.get(r.sampleId());
            if (input != null) {
                row.put("split", input.split());
                row.put("format", input.fileFormat());
                String contentHash = input.referenceContent() != null && !input.referenceContent().isEmpty()
                        ? manifestHashOrThrow(input.referenceContent().getBytes(StandardCharsets.UTF_8))
                        : "sha256:empty";
                row.put("oldContentHash", contentHash);
            }
            row.put("oldReferenceChunkId", r.oldReferenceChunkId());
            row.put("newReferenceChunkId", r.newReferenceChunkId());
            row.put("auditWindowChunkIds", r.auditWindowChunkIds());
            row.put("windowLength", r.windowLength());
            row.put("matchMethod", r.matchMethod());
            row.put("matchCoverage", r.matchCoverage());
            row.put("tieBreak", r.tieBreak());
            return row;
        }).toList());
        return receipt;
    }

    /**
     * Asserts the B3.2 rebind gate: all rows must be bound and no rows may be missing.
     */
    private void assertRebindGate(List<ReferenceRebinder.RebindOutput> results) {
        long missing = results.stream().filter(r -> "missing".equals(r.status())).count();
        assertThat(missing)
                .as("B3.2 rebind gate: no rows should be missing (content not found in new chunks)")
                .isZero();
        assertThat(results.stream().filter(r -> "bound".equals(r.status())).count())
                .as("B3.2 rebind gate: all rows must be bound")
                .isEqualTo((long) results.size());
    }

    /**
     * Builds GroundedQuery list from baseline dataset rows and rebind outputs.
     * Each query uses the rebound primary chunk as referenceChunkId.
     */
    static List<GroundedQuery> buildReboundQueries(
            List<BaselineDatasetRow> baselineRows,
            List<ReferenceRebinder.RebindOutput> rebindResults) {
        Map<String, ReferenceRebinder.RebindOutput> bySampleId = rebindResults.stream()
                .collect(Collectors.toMap(ReferenceRebinder.RebindOutput::sampleId, r -> r));
        List<GroundedQuery> queries = new ArrayList<>();
        for (BaselineDatasetRow row : baselineRows) {
            ReferenceRebinder.RebindOutput rebind = bySampleId.get(row.sampleId());
            assertThat(rebind)
                    .as("Every baseline row must have a rebind output: sampleId=%s", row.sampleId())
                    .isNotNull();
            assertThat(rebind.status())
                    .as("Rebind must be bound for sampleId=%s (gate passed above)", row.sampleId())
                    .isEqualTo("bound");
            queries.add(new GroundedQuery(
                    row.userInput(),
                    rebind.newReferenceChunkId(),
                    row.fileId(),
                    row.referenceDocFilename(),
                    row.fileFormat(),
                    row.referenceContent(),
                    row.generationMethod(),
                    null,
                    null,
                    row.split(),
                    row.fileFormat(),
                    row.sampleId(),
                    "baseline-v1",
                    row.referenceAnswer(),
                    row.sampleId(),
                    row.sourceGroupId(),
                    row.fileId(),
                    row.sourceUrl(),
                    row.sourceSha256(),
                    row.sourceGroup(),
                    row.license()));
        }
        return queries;
    }

    /**
     * Runs retrieval for each query, returning QueryResult list.
     */
    private List<QueryResult> performRetrieval(List<GroundedQuery> allQueries, String kbId) throws Exception {
        return performRetrieval(allQueries, kbId, null);
    }

    private List<QueryResult> performRetrieval(List<GroundedQuery> allQueries,
                                               String kbId,
                                               Path checkpointPath) throws Exception {
        List<QueryResult> results = new ArrayList<>();
        DocumentIngestionQueryCheckpointStore checkpointStore = checkpointPath == null
                ? null
                : new DocumentIngestionQueryCheckpointStore(checkpointPath, jsonlMapper);
        String corpusFingerprint = runState == null
                ? "ephemeral"
                : DocumentIngestionRunStateStore.corpusFingerprint(runState);
        Map<String, QueryResult> completed = checkpointStore == null
                ? Map.of()
                : checkpointStore.loadCompatible(RUN_ID, kbId, corpusFingerprint);
        for (GroundedQuery query : allQueries) {
            String queryKey = queryCheckpointKey(query);
            QueryResult checkpointed = completed.get(queryKey);
            if (checkpointed != null) {
                assertThat(checkpointed.query())
                        .as("query checkpoint key collision for %s", queryKey)
                        .isEqualTo(query);
                assertThat(checkpointed.rerankExecution())
                        .as("query checkpoint %s must contain actual reranker invocation evidence", queryKey)
                        .isNotNull();
                results.add(checkpointed);
                continue;
            }
            long candidateStarted = System.nanoTime();
            List<RankedCandidateHit> candidates = kbSearcher.searchRankedCandidateHitsByKnowledgeBaseIds(
                    List.of(kbId), query.queryText());
            long candidatePathMs = (System.nanoTime() - candidateStarted) / 1_000_000;
            List<RankedCandidateHit> boundedCandidates = candidates.stream().limit(CANDIDATE_K).toList();
            Map<String, RerankerMeterSnapshot> beforeRerank = captureRerankerMeterSnapshot();
            long finalStarted = System.nanoTime();
            List<RetrievalHit> finalHits = kbSearcher.searchByKnowledgeBaseIds(List.of(kbId), query.queryText());
            long finalPathMs = (System.nanoTime() - finalStarted) / 1_000_000;
            RerankExecutionEvidence rerankExecution = resolveRerankExecutionEvidence(
                    beforeRerank, captureRerankerMeterSnapshot());
            assertThat(rerankExecution.inputCandidateCount())
                    .as("actual reranker input must equal the candidate-k-bounded production candidate pool for %s", queryKey)
                    .isEqualTo(boundedCandidates.size());
            QueryResult result = new QueryResult(
                    query,
                    boundedCandidates,
                    finalHits,
                    candidatePathMs,
                    finalPathMs,
                    rerankExecution
            );
            results.add(result);
            if (checkpointStore != null) {
                checkpointStore.append(RUN_ID, kbId, corpusFingerprint, queryKey, result);
            }
            if (checkpointStore != null && results.size() % 25 == 0) {
                System.out.printf("[%s] Query checkpoint %d/%d at %s%n",
                        RUN_ID, results.size(), allQueries.size(), checkpointPath.getFileName());
            }
        }
        return results;
    }

    private Map<String, RerankerMeterSnapshot> captureRerankerMeterSnapshot() {
        Map<String, RerankerMeterSnapshot> snapshot = new LinkedHashMap<>();
        for (DistributionSummary summary : meterRegistry.find("chatagent.reranker.candidates")
                .tag("provider", "bge-http")
                .summaries()) {
            String outcome = summary.getId().getTag("outcome");
            if (StringUtils.hasText(outcome)) {
                snapshot.put(outcome, new RerankerMeterSnapshot(summary.count(), summary.totalAmount()));
            }
        }
        return snapshot;
    }

    static RerankExecutionEvidence resolveRerankExecutionEvidence(
            Map<String, RerankerMeterSnapshot> before,
            Map<String, RerankerMeterSnapshot> after) {
        List<RerankExecutionEvidence> observed = new ArrayList<>();
        after.forEach((outcome, current) -> {
            RerankerMeterSnapshot previous = before.getOrDefault(outcome, new RerankerMeterSnapshot(0, 0.0));
            long requestDelta = current.count() - previous.count();
            if (requestDelta == 0) {
                return;
            }
            assertThat(requestDelta)
                    .as("exactly one reranker request outcome must be recorded per production query")
                    .isEqualTo(1);
            double candidateDelta = current.totalCandidates() - previous.totalCandidates();
            int inputCandidateCount = (int) Math.round(candidateDelta);
            assertThat(candidateDelta)
                    .as("reranker candidate metric must record an integral input count")
                    .isEqualTo((double) inputCandidateCount);
            boolean fallback = !("success".equals(outcome) || "connect_retry_success".equals(outcome));
            observed.add(new RerankExecutionEvidence(inputCandidateCount, outcome, fallback));
        });
        assertThat(observed)
                .as("exactly one actual BGE reranker outcome must be observable per production query")
                .hasSize(1);
        return observed.get(0);
    }

    private String queryCheckpointKey(GroundedQuery query) {
        return firstNonBlank(
                query.sampleId(),
                firstNonBlank(
                        query.questionId(),
                        DocumentIngestionRunStateStore.sha256(
                                firstNonBlank(query.queryText(), "") + "\u0000"
                                        + firstNonBlank(query.referenceChunkId(), ""))));
    }

    /**
     * Writes the B3.2 export manifest recording receipt hash and final dataset hash.
     */
    void writeB3ExportManifest(Path receiptPath,
                               Path inventoryPath,
                               Path chunkEvidencePath,
                               Path artifactsDir) throws Exception {
        String receiptHash = manifestHash(receiptPath);
        Path datasetPath = artifactsDir.resolve(Path.of("datasets", "doc-ingestion", DATASET_ID + ".jsonl"));
        Path sourceManifestPath = artifactsDir.resolve("source-manifest.json");
        assertThat(Files.exists(datasetPath))
                .as("B3.2 export manifest requires final dataset at %s", datasetPath)
                .isTrue();
        assertThat(Files.exists(sourceManifestPath))
                .as("B3.2 export manifest requires source manifest at %s", sourceManifestPath)
                .isTrue();
        String datasetHash = manifestHash(datasetPath);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("runId", RUN_ID);
        manifest.put("phase", "B3.2");
        manifest.put("rebindReceiptHash", receiptHash);
        manifest.put("datasetHash", datasetHash);
        manifest.put("sourceManifestHash", manifestHash(sourceManifestPath));
        manifest.put("chunkInventoryHash", manifestHash(inventoryPath));
        manifest.put("chunkEvidenceHash", manifestHash(chunkEvidencePath));
        manifest.put("timestamp", LocalDateTime.now().toString());
        Path manifestPath = artifactsDir.resolve("b3-export-manifest.json");
        objectMapper.writeValue(manifestPath.toFile(), manifest);
    }

    private static List<SourceFile> discoverSecFilings(int target) throws Exception {
        List<String> ciks = List.of(
                "0000320193", "0000789019", "0001018724", "0001652044", "0001326801",
                "0001318605", "0001045810", "0000104169", "0000034088", "0000019617",
                "0001067983", "0000731766", "0000200406", "0001403161", "0000080424",
                "0001141391", "0000093410", "0000885725", "0000021344", "0000077476"
        );
        List<SourceFile> sources = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        for (String paddedCik : ciks) {
            if (sources.size() >= target) {
                break;
            }
            String submissionsUrl = "https://data.sec.gov/submissions/CIK" + paddedCik + ".json";
            JsonNode root = mapper.readTree(downloadDirectFile(submissionsUrl, 8_000_000));
            JsonNode recent = root.path("filings").path("recent");
            JsonNode forms = recent.path("form");
            JsonNode accessionNumbers = recent.path("accessionNumber");
            JsonNode primaryDocuments = recent.path("primaryDocument");
            JsonNode filingDates = recent.path("filingDate");
            for (int i = 0; i < forms.size() && sources.size() < target; i++) {
                String form = forms.get(i).asText("");
                String primaryDocument = primaryDocuments.get(i).asText("");
                if (!form.startsWith("8-K") || !(primaryDocument.endsWith(".htm") || primaryDocument.endsWith(".html"))) {
                    continue;
                }
                String accession = accessionNumbers.get(i).asText("");
                String cikNoLeadingZero = paddedCik.replaceFirst("^0+", "");
                String url = "https://www.sec.gov/Archives/edgar/data/"
                        + cikNoLeadingZero + "/" + accession.replace("-", "") + "/" + primaryDocument;
                String filename = sanitizeFilename("sec-" + cikNoLeadingZero + "-" + accession + "-" + primaryDocument);
                int index = sources.size();
                sources.add(direct(url, filename, "text/html", "sec-edgar", "SEC_HTML",
                        "Public SEC EDGAR company disclosure (" + form + ", " + filingDates.get(i).asText("") + ")",
                        splitFor(index)));
            }
            Thread.sleep(120L);
        }
        return sources;
    }

    private static List<SourceFile> pdfSources(int target) {
        List<SourceFile> sources = new ArrayList<>();
        List<String> whoUrls = List.of(
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-boys-z-0-13.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-boys-z-0-5.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-boys-p-0-13.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-boys-p-0-5.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-girls-z-0-13.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-girls-z-0-5.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-girls-p-0-13.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/sft-wfa-girls-p-0-5.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/sft-wfl-boys-z-0-2.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/sft-wfl-boys-p-0-2.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/sft-wfl-girls-z-0-2.pdf",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/sft-wfl-girls-p-0-2.pdf"
        );
        for (String url : whoUrls) {
            if (sources.size() >= target) {
                break;
            }
            int index = sources.size();
            sources.add(direct(url, filenameFromUrl(url), "application/pdf", "who-child-growth", "PDF",
                    "CC-BY-3.0-IGO (WHO Child Growth Standards)", splitFor(index)));
        }
        List<String> irsIds = List.of("p1", "p3", "p15", "p17", "p54", "p225", "p334", "p463",
                "p501", "p502", "p503", "p504", "p505", "p509", "p514", "p515");
        for (String id : irsIds) {
            if (sources.size() >= target) {
                break;
            }
            String url = "https://www.irs.gov/pub/irs-pdf/" + id + ".pdf";
            int index = sources.size();
            sources.add(direct(url, "irs-" + id + ".pdf", "application/pdf", "irs-publications", "PDF",
                    "Public domain (U.S. Internal Revenue Service)", splitFor(index)));
        }
        return sources;
    }

    private static List<SourceFile> discoverCmsOfficeSources(String extension,
                                                             String format,
                                                             String mimeType,
                                                             int target) throws Exception {
        List<SourceFile> sources = new ArrayList<>();
        List<String> pages = List.of(
                "https://www.cms.gov/medicare/prescription-drug-coverage/prescriptiondrugcovcontra/part-d-model-materials",
                "https://www.cms.gov/medicare/medicaid-coordination/about/dsnps",
                "https://www.cms.gov/medicare/coverage/summary-notice",
                "https://www.cms.gov/medicare/coverage/determination-process/local",
                "https://www.cms.gov/CCIIO/Resources/Data-Resources/QHP-Choice-Premiums.html",
                "https://www.cms.gov/marketplace/about/health-insurance-quality-initiatives/downloads",
                "https://www.cms.gov/about-cms/work-us/business-resources/contract-opportunities-0"
        );
        LinkedHashSet<String> directLinks = new LinkedHashSet<>();
        LinkedHashSet<String> zipLinks = new LinkedHashSet<>();
        for (String page : pages) {
            String html;
            try {
                html = new String(downloadDirectFile(page, 6_000_000), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                continue;
            }
            for (String link : hrefs(page, html)) {
                String lower = link.toLowerCase(Locale.ROOT);
                if (lower.endsWith(extension)) {
                    directLinks.add(link);
                } else if (lower.endsWith(".zip")) {
                    zipLinks.add(link);
                }
            }
        }
        for (String url : directLinks) {
            if (sources.size() >= target) {
                return sources;
            }
            int index = sources.size();
            sources.add(direct(url, filenameFromUrl(url), mimeType, "cms-public", format,
                    "Public CMS downloadable file", splitFor(index)));
        }
        for (String zipUrl : zipLinks) {
            if (sources.size() >= target) {
                break;
            }
            for (String entry : zipEntries(zipUrl, extension)) {
                if (sources.size() >= target) {
                    break;
                }
                int index = sources.size();
                sources.add(archive(zipUrl, entry, sanitizeFilename(filenameFromUrl(entry)), mimeType, "cms-public", format,
                        "Public CMS downloadable ZIP entry", splitFor(index)));
            }
        }
        return sources;
    }

    private static List<SourceFile> whoXlsxSources() {
        List<String> urls = List.of(
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/expanded-tables/wfa-girls-zscore-expanded-tables.xlsx?sfvrsn=f01bc813_10",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/expanded-tables/wfa-girls-percentiles-expanded-tables.xlsx?sfvrsn=54cfa5e8_9",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/expanded-tables/wfa-boys-zscore-expanded-tables.xlsx?sfvrsn=65cce121_10",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-age/expanded-tables/wfa-boys-percentiles-expanded-tables.xlsx?sfvrsn=c2f79259_11",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/length-height-for-age/expandable-tables/lhfa-girls-zscore-expanded-tables.xlsx?sfvrsn=27f1e2cb_10",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/length-height-for-age/expandable-tables/lhfa-girls-percentiles-expanded-tables.xlsx?sfvrsn=478569a5_9",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/length-height-for-age/expandable-tables/lhfa-boys-zscore-expanded-tables.xlsx?sfvrsn=7b4a3428_12",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/length-height-for-age/expandable-tables/lhfa-boys-percentiles-expanded-tables.xlsx?sfvrsn=bc36d818_9",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/expanded-tables/wfl-girls-zscore-expanded-table.xlsx",
                "https://cdn.who.int/media/docs/default-source/child-growth/child-growth-standards/indicators/weight-for-length-height/expanded-tables/wfl-boys-zscore-expanded-table.xlsx"
        );
        List<SourceFile> sources = new ArrayList<>();
        for (String url : urls) {
            int index = sources.size();
            sources.add(direct(url, filenameFromUrl(url),
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "who-child-growth", "XLSX", "CC-BY-3.0-IGO (WHO Child Growth Standards)", splitFor(index)));
        }
        return sources;
    }

    private static List<SourceFile> webMarkdownSources(int target) {
        List<SourceFile> sources = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        for (int rfc : List.of(9110, 9111, 9112, 9113, 9114, 9115, 7540, 7230, 7231, 7232, 7233, 7234, 7235,
                3986, 6455, 8446, 9000, 9001, 9002, 9204, 9457, 8259, 8941, 8288, 8289, 8290, 8890, 8615, 9116,
                9277, 9308, 9334, 9335, 9336, 9337, 9338, 9339, 9440, 9441, 9442)) {
            urls.add("https://www.rfc-editor.org/rfc/rfc" + rfc + ".html");
        }
        urls.addAll(List.of(
                "https://raw.githubusercontent.com/OAI/OpenAPI-Specification/main/README.md",
                "https://raw.githubusercontent.com/asyncapi/spec/v2.6.0/spec/asyncapi.md",
                "https://raw.githubusercontent.com/json-schema-org/json-schema-spec/main/README.md",
                "https://raw.githubusercontent.com/graphql/graphql-spec/main/README.md",
                "https://raw.githubusercontent.com/kubernetes/community/master/contributors/guide/README.md",
                "https://raw.githubusercontent.com/cncf/toc/main/README.md",
                "https://www.w3.org/TR/WCAG22/",
                "https://www.w3.org/TR/png-3/",
                "https://www.w3.org/TR/css-color-4/",
                "https://www.w3.org/TR/webgpu/",
                "https://www.w3.org/TR/webauthn-3/",
                "https://www.w3.org/TR/activitypub/"
        ));
        for (String url : urls) {
            if (sources.size() >= target) {
                break;
            }
            int index = sources.size();
            String filename = filenameFromUrl(url);
            if (!filename.contains(".")) {
                filename = sanitizeFilename(filename) + ".html";
            }
            String mime = filename.endsWith(".md") ? "text/markdown" : "text/html";
            sources.add(direct(url, filename, mime, "web-standards", "WEB_MD",
                    "Public standards or open-source documentation", splitFor(index)));
        }
        return sources;
    }

    private static List<String> hrefs(String baseUrl, String html) {
        List<String> links = new ArrayList<>();
        Matcher matcher = HREF_PATTERN.matcher(html);
        URI base = URI.create(baseUrl);
        while (matcher.find()) {
            try {
                links.add(base.resolve(matcher.group(1)).toString().replace("&amp;", "&"));
            } catch (Exception ignored) {
            }
        }
        return links;
    }

    private static List<String> zipEntries(String zipUrl, String extension) {
        try {
            byte[] zipBytes = downloadDirectFile(zipUrl, 60_000_000);
            List<String> entries = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.isDirectory() && entry.getName().toLowerCase(Locale.ROOT).endsWith(extension)) {
                        entries.add(entry.getName());
                    }
                }
            }
            entries.sort(String::compareTo);
            return entries;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static DownloadedFile downloadSource(SourceFile source, Map<String, byte[]> archiveCache) throws Exception {
        byte[] bytes;
        if (source.url().startsWith("fixture://phase05/")) {
            bytes = phase05FixtureBytes(source.filename());
        } else if (isFrozenParsedSpreadsheetReplay(source)) {
            bytes = rebuildFrozenSpreadsheet(source);
        } else if (StringUtils.hasText(source.archiveEntry())) {
            byte[] zipBytes = archiveCache.computeIfAbsent(source.url(), url -> {
                try {
                    return downloadDirectFile(url, 60_000_000);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            bytes = readZipEntry(zipBytes, source.archiveEntry());
        } else {
            bytes = downloadDirectFile(source.url(), 30_000_000);
        }
        if (bytes.length == 0) {
            throw new IOException("Downloaded file is empty: " + source.sourceUrl());
        }
        if (bytes.length > 30_000_000) {
            throw new IOException("Downloaded file exceeds 30MB upload limit: " + source.sourceUrl());
        }
        return new DownloadedFile(bytes, Instant.now().toString());
    }

    private static boolean isFrozenParsedSpreadsheetReplay(SourceFile source) {
        return FROZEN_PARSED_SPREADSHEET_REPLAYS.contains(source.url());
    }

    private static byte[] rebuildFrozenSpreadsheet(SourceFile source) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        LinkedHashSet<String> contexts = new LinkedHashSet<>();
        for (String line : Files.readAllLines(BASELINE_DATASET_PATH, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode row = mapper.readTree(line);
            if (source.sourceUrl().equals(row.path("sourceUrl").asText())) {
                contexts.add(row.path("metadata").path("referenceContent").asText());
            }
        }
        assertThat(contexts)
                .as("Frozen parsed spreadsheet replay requires every original chunk context")
                .hasSize(2);

        LinkedHashSet<String> markdownRows = new LinkedHashSet<>();
        for (String context : contexts) {
            for (String line : context.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("|") && !trimmed.matches("^\\|(?:\\s*---\\s*\\|)+$")) {
                    markdownRows.add(trimmed);
                }
            }
        }

        try (Workbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Forecast");
            int rowIndex = 0;
            for (String markdownRow : markdownRows) {
                Row row = sheet.createRow(rowIndex++);
                List<String> cells = parseMarkdownRow(markdownRow);
                for (int columnIndex = 0; columnIndex < cells.size(); columnIndex++) {
                    row.createCell(columnIndex).setCellValue(cells.get(columnIndex));
                }
            }
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private static List<String> parseMarkdownRow(String markdownRow) {
        String body = markdownRow.substring(1, markdownRow.length() - 1);
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean escaped = false;
        for (int index = 0; index < body.length(); index++) {
            char current = body.charAt(index);
            if (escaped) {
                cell.append(current);
                escaped = false;
            } else if (current == '\\') {
                escaped = true;
            } else if (current == '|') {
                cells.add(cell.toString().trim());
                cell.setLength(0);
            } else {
                cell.append(current);
            }
        }
        cells.add(cell.toString().trim());
        return cells;
    }

    private static byte[] phase05FixtureBytes(String filename) throws Exception {
        if ("phase05-representative.pdf".equals(filename)) {
            try (PDDocument document = new PDDocument();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                PDPage page = new PDPage();
                document.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(72, 720);
                    content.showText("Phase 05 PDF evidence anchor PARENT-4821 was approved on 18 July 2026.");
                    content.endText();
                }
                document.save(output);
                return output.toByteArray();
            }
        }
        if ("phase05-representative.docx".equals(filename)) {
            try (XWPFDocument document = new XWPFDocument();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                document.createParagraph().createRun().setText(
                        "Phase 05 Word evidence: control DOCX-731 is owned by the records team.");
                var table = document.createTable(2, 2);
                table.getRow(0).getCell(0).setText("Control");
                table.getRow(0).getCell(1).setText("Status");
                table.getRow(1).getCell(0).setText("DOCX-731");
                table.getRow(1).getCell(1).setText("Approved");
                document.write(output);
                return output.toByteArray();
            }
        }
        if ("phase05-representative-table.csv".equals(filename)) {
            return ("region,quarter,revenue,comment\r\n"
                    + "North,Q1,125000,\"signed contract\"\r\n"
                    + "South,Q2,131500,\"multiline evidence:\nrenewal confirmed\"\r\n")
                    .getBytes(StandardCharsets.UTF_8);
        }
        if ("phase05-representative.xlsx".equals(filename)) {
            try (Workbook workbook = new XSSFWorkbook();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                Sheet sheet = workbook.createSheet("Evidence");
                Row header = sheet.createRow(0);
                header.createCell(0).setCellValue("Control");
                header.createCell(1).setCellValue("Amount");
                Row row = sheet.createRow(1);
                row.createCell(0).setCellValue("XLSX-940");
                row.createCell(1).setCellValue(274500);
                workbook.write(output);
                return output.toByteArray();
            }
        }
        if ("phase05-representative-slides.pptx".equals(filename)) {
            try (XMLSlideShow slideshow = new XMLSlideShow();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                slideshow.createSlide().createTextBox().setText(
                        "Northstar launch review\nMilestone ALPHA-4821 completed on 18 July 2026.");
                slideshow.createSlide().createTextBox().setText(
                        "Operational follow-up\nThe validation owner is the platform evidence team.");
                slideshow.write(output);
                return output.toByteArray();
            }
        }
        if ("phase05-representative.html".equals(filename)) {
            return """
                    <!doctype html><html><body><h1>Phase 05 HTML Evidence</h1>
                    <p>Control HTML-118 requires quarterly verification by the assurance team.</p>
                    <table><tr><th>Control</th><th>Owner</th></tr><tr><td>HTML-118</td><td>Assurance</td></tr></table>
                    </body></html>
                    """.getBytes(StandardCharsets.UTF_8);
        }
        if ("phase05-representative.md".equals(filename)) {
            return """
                    # Phase 05 Markdown Evidence

                    Control MD-552 is reviewed every Friday by the platform evidence team.

                    | Control | Cadence |
                    | --- | --- |
                    | MD-552 | Weekly |
                    """.getBytes(StandardCharsets.UTF_8);
        }
        throw new IOException("Unknown PHASE-05 fixture: " + filename);
    }

    private static byte[] readZipEntry(byte[] zipBytes, String entryName) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory() && entry.getName().equals(entryName)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    zis.transferTo(out);
                    return out.toByteArray();
                }
            }
        }
        throw new IOException("ZIP entry not found: " + entryName);
    }

    private static byte[] downloadDirectFile(String url, int maxBytes) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(90))
                .header("User-Agent", userAgent())
                .GET();
        HttpResponse<byte[]> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException("Download failed: " + url + " HTTP " + response.statusCode());
        }
        byte[] body = response.body();
        if (body.length > maxBytes) {
            throw new IOException("Download exceeded max bytes: " + url + " size=" + body.length);
        }
        return body;
    }

    private MineruTrace mineruTrace(SourceFile source, List<KnowledgeChunkDTO> chunks) {
        boolean enabled = "PDF".equals(source.format());
        int pageChunkCount = 0;
        String engineId = null;
        LinkedHashSet<String> evidence = new LinkedHashSet<>();
        List<Map<String, Object>> chunkMetadata = new ArrayList<>(chunks.size());
        for (KnowledgeChunkDTO chunk : chunks) {
            Map<String, Object> metadata = parseMetadata(chunk.getMetadata());
            chunkMetadata.add(metadata);
            if (metadata.isEmpty()) {
                continue;
            }
            Object contentOrigin = metadata.get("contentOrigin");
            Object vdpStatus = metadata.get("vdpStatus");
            Object metadataEngine = metadata.get("engineId");
            Object pageState = metadata.get("pageState");
            Object pageLlmFallback = metadata.get("pageLlmFallback");
            if (metadataEngine != null) {
                engineId = metadataEngine.toString();
                evidence.add("engineId");
            }
            if (vdpStatus != null) {
                evidence.add("vdpStatus");
            }
            if (contentOrigin != null) {
                evidence.add("contentOrigin");
            }
            if (pageState != null) {
                evidence.add("pageState");
            }
            if (pageLlmFallback != null) {
                evidence.add("pageLlmFallback");
            }
            if (metadata.get("pageLlmFallbackCount") != null) {
                evidence.add("pageLlmFallbackCount");
            }
            boolean visual = "VDP_TRANSCRIBED".equals(contentOrigin)
                    || vdpStatus != null
                    || "mineru".equalsIgnoreCase(String.valueOf(metadataEngine));
            if (visual) {
                pageChunkCount++;
            }
        }
        PdfFallbackAggregate fallbackAggregate = pdfFallbackAggregate(enabled, chunkMetadata);
        return new MineruTrace(
                enabled,
                pageChunkCount > 0,
                engineId,
                pageChunkCount,
                List.copyOf(evidence),
                fallbackAggregate.count(),
                fallbackAggregate.valid(),
                fallbackAggregate.error());
    }

    static PdfFallbackAggregate pdfFallbackAggregate(boolean pdf,
                                                      List<Map<String, Object>> chunkMetadata) {
        if (!pdf) {
            return new PdfFallbackAggregate(null, true, null);
        }
        if (chunkMetadata == null || chunkMetadata.isEmpty()) {
            return new PdfFallbackAggregate(null, false, "PDF has no persisted Child metadata");
        }
        Integer expected = null;
        for (Map<String, Object> metadata : chunkMetadata) {
            Integer count = nonNegativeInteger(metadata == null ? null : metadata.get("pageLlmFallbackCount"));
            if (count == null) {
                return new PdfFallbackAggregate(null, false,
                        "pageLlmFallbackCount is missing or malformed on a persisted PDF Child");
            }
            if (expected != null && !expected.equals(count)) {
                return new PdfFallbackAggregate(null, false,
                        "pageLlmFallbackCount conflicts across persisted PDF Children");
            }
            expected = count;
        }
        return new PdfFallbackAggregate(expected, true, null);
    }

    private static Integer nonNegativeInteger(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        long parsed = number.longValue();
        if (parsed < 0 || parsed > Integer.MAX_VALUE || number.doubleValue() != (double) parsed) {
            return null;
        }
        return (int) parsed;
    }

    static PdfVlmGate pdfVlmGate(MineruTrace trace) {
        if (!trace.enabled()) {
            return PdfVlmGate.ACCEPT;
        }
        if (!trace.selected() || !trace.fallbackEvidenceValid() || trace.pageLlmFallbackCount() == null) {
            return PdfVlmGate.INVALID_EVIDENCE;
        }
        return trace.pageLlmFallbackCount() == 0
                ? PdfVlmGate.ACCEPT
                : PdfVlmGate.VLM_TRIGGERED;
    }

    private Map<String, Object> parseMetadata(String metadata) {
        if (!StringUtils.hasText(metadata)) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(metadata, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    static void assertAcceptedSourceCoverage(Map<String, Integer> successByFormat,
                                             Map<String, Integer> targets,
                                             List<DocumentFailure> failures) {
        assertThat(failures)
                .as("Accepted-size run must not proceed to query gates with an unresolved source failure")
                .isEmpty();
        for (Map.Entry<String, Integer> target : targets.entrySet()) {
            assertThat(successByFormat.getOrDefault(target.getKey(), 0))
                    .as("Accepted-size run needs %d successful %s documents; failures=%s",
                            target.getValue(), target.getKey(), failures.stream().limit(5).map(DocumentFailure::error).toList())
                    .isGreaterThanOrEqualTo(target.getValue());
        }
        int selectedTargetCount = targets.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(successByFormat.values().stream().mapToInt(Integer::intValue).sum())
                .as("Accepted-size run must satisfy the selected-format source total")
                .isGreaterThanOrEqualTo(selectedTargetCount);
    }

    private void assertAcceptedMineruCoverage(List<IngestedDocument> ingestedDocs) {
        long pdfCount = ingestedDocs.stream()
                .filter(doc -> "PDF".equals(doc.source().format()))
                .count();
        long mineruSelected = ingestedDocs.stream()
                .filter(doc -> "PDF".equals(doc.source().format()) && doc.mineru().selected())
                .count();
        assertThat(pdfCount).as("Accepted-size run should include PDF documents").isGreaterThan(0);
        assertThat(mineruSelected)
                .as("Accepted-size PDF coverage must prove full-document MinerU output on at least one real PDF")
                .isGreaterThan(0);
        assertThat(ingestedDocs.stream()
                .filter(doc -> "PDF".equals(doc.source().format()))
                .map(IngestedDocument::mineru)
                .toList())
                .as("Every accepted PDF revision must carry consistent persisted zero-trigger evidence")
                .allSatisfy(trace -> {
                    assertThat(trace.fallbackEvidenceValid()).isTrue();
                    assertThat(trace.pageLlmFallbackCount()).isZero();
                    assertThat(pdfVlmGate(trace)).isEqualTo(PdfVlmGate.ACCEPT);
                });
    }

    static void assertB3EvidenceExportGate(List<IngestedDocument> ingestedDocs) {
        List<IngestedDocument> htmlBacked = ingestedDocs.stream()
                .filter(doc -> {
                    String filename = doc.source().filename().toLowerCase(Locale.ROOT);
                    return filename.endsWith(".html") || filename.endsWith(".htm");
                })
                .toList();
        assertThat(htmlBacked)
                .as("B3.2 evidence-export gate must include HTML-backed documents")
                .isNotEmpty();
        assertThat(htmlBacked)
                .as("B3.2 HTML-backed documents must route through HtmlDocumentParser and "
                        + "StructureAwareMarkdownChunker and produce at least one chunk")
                .allSatisfy(doc -> {
                    assertThat(parserForSource(doc.source())).isEqualTo("HtmlDocumentParser");
                    Map<String, Object> chunkerMetadata = new LinkedHashMap<>();
                    addChunkerMetadata(chunkerMetadata, doc.source(), doc.source().format());
                    assertThat(chunkerMetadata.get("chunker")).isEqualTo("StructureAwareMarkdownChunker");
                    assertThat(doc.chunks()).isNotEmpty();
                });
    }

    private void assertAcceptedQueryCoverage(List<GroundedQuery> queries, Set<String> evaluatedFormats) {
        assertThat(queries).as("Accepted-size B3.3 must produce selected-format grounded recall rows")
                .hasSizeGreaterThanOrEqualTo(evaluatedFormats.size() * 50);
        assertThat(queries).allSatisfy(query -> {
            assertThat(query.format()).isIn(evaluatedFormats);
            assertThat(query.generationMethod())
                    .isIn("llm-generated-llm-reviewed-v1", "codex-manual-assisted-llm-reviewed-v1");
            assertThat(query.auditStatus()).isEqualTo("llm-reviewed");
            assertThat(query.llmProvenance()).isNotNull();
            assertThat(query.llmProvenance().reviewerModel()).isNotBlank();
            assertThat(query.llmProvenance().reviewerTool()).isNotBlank();
            assertThat(query.llmProvenance().reviewerPromptVersion()).isNotBlank();
            assertThat(query.sourceSha256()).isNotBlank();
        });
        Map<String, Long> perFormat = queries.stream()
                .collect(Collectors.groupingBy(GroundedQuery::format, Collectors.counting()));
        assertThat(perFormat.keySet()).containsExactlyInAnyOrderElementsOf(evaluatedFormats);
        for (String format : evaluatedFormats) {
            assertThat(perFormat.getOrDefault(format, 0L))
                    .as("Accepted-size 10a must produce at least 50 queries for format %s", format)
                    .isGreaterThanOrEqualTo(50L);
        }
        Map<String, Map<String, Long>> splitsByFormat = queries.stream()
                .collect(Collectors.groupingBy(
                        GroundedQuery::format,
                        Collectors.groupingBy(GroundedQuery::split, Collectors.counting())
                ));
        for (String format : evaluatedFormats) {
            Map<String, Long> counts = splitsByFormat.getOrDefault(format, Map.of());
            assertThat(counts.getOrDefault("calibration", 0L))
                    .as("%s needs at least 20 calibration questions", format).isGreaterThanOrEqualTo(20L);
            assertThat(counts.getOrDefault("development", 0L))
                    .as("%s needs at least 10 development questions", format).isGreaterThanOrEqualTo(10L);
            assertThat(counts.getOrDefault("holdout", 0L))
                    .as("%s needs at least 10 holdout questions", format).isGreaterThanOrEqualTo(10L);
        }
    }

    private boolean targetsSatisfied(Map<String, Integer> successByFormat, Map<String, Integer> targets) {
        return targets.entrySet().stream()
                .allMatch(entry -> successByFormat.getOrDefault(entry.getKey(), 0) >= entry.getValue());
    }

    private Map<String, Integer> smokeTargets() {
        return SMOKE_CATALOG.stream()
                .collect(Collectors.toMap(SourceFile::format, ignored -> 1, Integer::sum, LinkedHashMap::new));
    }

    private static boolean acceptedSizeRun() {
        return Boolean.parseBoolean(System.getProperty("chatagent.eval.docIngestion.acceptedSize", "false"));
    }

    private static boolean b3BaselineReplayRun() {
        return Boolean.parseBoolean(System.getProperty("chatagent.eval.docIngestion.b3BaselineReplay", "false"));
    }

    private static String resolveRunId() {
        String configured = System.getProperty("chatagent.eval.docIngestion.runId");
        return normalizeRunId(configured);
    }

    static String normalizeRunId(String configured) {
        String runId = StringUtils.hasText(configured)
                ? configured.trim()
                : UUID.randomUUID().toString().substring(0, 8);
        if (!runId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException(
                    "chatagent.eval.docIngestion.runId must match [A-Za-z0-9._-]{1,64}");
        }
        return runId;
    }

    private Path artifactsDirForRun() {
        return outputRoot().resolve(
                (acceptedSizeRun() ? "doc-ingestion-full-" : "doc-ingestion-smoke-") + RUN_ID);
    }

    private String evalKnowledgeBaseName() {
        return "Eval Doc-Ingestion " + RUN_ID;
    }

    private LoginUser evalLoginUser() {
        return LoginUser.builder()
                .userId(evalUserId())
                .username("phase10a-eval")
                .role("admin")
                .status("ACTIVE")
                .build();
    }

    private void trackKnowledgeBaseResources(String knowledgeBaseId) {
        if (!evalKbIds.contains(knowledgeBaseId)) {
            evalKbIds.add(knowledgeBaseId);
        }
        for (KnowledgeDocumentDTO document : knowledgeDocumentRepository.findByKnowledgeBaseId(knowledgeBaseId)) {
            trackDocumentResource(document);
        }
    }

    private void trackDocumentResource(KnowledgeDocumentDTO document) {
        if (!evalDocIds.contains(document.getId())) {
            evalDocIds.add(document.getId());
        }
        if (StringUtils.hasText(document.getStoragePath())
                && !evalStoragePaths.contains(document.getStoragePath())) {
            evalStoragePaths.add(document.getStoragePath());
        }
    }

    private static Path outputRoot() {
        String configured = System.getProperty("chatagent.eval.docIngestion.outputRoot");
        if (StringUtils.hasText(configured)) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return Path.of("..", "artifacts", "eval", "phase10a").toAbsolutePath().normalize();
    }

    private String evalUserId() {
        if (evalUserId == null) {
            List<UserDTO> users = userRepository.findPage(null, "ACTIVE", 1, 0);
            assertThat(users).as("Need at least one active t_user row for eval knowledge-base FK").isNotEmpty();
            evalUserId = users.get(0).getId();
        }
        return evalUserId;
    }

    private static SourceFile direct(String url,
                                     String filename,
                                     String mimeType,
                                     String sourceGroup,
                                     String format,
                                     String license,
                                     String split) {
        return new SourceFile(url, null, filename, mimeType, sourceGroup, format, license, split, null);
    }

    private static SourceFile fixture(String filename, String mimeType, String format) {
        return new SourceFile(
                "fixture://phase05/" + filename,
                null,
                filename,
                mimeType,
                "phase05-representative",
                format,
                "Repository-generated deterministic test fixture",
                "holdout",
                null);
    }

    private static SourceFile archive(String archiveUrl,
                                       String archiveEntry,
                                       String filename,
                                       String mimeType,
                                       String sourceGroup,
                                       String format,
                                       String license,
                                       String split) {
        return new SourceFile(archiveUrl, archiveEntry, filename, mimeType, sourceGroup, format, license, split, null);
    }

    private static String splitFor(int index) {
        int mod = Math.floorMod(index, 4);
        return switch (mod) {
            case 0, 1 -> "calibration";
            case 2 -> "development";
            default -> "holdout";
        };
    }

    private static String filenameFromUrl(String url) {
        String path;
        try {
            path = URI.create(url).getPath();
        } catch (IllegalArgumentException e) {
            path = url;
        }
        String filename = path == null || path.isBlank() ? "document" : path.substring(path.lastIndexOf('/') + 1);
        filename = filename.substring(filename.lastIndexOf('\\') + 1);
        return sanitizeFilename(StringUtils.hasText(filename) ? filename : "document");
    }

    private static String sanitizeFilename(String filename) {
        String cleaned = filename.replaceAll("[^A-Za-z0-9._-]", "-");
        return cleaned.length() > 120 ? cleaned.substring(cleaned.length() - 120) : cleaned;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(data));
    }

    private static String manifestHash(byte[] data) throws Exception {
        return "sha256:" + sha256Hex(data);
    }

    private static String manifestHash(Path path) throws Exception {
        return manifestHash(Files.readAllBytes(path));
    }

    private static String manifestHashOrThrow(byte[] data) {
        try {
            return manifestHash(data);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to compute required SHA-256 audit hash", e);
        }
    }

    private static String manifestHash(Set<String> items) {
        String joined = String.join(",", items.stream().sorted().toList());
        return manifestHashOrThrow(joined.getBytes(StandardCharsets.UTF_8));
    }

    static boolean probeAll() {
        return probePostgres()
                && probeRedis()
                && probeRabbit()
                && probeOllama()
                && probeMilvus()
                && probeMinerU()
                && probeZaiCodingCredential();
    }

    private static boolean probeZaiCodingCredential() {
        return StringUtils.hasText(System.getenv(ACCEPTED_API_KEY_ENV));
    }

    private static boolean probeOllama() {
        try {
            String baseUrl = configValue("chatagent.eval.ollamaBaseUrl", "CHATAGENT_RAG_EMBEDDING_BASE_URL", "http://127.0.0.1:11434");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/tags"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean probeMinerU() {
        try {
            String baseUrl = configValue("chatagent.eval.mineruBaseUrl", "CHATAGENT_RAG_VDP_MINERU_BASE_URL", "http://127.0.0.1:8000");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/health"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean probeMilvus() {
        String host = configValue("chatagent.eval.milvusHost", "CHATAGENT_MILVUS_HOST", "localhost");
        int port = Integer.parseInt(configValue("chatagent.eval.milvusPort", "CHATAGENT_MILVUS_PORT", "19530"));
        return tcpProbe(host, port);
    }

    private static boolean probeRabbit() {
        String host = configValue("chatagent.eval.rabbitHost", "SPRING_RABBITMQ_HOST", "localhost");
        int port = Integer.parseInt(configValue("chatagent.eval.rabbitPort", "SPRING_RABBITMQ_PORT", "5672"));
        return tcpProbe(host, port);
    }

    private static boolean probeRedis() {
        String host = configValue("chatagent.eval.redisHost", "SPRING_DATA_REDIS_HOST", "localhost");
        int port = Integer.parseInt(configValue("chatagent.eval.redisPort", "SPRING_DATA_REDIS_PORT", "6379"));
        return tcpProbe(host, port);
    }

    private static boolean probePostgres() {
        String dbUrl = configValue("chatagent.eval.dbUrl", "CHATAGENT_DB_URL", "jdbc:postgresql://localhost:5432/chatagent");
        String host = "localhost";
        int port = 5432;
        try {
            int hostStart = dbUrl.indexOf("//") + 2;
            int hostEnd = dbUrl.indexOf(":", hostStart);
            int portEnd = dbUrl.indexOf("/", hostEnd);
            host = dbUrl.substring(hostStart, hostEnd > hostStart ? hostEnd : dbUrl.length());
            if (hostEnd > hostStart && portEnd > hostEnd) {
                port = Integer.parseInt(dbUrl.substring(hostEnd + 1, portEnd));
            }
        } catch (Exception ignored) {
        }
        return tcpProbe(host, port);
    }

    private static boolean tcpProbe(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String configValue(String propertyName, String envName, String defaultValue) {
        String propertyValue = System.getProperty(propertyName);
        if (StringUtils.hasText(propertyValue)) {
            return propertyValue;
        }
        String envValue = System.getenv(envName);
        if (StringUtils.hasText(envValue)) {
            return envValue;
        }
        return defaultValue;
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return StringUtils.hasText(preferred) ? preferred : fallback;
    }

    private static String userAgent() {
        return configValue("chatagent.eval.secUserAgent", "CHATAGENT_EVAL_SEC_USER_AGENT", "ChatAgentEval/1.0 contact@example.invalid");
    }

    private static String parserForSource(SourceFile source) {
        String filename = source.filename().toLowerCase(Locale.ROOT);
        if (filename.endsWith(".pdf")) {
            return "PdfDocumentParser";
        }
        if (filename.endsWith(".docx")) {
            return "WordDocumentParser";
        }
        if (filename.endsWith(".xlsx") || filename.endsWith(".xls")) {
            return "SpreadsheetDocumentParser";
        }
        if (filename.endsWith(".pptx")) {
            return "PowerPointDocumentParser";
        }
        if (filename.endsWith(".csv")) {
            return "CsvDocumentParser";
        }
        if (filename.endsWith(".html") || filename.endsWith(".htm")) {
            return "HtmlDocumentParser";
        }
        if (filename.endsWith(".md") || filename.endsWith(".markdown")) {
            return "MarkdownDocumentParser";
        }
        return "TikaDocumentParser";
    }

    private static String parserForFormat(String format) {
        return switch (format) {
            case "PDF" -> "PdfDocumentParser";
            case "DOCX" -> "WordDocumentParser";
            case "XLSX" -> "SpreadsheetDocumentParser";
            case "SEC_HTML" -> "HtmlDocumentParser";
            default -> "TikaDocumentParser";
        };
    }

    private static void addChunkerMetadata(Map<String, Object> metadata, SourceFile source, String format) {
        String filename = source == null ? "" : source.filename().toLowerCase(Locale.ROOT);
        if (filename.endsWith(".md") || filename.endsWith(".markdown")) {
            metadata.put("chunker", "StructureAwareMarkdownChunker");
            metadata.put("chunkerTargetChars", 1400);
            metadata.put("chunkerOverlapChars", 0);
            return;
        }
        if (filename.endsWith(".html") || filename.endsWith(".htm")) {
            metadata.put("chunker", "StructureAwareMarkdownChunker");
            metadata.put("chunkerTargetChars", 1400);
            metadata.put("chunkerOverlapChars", 0);
            return;
        }
        if ("PDF".equals(format)) {
            metadata.put("chunker", "SegmentAwareChunkerRouter");
            metadata.put("chunkerTargetChars", 1200);
            metadata.put("chunkerOverlapChars", 0);
            return;
        }
        if ("XLSX".equals(format)) {
            metadata.put("chunker", "TableAwareChunker");
            metadata.put("chunkerMaxRowsPerChunk", 50);
            metadata.put("chunkerOverlapRows", 2);
            return;
        }
        metadata.put("chunker", "PlainTextChunker");
        metadata.put("chunkerTargetChars", 1200);
        metadata.put("chunkerOverlapChars", 150);
    }

    record SourceFile(String url,
                      String archiveEntry,
                      String filename,
                      String mimeType,
                      String sourceGroup,
                      String format,
                      String license,
                      String split,
                      String expectedSha256) {
        String sourceUrl() {
            return StringUtils.hasText(archiveEntry) ? url + "#" + archiveEntry : url;
        }

        SourceFile withExpectedSha256(String sha256) {
            return new SourceFile(url, archiveEntry, filename, mimeType, sourceGroup, format, license, split, sha256);
        }
    }

    record DownloadedFile(byte[] bytes, String downloadedAt) {
    }

    record IngestedDocument(SourceFile source,
                            String docId,
                            String sha256,
                            int sizeBytes,
                            String downloadedAt,
                            List<KnowledgeChunkDTO> chunks,
                            MqTrace mqTrace,
                            MineruTrace mineru,
                            MilvusProbe milvusProbe) {
        IngestedDocument(SourceFile source,
                         String docId,
                         String sha256,
                         int sizeBytes,
                         String downloadedAt,
                         List<KnowledgeChunkDTO> chunks,
                         MqTrace mqTrace,
                         MineruTrace mineru,
                         boolean milvusEvidence) {
            this(source, docId, sha256, sizeBytes, downloadedAt, chunks, mqTrace, mineru,
                    new MilvusProbe(milvusEvidence, milvusEvidence));
        }

        boolean milvusEvidence() {
            return milvusProbe.complete();
        }
    }

    record MilvusProbe(boolean denseFound, boolean bm25Found) {
        boolean complete() {
            return denseFound && bm25Found;
        }
    }

    record DocumentFailure(SourceFile source, String error) {
    }

    record MqTrace(String eventId,
                   String idempotencyKey,
                   String outboxStatus,
                   boolean consumerCompleted,
                   String parseStatus,
                   LocalDateTime createdAt) {
    }

    record MineruTrace(boolean enabled,
                       boolean selected,
                       String engineId,
                       int pageChunkCount,
                       List<String> evidenceFields,
                       Integer pageLlmFallbackCount,
                       boolean fallbackEvidenceValid,
                       String fallbackEvidenceError) {
        MineruTrace(boolean enabled,
                    boolean selected,
                    String engineId,
                    int pageChunkCount,
                    List<String> evidenceFields) {
            this(enabled, selected, engineId, pageChunkCount, evidenceFields,
                    null, !enabled, enabled ? "PDF fallback aggregate was not supplied" : null);
        }
    }

    record PdfFallbackAggregate(Integer count, boolean valid, String error) {
    }

    enum PdfVlmGate {
        ACCEPT,
        VLM_TRIGGERED,
        INVALID_EVIDENCE
    }

    record SourceAttempt(IngestedDocument document, String ingestionRevision) {
    }

    record EvaluatedSource<T>(T value, PdfVlmGate gate) {
    }

    @FunctionalInterface
    interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    interface CheckedConsumer<T> {
        void accept(T value) throws Exception;
    }

    @FunctionalInterface
    interface CheckedBiConsumer<T, U> {
        void accept(T first, U second) throws Exception;
    }

    record GroundedQuery(String queryText,
                         String referenceChunkId,
                         String referenceDocId,
                         String referenceDocFilename,
                         String format,
                         String referenceContent,
                         String generationMethod,
                         String auditStatus,
                         LlmProvenance llmProvenance,
                         String split,
                         String sourceHint,
                         String questionId,
                         String questionSetVersion,
                         String referenceAnswer,
                         String sampleId,
                         String sourceGroupId,
                         String fileId,
                         String sourceUrl,
                         String sourceSha256,
                         String sourceGroup,
                         String license) {
    }

    record BaselineDatasetRow(String sampleId,
                              String sourceGroupId,
                              String split,
                              String fileId,
                              String fileFormat,
                              String sourceUrl,
                              String userInput,
                              String sourceSha256,
                              String referenceDocFilename,
                              String sourceGroup,
                              String license,
                              String generationMethod,
                              String oldReferenceChunkId,
                              int referenceContextCount,
                              String referenceContent,
                              String referenceAnswer) {
        ReferenceRebinder.RebindInput toRebindInput() {
            return new ReferenceRebinder.RebindInput(
                    sampleId,
                    sourceUrl,
                    sourceSha256,
                    referenceDocFilename,
                    fileFormat,
                    split,
                    oldReferenceChunkId,
                    referenceContent);
        }
    }

    record ManualQuestionSet(String version, List<ManualQuestion> questions) {
    }

    record ManualQuestion(String id,
                          String evidenceId,
                          String filename,
                          String sourceSha256,
                          String format,
                          String split,
                          Integer chunkIndex,
                          String referenceChunkId,
                          String question,
                          String referenceNeedle,
                          String referenceAnswer,
                          String generationMethod,
                          String auditStatus,
                          LlmProvenance llmProvenance) {
    }

    record LlmProvenance(String generatorModel,
                         String generatorTool,
                         String reviewerModel,
                         String reviewerTool,
                         String reviewerPromptVersion) {
    }

    record AcceptedQuestionRuntime(ManualQuestionSet questionSet,
                                   AcceptedQuestionSetContract.ValidatedQuestionSet validation,
                                   String baseLocation,
                                   String manifestLocation,
                                   String overlayLocation) {
    }

    record RerankerMeterSnapshot(long count, double totalCandidates) {
    }

    record RerankExecutionEvidence(int inputCandidateCount, String outcome, boolean fallback) {
    }

    record QueryResult(GroundedQuery query,
                       List<RankedCandidateHit> candidates,
                       List<RetrievalHit> finalHits,
                       long candidatePathMs,
                       long finalPathMs,
                       RerankExecutionEvidence rerankExecution) {
        QueryResult(GroundedQuery query,
                    List<RankedCandidateHit> candidates,
                    List<RetrievalHit> finalHits,
                    long candidatePathMs,
                    long finalPathMs) {
            this(query, candidates, finalHits, candidatePathMs, finalPathMs, null);
        }
    }

    record CandidateMatch(int candidateRank, MilvusSearchHit hit) {
    }
}
