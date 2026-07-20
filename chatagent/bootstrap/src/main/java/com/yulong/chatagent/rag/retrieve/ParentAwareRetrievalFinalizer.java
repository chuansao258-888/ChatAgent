package com.yulong.chatagent.rag.retrieve;

import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Shared retrieval finalizer that performs exactly one rerank-aware pass of Parent
 * aggregation and TopK truncation.
 *
 * <p>Per the refactor plan §13.8, single-source and mixed-source retrieval paths share
 * this owner so rerank → Parent grouping → TopK is applied exactly once, with the best
 * Child retained per Parent and TopK counting unique Parent groups. It introduces no new
 * score, weight or source selector: it accepts an already-fused, already-reranked ordered
 * Child list and produces the final ordered Child list.</p>
 *
 * <p>Parent identity is namespaced by {@code sourceType::sourceId::parentId} so a session
 * file and a knowledge document cannot collapse into the same Parent group. The caller
 * supplies the authoritative {@link RagSourceType} because each searcher owns a single
 * source type; this avoids inferring the source type from row contents. When a row carries
 * no {@code parentId} (legacy single-layer rows, or the session path until PHASE-02), the
 * finalizer falls back to the existing per-chunk identity so behavior for rows outside the
 * Parent/Child contract is unchanged.</p>
 */
@Component
public class ParentAwareRetrievalFinalizer {

    /**
     * Aggregates reranked Children by Parent and keeps the highest-ranked Child per Parent,
     * then truncates to {@code topK} Parent groups. Sibling scores are never summed.
     *
     * @param rerankedChildren ordered Children after rerank (best first); never reranked here
     * @param sourceType       authoritative source type namespace supplied by the caller
     * @param topK             number of unique Parent groups to retain
     * @return ordered Children, at most one per Parent, limited to {@code topK}
     */
    public List<MilvusSearchHit> finalizeByParent(List<MilvusSearchHit> rerankedChildren,
                                                   RagSourceType sourceType,
                                                   int topK) {
        return finalizeByParent(rerankedChildren, hit -> sourceType, topK);
    }

    /**
     * Mixed-scope overload. Each Child is resolved to its authoritative source type by the
     * supplied resolver so a knowledge Parent and a session Parent cannot collapse into the
     * same group. Used by {@code SearchScopeResolver} where the fused list spans sources.
     *
     * @param sourceTypeResolver maps a reranked Child to its source type; callers already
     *                           hold this mapping (e.g. via the synthetic chunk id)
     */
    public List<MilvusSearchHit> finalizeByParent(List<MilvusSearchHit> rerankedChildren,
                                                   Function<MilvusSearchHit, RagSourceType> sourceTypeResolver,
                                                   int topK) {
        if (rerankedChildren == null || rerankedChildren.isEmpty() || topK <= 0) {
            return List.of();
        }

        // 保留每个 Parent 的最高排名 Child；rerank 已按相关性排序，先到的即最优，
        // 同 Parent 的后续 Child 直接丢弃。sibling 分数不累加。
        Map<String, MilvusSearchHit> bestChildByParent = new LinkedHashMap<>();
        for (MilvusSearchHit hit : rerankedChildren) {
            if (hit == null || !StringUtils.hasText(hit.chunkId())) {
                continue;
            }
            RagSourceType sourceType = sourceTypeResolver.apply(hit);
            if (sourceType == null) {
                // 无法确定来源的行不应被静默合并；跳过以避免跨来源 Parent 误聚合。
                continue;
            }
            bestChildByParent.putIfAbsent(parentGroupKey(hit, sourceType), hit);
        }

        // 按 Parent 首次出现顺序（即 rerank 顺序）输出，截到 topK 个 Parent。
        // TopK 计数的是 unique Parent，而不是 Child。
        List<MilvusSearchHit> finalized = new ArrayList<>(Math.min(topK, bestChildByParent.size()));
        int parentsEmitted = 0;
        for (MilvusSearchHit hit : bestChildByParent.values()) {
            if (parentsEmitted >= topK) {
                break;
            }
            finalized.add(hit);
            parentsEmitted++;
        }
        return finalized;
    }

    private String parentGroupKey(MilvusSearchHit hit, RagSourceType sourceType) {
        // 没有 parentId 的行（legacy / 会话文件 PHASE-02 前）退化为 per-chunk 分组，
        // 行为与旧 .limit(topK) 等价，不改变这些行的检索结果。
        if (!StringUtils.hasText(hit.parentId())) {
            return sourceType.name()
                    + "::" + nullToEmpty(hit.sourceId())
                    + "::" + nullToEmpty(hit.documentId())
                    + "::" + nullToEmpty(hit.chunkId());
        }
        return sourceType.name()
                + "::" + nullToEmpty(hit.sourceId())
                + "::" + hit.parentId();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
