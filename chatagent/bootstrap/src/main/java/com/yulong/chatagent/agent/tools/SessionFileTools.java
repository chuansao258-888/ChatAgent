package com.yulong.chatagent.agent.tools;

import com.yulong.chatagent.agent.runtime.CurrentChatSessionHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnExecutionContractHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnKnowledgeHitHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnCitationHolder;
import com.yulong.chatagent.agent.runtime.CurrentTurnHolder;
import com.yulong.chatagent.agent.runtime.CurrentToolDeadlineHolder;
import com.yulong.chatagent.agent.runtime.contract.RetrievalFallbackPolicy;
import com.yulong.chatagent.agent.runtime.contract.RetrievalMode;
import com.yulong.chatagent.agent.runtime.contract.RetrievalPlan;
import com.yulong.chatagent.agent.runtime.contract.RetrievalSource;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.rag.application.FormattedRetrievalPrompt;
import com.yulong.chatagent.rag.model.RetrievalHit;
import com.yulong.chatagent.rag.model.RetrievalExecutionOutcome;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.application.RagService;
import com.yulong.chatagent.rag.application.RetrievalHitFormatter;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 会话文件和绑定知识库的固定检索工具。
 * <p>
 * 这是 Agent runtime 中最核心的 RAG 工具：模型只传入 query，真实 sessionId/turnId
 * 由 ThreadLocal 后端上下文提供，避免把内部 ID 暴露给模型或被 prompt injection 伪造。
 * <p>
 * 调用链可以按三段理解：
 * <ol>
 *     <li>模型在决策流里发出 SessionFileSearchTool 的 tool_call，只提供 query。</li>
 *     <li>Spring AI ToolCallingManager 反射调用 knowledgeQuery(query)。</li>
 *     <li>方法把检索证据作为 tool_response 返回给模型，把引用元数据暂存给最终消息落库使用。</li>
 * </ol>
 */
@Component
public class SessionFileTools implements Tool {

    private static final Pattern SESSION_FILE_QUERY = Pattern.compile(
            "(?is)\\b(?:attachment|attached|uploaded|session\\s+(?:file|note|briefing)|file\\s+I\\s+just\\s+attached)\\b"
                    + "|\\.(?:txt|md|markdown|pdf|docx?|xlsx?|csv)\\b"
    );

    private final RagService ragService;
    private final RetrievalHitFormatter retrievalHitFormatter;
    private final CurrentTurnCitationHolder currentTurnCitationHolder;

    public SessionFileTools(RagService ragService,
                            RetrievalHitFormatter retrievalHitFormatter,
                            CurrentTurnCitationHolder currentTurnCitationHolder) {
        this.ragService = ragService;
        this.retrievalHitFormatter = retrievalHitFormatter;
        this.currentTurnCitationHolder = currentTurnCitationHolder;
    }

    @Override
    public String getName() {
        return "SessionFileSearchTool";
    }

    @Override
    public String getDescription() {
        return "Perform semantic retrieval against the files attached to the current chat session and the internal assistant knowledge bases bound to this conversation.";
    }

    @Override
    public ToolType getType() {
        return ToolType.FIXED;
    }

    @Override
    public ToolEffectClass effectClass() {
        // 会话文件检索是只读语义检索，按 owned adapter contract 无副作用（ARRB-DEC-009）。
        return ToolEffectClass.READ_ONLY;
    }

    @Override
    public DeadlineMode deadlineMode() {
        return DeadlineMode.ENFORCED;
    }

    @org.springframework.ai.tool.annotation.Tool(
            name = "SessionFileSearchTool",
            description = "Run similarity search against the current turn's backend-authorized session files and knowledge bases. Arguments: query and optional opaque routeKey."
    )
    public String knowledgeQuery(
            @org.springframework.ai.tool.annotation.ToolParam(description = "Retrieval query") String query,
            @org.springframework.ai.tool.annotation.ToolParam(
                    description = "Opaque backend-issued route key",
                    required = false) String routeKey) {
        CurrentToolDeadlineHolder.remainingMillisOrDefault(30_000L);
        // 工具参数只包含 query；session/turn/intent 都从后端运行上下文读取。
        // 这一步是安全边界：模型不能自己指定 sessionId 或 turnId，因此无法通过工具参数越权查询别的会话。
        String chatSessionId = CurrentChatSessionHolder.require();
        String turnId = CurrentTurnHolder.require();
        TurnExecutionContract executionContract = CurrentTurnExecutionContractHolder.get();
        if (executionContract == null) {
            throw new IllegalStateException("A v2 turn execution contract is required");
        }
        ContractRetrievalRequest request = resolveContractRequest(executionContract, query, routeKey);
        RetrievalExecutionResult executionResult = ragService.similaritySearchByContract(
                chatSessionId, request.query(), request.plan(), request.source());
        if (executionResult.outcome() == RetrievalExecutionOutcome.FAILED) {
            CurrentTurnKnowledgeHitHolder.recordRetrievalResult(executionResult, executionContract);
            currentTurnCitationHolder.recordRetrievalResult(
                    chatSessionId, turnId, executionResult, executionContract);
            throw new IllegalStateException(
                    "Contract retrieval failed: " + executionResult.reasonCode());
        }
        List<RetrievalHit> results = prioritizeSessionFileHitsWhenRequested(
                request.query(), executionResult.hits());
        if (!results.equals(executionResult.hits())) {
            executionResult = new RetrievalExecutionResult(
                    executionResult.outcome(),
                    executionResult.requestedSource(),
                    executionResult.actualSources(),
                    executionResult.policyFallbackApplied(),
                    results,
                    executionResult.reasonCode());
        }
        // 记录本轮是否命中知识，用于 AgentRunResult 和 Dashboard 指标。
        // 注意：这里只表示“检索是否返回结果”，不表示最终回答是否采用了这些结果。
        CurrentTurnKnowledgeHitHolder.recordRetrievalResult(executionResult, executionContract);
        currentTurnCitationHolder.recordRetrievalResult(
                chatSessionId, turnId, executionResult, executionContract);
        // 返回给模型的是带 [1]/[2] 引用标记的证据文本；引用元数据另存，最终回答落库时消费。
        // promptText 和 citations 必须保持同一顺序，否则模型回答里的 [1] 与前端展示的来源会对不上。
        CurrentToolDeadlineHolder.remainingMillisOrDefault(30_000L);
        FormattedRetrievalPrompt formatted = retrievalHitFormatter.formatExecutionResult(executionResult);
        // citations 不直接拼进 tool_response 的 JSON metadata，而是按 session+turn 暂存。
        // 后面只有当最终 assistant 消息确认保留时，AgentMessageBridge 才会 take 出来写入 message.metadata。
        int firstCitationNumber = currentTurnCitationHolder.appendAndGetFirstCitationNumber(
                chatSessionId,
                turnId,
                formatted.citations()
        );
        if (firstCitationNumber == 1 || formatted.citations().isEmpty()) {
            return formatted.promptText();
        }
        // 一轮内再次检索时继续编号，避免不同 tool_response 都从 [1] 开始而让最终引用错位。
        return retrievalHitFormatter.formatExecutionResult(executionResult, firstCitationNumber).promptText();
    }

