package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.rag.model.CitationMetadata;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import com.yulong.chatagent.rag.model.RetrievalOutcomeMetadata;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 当前 turn 的引用来源暂存器。
 * <p>
 * RAG 工具先把 citations 存到这里；中间的 assistant tool_call 不消费 citations，
 * 等最终 assistant 回答落库时再 take 出来写入消息 metadata。
 */
@Component
public class CurrentTurnCitationHolder {

    // citations 的生命周期跨过“工具执行 -> 模型最终回答 -> assistant 消息落库”多个阶段。
    // 因此这里不用 ThreadLocal，而是用 sessionId::turnId 作为稳定 key，方便不同组件按同一业务轮次取回。
    private final ConcurrentMap<String, List<CitationMetadata>> citationsByTurn = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, RetrievalOutcomeMetadata> retrievalMetadataByTurn =
            new ConcurrentHashMap<>();

    public void recordRetrievalResult(String sessionId,
                                      String turnId,
                                      RetrievalExecutionResult result,
                                      TurnExecutionContract contract) {
        if (!hasValidKey(sessionId, turnId) || result == null) {
            return;
        }
        retrievalMetadataByTurn.compute(key(sessionId, turnId),
                (ignored, previous) -> RetrievalOutcomeMetadata.merge(previous, result, contract));
    }

    public RetrievalOutcomeMetadata peekRetrievalMetadata(String sessionId, String turnId) {
        return hasValidKey(sessionId, turnId)
                ? retrievalMetadataByTurn.get(key(sessionId, turnId)) : null;
    }

    public RetrievalOutcomeMetadata takeRetrievalMetadata(String sessionId, String turnId) {
        return hasValidKey(sessionId, turnId)
                ? retrievalMetadataByTurn.remove(key(sessionId, turnId)) : null;
    }

    /**
     * 覆盖写入当前 turn 的 citations。
     * <p>
     * 适用于明确需要“最后一批覆盖前一批”的调用方。需要保留多批编号证据时，应使用
     * {@link #appendAndGetFirstCitationNumber(String, String, List)}。
     */
    public void put(String sessionId, String turnId, List<CitationMetadata> citations) {
        // 以 session+turn 作为 key，避免同一 JVM 内多个会话并发运行时引用串线。
        if (!hasValidKey(sessionId, turnId)) {
            return;
        }
        if (citations == null || citations.isEmpty()) {
            // 空结果要主动删除旧值，避免同一个 turn 重试后残留上一批 citations。
            citationsByTurn.remove(key(sessionId, turnId));
            return;
        }
        // LinkedHashSet 负责“去重 + 保序”。保序很重要：模型看到的 [1]/[2] 顺序要和前端引用列表一致。
        citationsByTurn.put(key(sessionId, turnId), List.copyOf(new LinkedHashSet<>(citations)));
    }

    /**
     * 查看当前 turn 的 citations，但不消费。
     * <p>
     * streamDecisionResponse 创建 provisional assistant 消息时使用 peek：
     * 因为这条临时消息之后可能被 tool_call rollback，不能提前把 citations 删除。
     */
    public List<CitationMetadata> peek(String sessionId, String turnId) {
        // peek 用于临时 assistant 消息预览；只有最终消息确认保留时才真正 take。
        if (!hasValidKey(sessionId, turnId)) {
            return List.of();
        }
        List<CitationMetadata> citations = citationsByTurn.get(key(sessionId, turnId));
        return citations == null ? List.of() : List.copyOf(citations);
    }

    /**
     * 取出并删除当前 turn 的 citations。
     * <p>
     * 只有最终 assistant 消息确认要保留时才调用 take，确保同一批引用不会重复挂到多条消息上。
     */
    public List<CitationMetadata> take(String sessionId, String turnId) {
        // take 是一次性消费，防止同一批 citations 同时挂到 tool_call 消息和最终回答上。
        if (!hasValidKey(sessionId, turnId)) {
            return List.of();
        }
        List<CitationMetadata> citations = citationsByTurn.remove(key(sessionId, turnId));
        return citations == null ? List.of() : List.copyOf(citations);
    }

