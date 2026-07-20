package com.yulong.chatagent.rag.retrieve;

import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression coverage for the parent-aware retrieval finalizer (plan §13.8, RAG-AC-015/016).
 *
 * <p>The finalizer must retain exactly one Child per Parent (the highest-ranked), count unique
 * Parents in TopK rather than Children, never sum sibling scores, and keep knowledge and
 * session sources from collapsing into the same Parent group.</p>
 */
class ParentAwareRetrievalFinalizerTest {

    private final ParentAwareRetrievalFinalizer finalizer = new ParentAwareRetrievalFinalizer();

    private MilvusSearchHit hit(String chunkId, String parentId, double score) {
        return MilvusSearchHit.builder()
                .chunkId(chunkId)
                .sourceId("kb-1")
                .documentId("doc-1")
                .parentId(parentId)
                .score(score)
                .scoreType("reranker")
                .build();
    }

    @Test
    void shouldKeepBestChildPerParentInRerankOrder() {
        // rerank 已排序：P1 的两个 Child 中 child-1 更靠前。
        List<MilvusSearchHit> reranked = List.of(
                hit("child-1", "P1", 0.95),
                hit("child-2", "P1", 0.80),
                hit("child-3", "P2", 0.70)
        );

        List<MilvusSearchHit> finalized = finalizer.finalizeByParent(
                reranked, RagSourceType.KNOWLEDGE_BASE, 5);

        assertThat(finalized).extracting(MilvusSearchHit::chunkId)
                .containsExactly("child-1", "child-3");
    }

    @Test
    void shouldCountUniqueParentsInTopKNotChildren() {
        // topK=1 应只保留 1 个 Parent，即使该 Parent 有多个 Child。
        List<MilvusSearchHit> reranked = List.of(
                hit("child-1", "P1", 0.95),
                hit("child-2", "P1", 0.90),
                hit("child-3", "P2", 0.80)
        );

        List<MilvusSearchHit> finalized = finalizer.finalizeByParent(
                reranked, RagSourceType.KNOWLEDGE_BASE, 1);

        assertThat(finalized).hasSize(1);
        assertThat(finalized.get(0).parentId()).isEqualTo("P1");
    }

    @Test
    void shouldNotSumSiblingScores() {
        // 即便 P2 有更多 Child 累积潜力，TopK 仍按 rerank 顺序选第一个出现的 Parent。
        List<MilvusSearchHit> reranked = List.of(
                hit("child-1", "P1", 0.95),
                hit("child-a", "P2", 0.94),
                hit("child-b", "P2", 0.93),
                hit("child-c", "P2", 0.92)
        );

        List<MilvusSearchHit> finalized = finalizer.finalizeByParent(
                reranked, RagSourceType.KNOWLEDGE_BASE, 2);

        // 2 个 unique Parent：P1 和 P2，各保留最佳 Child。
        assertThat(finalized).extracting(MilvusSearchHit::parentId)
                .containsExactly("P1", "P2");
        assertThat(finalized).extracting(MilvusSearchHit::chunkId)
                .containsExactly("child-1", "child-a");
    }

    @Test
    void shouldNamespaceKnowledgeAndSessionParentsSeparately() {
        // 同名 parentId 在知识库和会话两个来源下不能合并为同一 Parent。
        List<MilvusSearchHit> knowledgeAndSession = List.of(
                hit("kb-child", "shared-parent", 0.95),
                hit("session-child", "shared-parent", 0.90)
        );

        List<MilvusSearchHit> finalized = finalizer.finalizeByParent(
                knowledgeAndSession,
                hit -> "kb-child".equals(hit.chunkId())
                        ? RagSourceType.KNOWLEDGE_BASE
                        : RagSourceType.SESSION_FILE,
                5);

        // 两个来源的 shared-parent 视为不同 Parent，各自保留最佳 Child。
        assertThat(finalized).hasSize(2);
    }

    @Test
    void shouldFallBackToPerChunkIdentityForLegacyRowsWithoutParentId() {
        // 没有 parentId 的行（legacy/会话 PHASE-02 前）退化为 per-chunk 分组。
        MilvusSearchHit legacy = MilvusSearchHit.builder()
                .chunkId("legacy-1")
                .sourceId("file-1")
                .documentId("doc-x")
                .score(0.5)
                .build();

        List<MilvusSearchHit> finalized = finalizer.finalizeByParent(
                List.of(legacy), RagSourceType.SESSION_FILE, 5);

        assertThat(finalized).hasSize(1);
        assertThat(finalized.get(0).chunkId()).isEqualTo("legacy-1");
    }
}