    /** Source-compatible convenience entry point for direct callers and tests. */
    public String knowledgeQuery(String query) {
        return knowledgeQuery(query, null);
    }

    private ContractRetrievalRequest resolveContractRequest(TurnExecutionContract contract,
                                                            String query,
                                                            String routeKey) {
        java.util.List<com.yulong.chatagent.agent.runtime.contract.EvidenceRequest> requests =
                contract.taskPlan().tasks().stream()
                        .flatMap(task -> task.evidenceRequests().stream())
                        .filter(request -> request.source()
                                != com.yulong.chatagent.agent.runtime.contract.EvidenceSource.WEB)
                        .toList();
        com.yulong.chatagent.agent.runtime.contract.EvidenceRequest request;
        if (StringUtils.hasText(routeKey)) {
            request = requests.stream()
                    .filter(candidate -> candidate.evidenceRequestId().equals(routeKey.trim()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown evidence request routeKey"));
        } else if (requests.size() == 1) {
            request = requests.get(0);
        } else {
            throw new IllegalArgumentException("An evidence request routeKey is required");
        }
        RetrievalSource source = sourceFor(request);
        java.util.List<String> scopedKbIds = request.intentNodeBinding() == null
                ? java.util.List.of() : request.intentNodeBinding().scopedKbIds();
        RetrievalFallbackPolicy fallback = request.intentNodeBinding() != null
                && request.intentNodeBinding().scopePolicy() == com.yulong.chatagent.intent.model.ScopePolicy.FALLBACK_ALLOWED
                ? RetrievalFallbackPolicy.AGENT_DEFAULT_KB : RetrievalFallbackPolicy.NONE;
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER, source, scopedKbIds, fallback, true);
        return new ContractRetrievalRequest(request.query(), plan, source);
    }

    private record ContractRetrievalRequest(String query,
                                            RetrievalPlan plan,
                                            RetrievalSource source) {
    }

    private RetrievalSource resolveQuerySource(TurnExecutionContract contract, String query) {
        if (!StringUtils.hasText(query)) {
            return RetrievalSource.NONE;
        }
        return contract.taskPlan().tasks().stream()
                .flatMap(task -> task.evidenceRequests().stream())
                .filter(request -> request.query().trim().equals(query.trim()))
                .findFirst().map(this::sourceFor).orElse(RetrievalSource.NONE);
    }

    private RetrievalSource sourceFor(com.yulong.chatagent.agent.runtime.contract.EvidenceRequest request) {
        if (request.source() == com.yulong.chatagent.agent.runtime.contract.EvidenceSource.SESSION_FILE) {
            return RetrievalSource.SESSION_FILES;
        }
        if (request.intentNodeBinding() != null
                && request.intentNodeBinding().status()
                == com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus.UNMATCHED_DEFAULT_SCOPE) {
            return RetrievalSource.AGENT_DEFAULT_KB;
        }
        return RetrievalSource.INTENT_KB;
    }

    private List<RetrievalHit> prioritizeSessionFileHitsWhenRequested(String query, List<RetrievalHit> results) {
        if (!StringUtils.hasText(query)
                || results == null
                || results.size() < 2
                || !SESSION_FILE_QUERY.matcher(query).find()) {
            return results;
        }
        List<RetrievalHit> ordered = new ArrayList<>(results);
        ordered.sort(Comparator.comparingInt(
                hit -> hit != null && hit.sourceType() == RagSourceType.SESSION_FILE ? 0 : 1));
        return ordered;
    }
}