    /**
     * 清理某个 turn 的 citations。
     * <p>
     * 正常 take 后 Map 中已经没有值；这里主要用于异常、rollback 或 MQ 重试前的兜底清理。
     */
    public void clear(String sessionId, String turnId) {
        if (!hasValidKey(sessionId, turnId)) {
            return;
        }
        citationsByTurn.remove(key(sessionId, turnId));
        retrievalMetadataByTurn.remove(key(sessionId, turnId));
    }

    /**
     * 清理某个 session 下所有暂存引用。
     * <p>
     * 这是失败场景的兜底清理，避免异常中断后残留 citations 被后续 turn 误用。
     */
    public void clearBySession(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        String prefix = sessionId.trim() + "::";
        // ConcurrentHashMap 支持并发 removeIf；按 session 前缀清理可以覆盖异常中断遗留的所有 turn。
        citationsByTurn.keySet().removeIf(k -> k.startsWith(prefix));
        retrievalMetadataByTurn.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /**
     * 合并当前 turn 的 citations。
     * <p>
     * 适合需要按元数据内容去重的一轮内多次合并。若每个可见证据编号都必须保留对应
     * metadata 槽位，应使用 {@link #appendAndGetFirstCitationNumber(String, String, List)}。
     */
    public void merge(String sessionId, String turnId, List<CitationMetadata> citations) {
        // 多次检索可能产生多批引用，merge 会去重并保持插入顺序，方便前端按引用序号展示。
        if (!hasValidKey(sessionId, turnId)) {
            return;
        }
        if (citations == null || citations.isEmpty()) {
            return;
        }
        citationsByTurn.compute(key(sessionId, turnId), (ignored, existing) -> {
            LinkedHashSet<CitationMetadata> merged = new LinkedHashSet<>();
            if (existing != null) {
                merged.addAll(existing);
            }
            merged.addAll(citations);
            return new ArrayList<>(merged);
        });
    }

    public void restore(String sessionId,
                        String turnId,
                        List<CitationMetadata> citations,
                        RetrievalOutcomeMetadata retrievalMetadata) {
        if (!hasValidKey(sessionId, turnId)) {
            return;
        }
        if (citations != null && !citations.isEmpty()) {
            citationsByTurn.compute(key(sessionId, turnId), (ignored, existing) -> {
                List<CitationMetadata> restored = new ArrayList<>(
                        (existing == null ? 0 : existing.size()) + citations.size());
                if (existing != null) {
                    restored.addAll(existing);
                }
                // Citation indexes address metadata slots, not unique values. Preserve
                // duplicate entries and their exact order across approval continuation.
                restored.addAll(citations);
                return List.copyOf(restored);
            });
        }
        if (retrievalMetadata != null) {
            retrievalMetadataByTurn.put(key(sessionId, turnId), retrievalMetadata);
        }
    }

    /**
     * Atomically appends one numbered retrieval batch and returns its first citation number.
     *
     * <p>Unlike {@link #merge(String, String, List)}, this method intentionally preserves
     * duplicates because every numbered evidence entry must retain a matching metadata slot.
     */
    public int appendAndGetFirstCitationNumber(String sessionId,
                                               String turnId,
                                               List<CitationMetadata> citations) {
        if (!hasValidKey(sessionId, turnId) || citations == null || citations.isEmpty()) {
            return 1;
        }
        AtomicInteger firstCitationNumber = new AtomicInteger(1);
        citationsByTurn.compute(key(sessionId, turnId), (ignored, existing) -> {
            int existingSize = existing == null ? 0 : existing.size();
            firstCitationNumber.set(existingSize + 1);
            List<CitationMetadata> appended = new ArrayList<>(existingSize + citations.size());
            if (existing != null) {
                appended.addAll(existing);
            }
            appended.addAll(citations);
            return List.copyOf(appended);
        });
        return firstCitationNumber.get();
    }

    /**
     * sessionId 和 turnId 必须同时存在，缺任一项都不能安全定位到一个业务轮次。
     */
    private boolean hasValidKey(String sessionId, String turnId) {
        return StringUtils.hasText(sessionId) && StringUtils.hasText(turnId);
    }

    /**
     * 用 sessionId::turnId 组成 Map key。
     * <p>
     * 只用 sessionId 会混合同一会话的多轮；只用 turnId 又不利于跨会话隔离。
     */
    private String key(String sessionId, String turnId) {
        return sessionId.trim() + "::" + turnId.trim();
    }
}
