package com.yulong.chatagent.mq.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.mq.lock.DistributedLockManager;
import com.yulong.chatagent.mq.lock.LockWatchdog;
import com.yulong.chatagent.mq.outbox.event.KnowledgeIngestTaskPayload;
import com.yulong.chatagent.mq.support.MqMessageIdentity;
import com.yulong.chatagent.mq.support.RabbitMqMessagePublisher;
import com.yulong.chatagent.rag.ingestion.KnowledgeDocumentIngestionService;
import com.yulong.chatagent.rag.ingestion.RetryableKnowledgeDocumentIngestionException;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;

/**
 * 知识库 ingestion MQ 消费者。
 *
 * 它和 agent.run 走同一个 AbstractRetryingMqConsumer 模板，
 * 但业务动作不同：消费到文档入库任务后，执行解析、切块、向量化、写 Milvus。
 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "chatagent.mq", name = "enabled", havingValue = "true")
public class KnowledgeIngestTaskListener extends AbstractRetryingMqConsumer<KnowledgeIngestTaskPayload> {

    private final ObjectMapper objectMapper;
    private final ChatAgentMqProperties properties;
    private final KnowledgeDocumentRepository knowledgeDocumentRepository;
    private final KnowledgeDocumentIngestionService knowledgeDocumentIngestionService;

    public KnowledgeIngestTaskListener(ObjectMapper objectMapper,
                                       ChatAgentMqProperties properties,
                                       RabbitMqMessagePublisher rabbitMqMessagePublisher,
                                       DistributedLockManager distributedLockManager,
                                       LockWatchdog lockWatchdog,
                                       KnowledgeDocumentRepository knowledgeDocumentRepository,
                                       KnowledgeDocumentIngestionService knowledgeDocumentIngestionService) {
        super(properties, rabbitMqMessagePublisher, distributedLockManager, lockWatchdog);
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.knowledgeDocumentRepository = knowledgeDocumentRepository;
        this.knowledgeDocumentIngestionService = knowledgeDocumentIngestionService;
    }

    @RabbitListener(
            queues = "${chatagent.mq.queues.knowledge-ingest-task:knowledge.ingest.task}",
            containerFactory = "knowledgeIngestListenerContainerFactory"
    )
    public void handle(Message message, Channel channel) throws IOException {
        // 具体 ack/retry/DLQ/幂等锁逻辑全部交给父类模板。
        consume(message, channel);
    }

    @Override
    protected String retryExchange() {
        return properties.getExchanges().getRetryDirect();
    }

    @Override
    protected String retryRoutingKey() {
        return properties.getRoutingKeys().getRetryIngest();
    }

    @Override
    protected int maxRetryCount() {
        // ingestion 失败通常和外部模型/向量库/临时 IO 有关，最多显式重试 3 次。
        return 3;
    }

    @Override
    protected boolean isRetryable(Exception exception) {
        // 只有明确标记为可重试的 ingestion 异常才进 retry queue；
        // 参数错误、文档不存在、绑定关系错误都属于终局失败。
        return exception instanceof RetryableKnowledgeDocumentIngestionException;
    }

    @Override
    protected KnowledgeIngestTaskPayload deserializePayload(Message message) throws Exception {
        return objectMapper.readValue(message.getBody(), KnowledgeIngestTaskPayload.class);
    }

    @Override
    protected void processTask(KnowledgeIngestTaskPayload payload, MqMessageIdentity identity) {
        if (payload == null
                || !StringUtils.hasText(payload.knowledgeBaseId())
                || !StringUtils.hasText(payload.documentId())
                || !StringUtils.hasText(payload.ingestionRevision())) {
            throw new IllegalArgumentException("Invalid knowledge ingest payload");
        }
        // PHASE-01 (RAG-DEC-025 / RAG-AC-024): a stale-revision, missing or deleted task is
        // ACK + SKIP — return without invoking ingestion. The newer revision or the delete
        // is the authoritative state; replaying an old task must not overwrite it.
        KnowledgeDocumentDTO knowledgeDocument = knowledgeDocumentRepository.findById(payload.documentId());
        if (knowledgeDocument == null) {
            log.info("Knowledge ingest task skipped (document missing): eventId={}, documentId={}",
                    identity.eventId(), payload.documentId());
            return;
        }
        if (Boolean.TRUE.equals(knowledgeDocument.getDeleted())) {
            log.info("Knowledge ingest task skipped (document deleted): eventId={}, documentId={}",
                    identity.eventId(), payload.documentId());
            return;
        }
        if (!payload.knowledgeBaseId().equals(knowledgeDocument.getKnowledgeBaseId())) {
            throw new IllegalArgumentException(
                    "Knowledge document does not belong to payload knowledge base: " + payload.documentId());
        }
        if (!payload.ingestionRevision().equals(knowledgeDocument.getIngestionRevision())) {
            log.info("Knowledge ingest task skipped (stale revision): eventId={}, documentId={}, payloadRevision={}, currentRevision={}",
                    identity.eventId(), payload.documentId(), payload.ingestionRevision(), knowledgeDocument.getIngestionRevision());
            return;
        }
        // PHASE-01: cleanup is owned by the ingestion state owner under a revision-scoped
        // replace; the transport layer no longer deletes chunks/index before ingestion.
        knowledgeDocumentIngestionService.ingestSync(payload.knowledgeBaseId(), knowledgeDocument);
        log.info("Knowledge ingest task processed: eventId={}, documentId={}, revision={}",
                identity.eventId(), payload.documentId(), payload.ingestionRevision());
    }
}
