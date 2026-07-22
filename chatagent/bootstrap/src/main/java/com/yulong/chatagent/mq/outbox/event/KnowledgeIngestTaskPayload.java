package com.yulong.chatagent.mq.outbox.event;

/**
 * knowledge.ingest.task 的业务 payload。
 *
 * <p>按 ADR 0009 / RAG-DEC-023，payload 只携带引用信息——
 * knowledgeBaseId + documentId + ingestionRevision。不携带文件字节、正文、Parent/Child
 * 或 embedding，保持消息小且可重放。</p>
 *
 * <p>消费端按 revision 判断任务是否过期：文档当前 revision 与 payload revision 不一致时，
 * 任务 ACK + SKIP，不重试、不进 DLQ。清旧权威统一归 ingestion state owner，transport 层
 * 不再删除 chunk/index（RAG-DEC-021 / RAG-AC-025）。</p>
 */
public record KnowledgeIngestTaskPayload(
        String knowledgeBaseId,
        String documentId,
        String ingestionRevision
) {
}
