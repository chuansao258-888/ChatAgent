package com.yulong.chatagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunBudget;
import com.yulong.chatagent.agent.runtime.AgentRunPolicy;
import com.yulong.chatagent.agent.runtime.TurnTaskCursor;
import com.yulong.chatagent.agent.runtime.contract.ApprovedToolProposal;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.agent.runtime.contract.ToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.ToolApprovalChallenge;
import com.yulong.chatagent.agent.tools.ToolApprovalChallengeBuilder;
import com.yulong.chatagent.agent.tools.ToolApprovalPort;
import com.yulong.chatagent.agent.tools.ToolDispatchContext;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptorResolver;
import com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort;
import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import com.yulong.chatagent.agent.tools.DeadlineMode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ARRB Phase 1（cross-review F-1/F-2/F-4/F-5）：验证 coordinator 在注入 ToolDispatchContext 后的
 * 运行时级安全行为：非只读调用首次提案不派发（F-1）、ledger 每个 dispatch 写行 + 终态提交（F-2）、
 * 已成功指纹不重复派发（F-4）、预算耗尽时停止派发（F-5）。
 */
class AgentToolExecutionCoordinatorDispatchTest {

    @Test
    void nonReadOnlyCallIsNotDispatchedAndStagesApprovalChallenge() {
        // F-1（AC-008）：一个 NON_IDEMPOTENT/UNKNOWN 调用首次提案时 coordinator 不派发回调，
        // 而是返回 CONFIRMATION_REQUIRED 并 stage 一条 approval challenge。
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback nonReadOnly = describedCallback("sendEmail", "should-not-happen", dispatchCount,
                ToolEffectClass.NON_IDEMPOTENT);
        RecordingApprovalPort approval = new RecordingApprovalPort();

        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(nonReadOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(nonReadOnly));
        ToolDispatchContext ctx = new ToolDispatchContext(
                "session-1", "turn-1", approval, null, null, descriptors);

        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "sendEmail", "{}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false).build())
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(assistant)));

        AgentToolExecutionCoordinator.CoordinatedExecution coordinated =
                coordinator.executeCoordinated(prompt, response, ctx);
        org.springframework.ai.model.tool.ToolExecutionResult result = coordinated.executionResult();
        ToolResponseMessage trm = (ToolResponseMessage) result.conversationHistory()
                .get(result.conversationHistory().size() - 1);

        // 回调从未被派发。
        assertThat(dispatchCount.get()).isZero();
        // 配对响应是 CONFIRMATION_REQUIRED，不含"should-not-happen"。
        assertThat(trm.getResponses()).hasSize(1);
        assertThat(trm.getResponses().get(0).responseData()).contains("CONFIRMATION_REQUIRED");
        assertThat(trm.getResponses().get(0).responseData()).doesNotContain("should-not-happen");
        // approval challenge 已 stage。
        assertThat(approval.stagedCount).isEqualTo(1);
        assertThat(coordinated.outcomes()).singleElement()
                .satisfies(outcome -> assertThat(outcome.code())
                        .isEqualTo(ToolCallOutcome.Code.APPROVAL_REQUIRED));
    }

    @Test
    void readOnlyCallIsDispatchedAndLedgerCommitsTerminalState() {
        // F-2（AC-009）：只读调用被派发，ledger 写 PREPARED → DISPATCHING → SUCCEEDED 终态。
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback readOnly = describedCallback("webSearch", "search-result", dispatchCount,
                ToolEffectClass.READ_ONLY);
        RecordingApprovalPort approval = new RecordingApprovalPort();
        RecordingLedgerPort ledger = new RecordingLedgerPort();

        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(readOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(readOnly));
        ToolDispatchContext ctx = new ToolDispatchContext(
                "session-1", "turn-1", approval, ledger, null, descriptors);

        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "webSearch", "{\"q\":\"cats\"}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false).build())
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(assistant)));

        AgentToolExecutionCoordinator.CoordinatedExecution coordinated =
                coordinator.executeCoordinated(prompt, response, ctx);
        org.springframework.ai.model.tool.ToolExecutionResult result = coordinated.executionResult();
        ToolResponseMessage trm = (ToolResponseMessage) result.conversationHistory()
                .get(result.conversationHistory().size() - 1);

        // 只读调用被派发了一次，结果落回模型。
        assertThat(dispatchCount.get()).isEqualTo(1);
        assertThat(trm.getResponses().get(0).responseData()).isEqualTo("search-result");
        // coordinator 只 prepare + tryDispatch；terminal commit 交给消息事务边界。
        assertThat(ledger.prepareCount).isEqualTo(1);
        assertThat(ledger.tryDispatchCount).isEqualTo(1);
        assertThat(ledger.commitTerminalCount).isZero();
        assertThat(coordinated.terminalCommits()).singleElement()
                .satisfies(commit -> assertThat(commit.terminalState()).isEqualTo("SUCCEEDED"));
    }

    @Test
    void coordinatedExecutionPreservesTrailingUserRequestBeforePairedToolMessages() {
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback readOnly = describedCallback("webSearch", "search-result", dispatchCount,
                ToolEffectClass.READ_ONLY);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(readOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(readOnly));
        ToolDispatchContext ctx = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, null, descriptors);
        UserMessage user = new UserMessage("Find the current Singapore time");
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        "c1", "function", "webSearch", "{\"q\":\"Singapore time\"}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(user))
                .chatOptions(DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false).build())
                .build();

        List<org.springframework.ai.chat.messages.Message> history = coordinator
                .executeCoordinated(prompt, new ChatResponse(List.of(new Generation(assistant))), ctx)
                .executionResult().conversationHistory();

        assertThat(history).hasSize(3);
        assertThat(history.get(0)).isSameAs(user);
        assertThat(history.get(1)).isInstanceOf(AssistantMessage.class);
        assertThat(history.get(2)).isInstanceOf(ToolResponseMessage.class);
    }

    @Test
    void succeededFingerprintIsNotRedispatched() {
        // F-4（AC-006）：同一个 execution key 已 SUCCEEDED 时，再次提案不重复派发。
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback readOnly = describedCallback("webSearch", "result", dispatchCount,
                ToolEffectClass.READ_ONLY);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        // 预置一条 SUCCEEDED 行，模拟上一轮已成功派发。
        ledger.preloadSucceeded("dispatch:v1:" + sha256(
                "turn-1\0webSearch\0" + sha256("{\"q\":\"cats\"}")));

        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(readOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(readOnly));
        ToolDispatchContext ctx = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, null, descriptors);

        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "webSearch", "{\"q\":\"cats\"}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false).build())
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(assistant)));

        coordinator.execute(prompt, response, ctx);

        // 回调从未被再次派发（ALREADY_COMPLETED）。
        assertThat(dispatchCount.get()).isZero();
    }

    @Test
    void longMcpToolNameProducesBoundedStableExecutionKey() {
        AtomicInteger dispatchCount = new AtomicInteger();
        String longName = "mcp_" + "weather_timezone_converter_".repeat(8);
        ToolCallback readOnly = describedCallback(longName, "result", dispatchCount,
                ToolEffectClass.READ_ONLY);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(readOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(readOnly));
        ToolDispatchContext ctx = new ToolDispatchContext(
                "session-1", "2658f4e4-97cc-4bcd-aebf-8c4a2284ea82", null, ledger, null, descriptors);
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", longName, "{}")))
                .build();
        Prompt prompt = Prompt.builder().messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false).build())
                .build();

        coordinator.executeCoordinated(prompt,
                new ChatResponse(List.of(new Generation(assistant))), ctx);

        assertThat(ledger.lastPreparedKey).startsWith("dispatch:v1:").hasSize(76);
        assertThat(ledger.lastPreparedKey.length()).isLessThanOrEqualTo(128);
    }

    @Test
    void toolProposalBudgetExhaustionStopsDispatch() {
        // F-5（AC-007）：proposal 预算耗尽后，新提案落 REPEATED_CALL_BLOCKED 不派发。
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback readOnly = describedCallback("webSearch", "result", dispatchCount,
                ToolEffectClass.READ_ONLY);
        // 一个已经耗尽 proposal 预算的 budget。
        AgentRunPolicy policy = AgentRunPolicy.react(new com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties());
        AgentRunBudget budget = new AgentRunBudget(policyWithTinyBudget(), System.nanoTime());
        // 消耗掉唯一的 proposal 配额
        assertThat(budget.consumeToolProposal()).isTrue(); // now exhausted

        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(List.of(readOnly), 4);
        ToolExecutionDescriptorResolver descriptors = new ToolExecutionDescriptorResolver(List.of(readOnly));
        ToolDispatchContext ctx = new ToolDispatchContext("session-1", "turn-1", null, null, budget, descriptors);

        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "webSearch", "{}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false).build())
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(assistant)));

        org.springframework.ai.model.tool.ToolExecutionResult result = coordinator.execute(prompt, response, ctx);
        ToolResponseMessage trm = (ToolResponseMessage) result.conversationHistory()
                .get(result.conversationHistory().size() - 1);

        assertThat(dispatchCount.get()).isZero();
        assertThat(trm.getResponses().get(0).responseData())
                .isEqualTo("TOOL_PROPOSAL_BUDGET_EXHAUSTED");
    }

    @Test
    void exactApprovalDispatchesOnceAndLedgerReplayConsumesNoBudget() {
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback callback = describedCallback(
                "sendEmail", "sent", dispatchCount, ToolEffectClass.NON_IDEMPOTENT);
        ToolExecutionDescriptor descriptor =
                ((DescribedToolCallback) callback).descriptor();
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), System.nanoTime());
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        TurnExecutionContract continuation = approvedContinuation(
                "c1", descriptor, "task-1", 0);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(callback)),
                continuation.tools().approvedProposal(), "policy-v2",
                TurnExecutionContract.VERSION, "task-1", 0, continuation, null);
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(callback), 4);

        AgentToolExecutionCoordinator.CoordinatedExecution first =
                coordinator.executeCoordinated(promptFor("c1", "sendEmail", "{}"), responseFor(
                        "c1", "sendEmail", "{}"), context);

        assertThat(dispatchCount).hasValue(1);
        assertThat(budget.getToolProposalsConsumed()).isZero();
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(1);
        assertThat(first.outcomes()).singleElement()
                .satisfies(outcome -> assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.SUCCESS));

        String key = "approval:v1:" + sha256("c1");
        ledger.preloadSucceeded(key, "c1", "sendEmail", "sent");
        AgentToolExecutionCoordinator.CoordinatedExecution replay =
                coordinator.executeCoordinated(promptFor("c1", "sendEmail", "{}"), responseFor(
                        "c1", "sendEmail", "{}"), context);

        assertThat(dispatchCount).hasValue(1);
        assertThat(budget.getToolProposalsConsumed()).isZero();
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(1);
        assertThat(replay.outcomes()).singleElement()
                .satisfies(outcome -> assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.SUCCESS));
    }

    @Test
    void stageThenConfirmConsumesProposalOnceAndDispatchesCallbackOnce() {
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback callback = describedCallback(
                "sendEmail", "sent", dispatchCount, ToolEffectClass.NON_IDEMPOTENT);
        ToolExecutionDescriptor descriptor =
                ((DescribedToolCallback) callback).descriptor();
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), System.nanoTime());
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        RecordingApprovalPort approval = new RecordingApprovalPort();
        TurnExecutionContract base = ContractTestSupport.contract("approved action");
        ToolExecutionDescriptorResolver resolver =
                new ToolExecutionDescriptorResolver(List.of(callback));
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(callback), 4);
        ToolDispatchContext proposalContext = new ToolDispatchContext(
                "session-1", "turn-1", approval, ledger, budget, resolver,
                null, "policy-v2", TurnExecutionContract.VERSION,
                "task-1", 0, base,
                new TurnTaskCursor(base.taskPlan(), budget).snapshot());

        var staged = coordinator.executeCoordinated(
                promptFor("model-call", "sendEmail", "{}"),
                responseFor("model-call", "sendEmail", "{}"),
                proposalContext);

        assertThat(staged.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.APPROVAL_REQUIRED);
        assertThat(approval.lastRequest).isNotNull();
        assertThat(dispatchCount).hasValue(0);
        assertThat(budget.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(budget.getActualDispatchesConsumed()).isZero();

        TurnExecutionContract approved = approvedContinuation(
                "appr-1", descriptor, "task-1", 0);
        ToolDispatchContext approvedContext = new ToolDispatchContext(
                "session-1", "turn-1", approval, ledger, budget, resolver,
                approved.tools().approvedProposal(), "policy-v2",
                TurnExecutionContract.VERSION, "task-1", 0, approved,
                approval.lastRequest.cursorSnapshot());
        coordinator.executeCoordinated(
                promptFor("appr-1", "sendEmail", "{}"),
                responseFor("appr-1", "sendEmail", "{}"),
                approvedContext);

        assertThat(dispatchCount).hasValue(1);
        assertThat(budget.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(1);

        ledger.preloadSucceeded(
                "approval:v1:" + sha256("appr-1"),
                "appr-1",
                "sendEmail",
                "sent");
        coordinator.executeCoordinated(
                promptFor("appr-1", "sendEmail", "{}"),
                responseFor("appr-1", "sendEmail", "{}"),
                approvedContext);
        assertThat(dispatchCount).hasValue(1);
        assertThat(budget.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(1);
    }

    @Test
    void staleApprovalIdentityConsumesNeitherProposalNorDispatchBudget() {
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback callback = describedCallback(
                "sendEmail", "sent", dispatchCount, ToolEffectClass.NON_IDEMPOTENT);
        ToolExecutionDescriptor descriptor =
                ((DescribedToolCallback) callback).descriptor();
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), System.nanoTime());
        TurnExecutionContract continuation = approvedContinuation(
                "c1", descriptor, "task-1", 0);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, new RecordingLedgerPort(), budget,
                new ToolExecutionDescriptorResolver(List.of(callback)),
                continuation.tools().approvedProposal(), "policy-v2",
                TurnExecutionContract.VERSION, "task-1", 0, continuation, null);
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(callback), 4);

        AgentToolExecutionCoordinator.CoordinatedExecution result =
                coordinator.executeCoordinated(
                        promptFor("wrong-id", "sendEmail", "{}"),
                        responseFor("wrong-id", "sendEmail", "{}"),
                        context);

        assertThat(dispatchCount).hasValue(0);
        assertThat(budget.getToolProposalsConsumed()).isZero();
        assertThat(budget.getActualDispatchesConsumed()).isZero();
        assertThat(result.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.APPROVAL_FAILURE);
            assertThat(outcome.safeReasonCode()).isEqualTo("TOOL_APPROVAL_STALE");
        });
    }

    @Test
    void webCapCountsActualCallbacksAndDoesNotBlockNonWebDispatch() {
        AtomicInteger webDispatches = new AtomicInteger();
        AtomicInteger otherDispatches = new AtomicInteger();
        ToolCallback web = describedCallback(
                "webSearch", "web-result", webDispatches, ToolEffectClass.READ_ONLY, 2);
        ToolCallback other = describedCallback(
                "SessionFileSearchTool", "kb-result", otherDispatches, ToolEffectClass.READ_ONLY);
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(8, 4, 8, 8, 8, 60_000), 2, System.nanoTime());
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web, other), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, null, budget,
                new ToolExecutionDescriptorResolver(List.of(web, other)));

        var first = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"), context);
        var second = coordinator.executeCoordinated(
                promptFor("w2", "webSearch", "{\"q\":\"two\"}"),
                responseFor("w2", "webSearch", "{\"q\":\"two\"}"), context);
        var exhausted = coordinator.executeCoordinated(
                promptFor("w3", "webSearch", "{\"q\":\"three\"}"),
                responseFor("w3", "webSearch", "{\"q\":\"three\"}"), context);
        var nonWeb = coordinator.executeCoordinated(
                promptFor("k1", "SessionFileSearchTool", "{\"q\":\"kb\"}"),
                responseFor("k1", "SessionFileSearchTool", "{\"q\":\"kb\"}"), context);

        assertThat(first.outcomes().get(0).code()).isEqualTo(ToolCallOutcome.Code.SUCCESS);
        assertThat(second.outcomes().get(0).code()).isEqualTo(ToolCallOutcome.Code.SUCCESS);
        assertThat(exhausted.outcomes().get(0).safeReasonCode())
                .isEqualTo("WEB_DISPATCH_BUDGET_EXHAUSTED");
        assertThat(nonWeb.outcomes().get(0).code()).isEqualTo(ToolCallOutcome.Code.SUCCESS);
        assertThat(webDispatches).hasValue(2);
        assertThat(otherDispatches).hasValue(1);
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(3);
    }

    @Test
    void webRetryCannotExceedActualDispatchCap() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback delegate = stubCallback(
                "webSearch",
                "Error: web search is temporarily unavailable.",
                dispatches,
                true);
        ToolCallback web = new DescribedToolCallback(
                delegate,
                new ToolExecutionDescriptor(
                        "webSearch", ToolEffectClass.READ_ONLY,
                        DeadlineMode.ENFORCED, false, 1));
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.retryEnabled = true;
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), 1, System.nanoTime());
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(web)));

        var result = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"),
                context);

        assertThat(dispatches).hasValue(1);
        assertThat(budget.getWebDispatchesConsumed()).isEqualTo(1);
        assertThat(result.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.CALLBACK_FAILURE);
    }

    @Test
    void allowedWebRetryConsumesSecondActualWebDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolDefinition definition = ToolDefinition.builder()
                .name("webSearch")
                .description("webSearch")
                .inputSchema("{}")
                .build();
        ToolCallback delegate = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return dispatches.incrementAndGet() == 1
                        ? "Error: web search is temporarily unavailable."
                        : "web-result";
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return call(toolInput);
            }
        };
        ToolCallback web = new DescribedToolCallback(
                delegate,
                new ToolExecutionDescriptor(
                        "webSearch", ToolEffectClass.READ_ONLY,
                        DeadlineMode.ENFORCED, false, 2));
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.retryEnabled = true;
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), 2, System.nanoTime());
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(web)));

        var result = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"),
                context);

        assertThat(result.outcomes().get(0).code()).isEqualTo(ToolCallOutcome.Code.SUCCESS);
        assertThat(dispatches).hasValue(2);
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(2);
        assertThat(budget.getWebDispatchesConsumed()).isEqualTo(2);
    }

    @Test
    void retryDeadlineExhaustionTerminatesAttemptTwoAndRedeliveryReplaysIt() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback delegate = stubCallback(
                "webSearch",
                "Error: web search is temporarily unavailable.",
                dispatches,
                true);
        ToolCallback web = new DescribedToolCallback(
                delegate,
                new ToolExecutionDescriptor(
                        "webSearch", ToolEffectClass.READ_ONLY,
                        DeadlineMode.ENFORCED, false, 2));
        Instant now = Instant.parse("2026-07-26T00:00:00Z");
        MutableClock clock = new MutableClock(now);
        AgentRunBudget budget = AgentRunBudget.restore(
                new com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot(
                        com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot.VERSION,
                        4, 4, 4, 4,
                        0, 0, 0, 0,
                        null, now.plusSeconds(1)),
                System.nanoTime(),
                clock);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.retryEnabled = true;
        ledger.afterPrepareRetry = () -> clock.advanceSeconds(2);
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(web)));

        var first = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"),
                context);

        assertThat(dispatches).hasValue(1);
        assertThat(budget.getActualDispatchesConsumed()).isEqualTo(1);
        assertThat(budget.getWebDispatchesConsumed()).isEqualTo(1);
        assertThat(first.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.BUDGET_EXHAUSTED);
            assertThat(outcome.safeReasonCode()).isEqualTo("ELAPSED_DEADLINE_EXHAUSTED");
        });
        AgentToolExecutionCoordinator.TerminalCommit commit =
                first.terminalCommits().get(0);
        assertThat(commit.expectedAttempt()).isEqualTo(2);
        assertThat(ledger.commitTerminalResponse(
                commit.executionKey(),
                commit.expectedState(),
                new ToolExecutionLedgerPort.TerminalUpdate(
                        commit.terminalState(), null, commit.responseHash(),
                        commit.safeErrorCode(), commit.expectedAttempt()),
                new ToolExecutionLedgerPort.ToolResponseCommitRequest(
                        "session-1", "turn-1", first.response().getResponses().get(0))))
                .isNotNull();
        assertThat(ledger.row(commit.executionKey())).satisfies(row -> {
            assertThat(row.state()).isEqualTo("FAILED_KNOWN");
            assertThat(row.attempt()).isEqualTo(2);
        });

        var replay = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"),
                context);

        assertThat(dispatches).hasValue(1);
        assertThat(replay.terminalCommits()).isEmpty();
        assertThat(replay.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.BUDGET_EXHAUSTED);
            assertThat(outcome.safeReasonCode()).isEqualTo("ELAPSED_DEADLINE_EXHAUSTED");
        });
    }

    @Test
    void retryDispatchCasFailureTerminatesPreparedAttemptTwoAndReplays() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback web = describedCallback(
                "webSearch", "Error: web search is temporarily unavailable.",
                dispatches, ToolEffectClass.READ_ONLY, 2);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.retryEnabled = true;
        ledger.failRetryDispatch = true;
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), 2, System.nanoTime());
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(web)));

        var first = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"), context);

        assertThat(dispatches).hasValue(1);
        assertThat(first.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.REPEATED_CALL_BLOCKED);
        AgentToolExecutionCoordinator.TerminalCommit commit = first.terminalCommits().get(0);
        assertThat(commit.expectedState()).isEqualTo("PREPARED");
        assertThat(commit.expectedAttempt()).isEqualTo(2);
        ledger.commitTerminalResponse(
                commit.executionKey(), commit.expectedState(),
                new ToolExecutionLedgerPort.TerminalUpdate(
                        commit.terminalState(), null, commit.responseHash(),
                        commit.safeErrorCode(), commit.expectedAttempt()),
                new ToolExecutionLedgerPort.ToolResponseCommitRequest(
                        "session-1", "turn-1", first.response().getResponses().get(0)));
        assertThat(ledger.row(commit.executionKey()).state()).isEqualTo("FAILED_KNOWN");

        var replay = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"), context);
        assertThat(dispatches).hasValue(1);
        assertThat(replay.terminalCommits()).isEmpty();
        assertThat(replay.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.REPEATED_CALL_BLOCKED);
    }

    @Test
    void retryDispatchCasFailureReplaysLedgerWhenAnotherOwnerAdvancedIt() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback web = describedCallback(
                "webSearch", "Error: web search is temporarily unavailable.",
                dispatches, ToolEffectClass.READ_ONLY, 2);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.retryEnabled = true;
        ledger.advanceRetryToTerminal = true;
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), 2, System.nanoTime());
        AgentToolExecutionCoordinator coordinator =
                new AgentToolExecutionCoordinator(List.of(web), 4);
        ToolDispatchContext context = new ToolDispatchContext(
                "session-1", "turn-1", null, ledger, budget,
                new ToolExecutionDescriptorResolver(List.of(web)));

        var result = coordinator.executeCoordinated(
                promptFor("w1", "webSearch", "{\"q\":\"one\"}"),
                responseFor("w1", "webSearch", "{\"q\":\"one\"}"), context);

        assertThat(dispatches).hasValue(1);
        assertThat(result.terminalCommits()).isEmpty();
        assertThat(result.outcomes().get(0).code()).isEqualTo(ToolCallOutcome.Code.SUCCESS);
        assertThat(result.response().getResponses().get(0).responseData())
                .isEqualTo("advanced-result");
    }

    @Test
    void coordinatorProducesTypedUnknownSchemaDeadlineAndRepeatedOutcomes() {
        AgentRunBudget unknownBudget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), System.nanoTime());
        var unknown = new AgentToolExecutionCoordinator(List.of(), 4)
                .executeCoordinated(
                        promptFor("u1", "missingTool", "{}"),
                        responseFor("u1", "missingTool", "{}"),
                        new ToolDispatchContext(
                                "session", "turn", null, null, unknownBudget,
                                new ToolExecutionDescriptorResolver(List.of())));
        assertThat(unknown.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.UNKNOWN_TOOL);

        AtomicInteger schemaDispatches = new AtomicInteger();
        ToolDefinition schemaDefinition = ToolDefinition.builder()
                .name("strictTool")
                .description("strict")
                .inputSchema("""
                        {"type":"object","required":["q"],"properties":{"q":{"type":"string"}}}
                        """)
                .build();
        ToolCallback schemaDelegate = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return schemaDefinition;
            }

            @Override
            public String call(String toolInput) {
                schemaDispatches.incrementAndGet();
                return "unexpected";
            }
        };
        ToolCallback strict = new DescribedToolCallback(
                schemaDelegate,
                new ToolExecutionDescriptor(
                        "strictTool", ToolEffectClass.READ_ONLY,
                        DeadlineMode.ENFORCED, false, 0));
        var schema = new AgentToolExecutionCoordinator(List.of(strict), 4)
                .executeCoordinated(
                        promptFor("s1", "strictTool", "{}"),
                        responseFor("s1", "strictTool", "{}"),
                        new ToolDispatchContext(
                                "session", "turn", null, null,
                                new AgentRunBudget(
                                        new AgentRunPolicy(4, 2, 4, 4, 4, 60_000),
                                        System.nanoTime()),
                                new ToolExecutionDescriptorResolver(List.of(strict))));
        assertThat(schema.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.SCHEMA_FAILURE);
        assertThat(schemaDispatches).hasValue(0);

        AtomicInteger deadlineDispatches = new AtomicInteger();
        ToolCallback unsupported = new DescribedToolCallback(
                stubCallback("unsupported", "unexpected", deadlineDispatches, true),
                new ToolExecutionDescriptor(
                        "unsupported", ToolEffectClass.READ_ONLY,
                        DeadlineMode.UNSUPPORTED, false, 0));
        var deadline = new AgentToolExecutionCoordinator(List.of(unsupported), 4)
                .executeCoordinated(
                        promptFor("d1", "unsupported", "{}"),
                        responseFor("d1", "unsupported", "{}"),
                        new ToolDispatchContext(
                                "session", "turn", null, null,
                                new AgentRunBudget(
                                        new AgentRunPolicy(4, 2, 4, 4, 4, 60_000),
                                        System.nanoTime()),
                                new ToolExecutionDescriptorResolver(List.of(unsupported))));
        assertThat(deadline.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.DEADLINE_FAILURE);
        assertThat(deadlineDispatches).hasValue(0);

        AtomicInteger repeatedDispatches = new AtomicInteger();
        ToolCallback readOnly = describedCallback(
                "webSearch", "unexpected", repeatedDispatches, ToolEffectClass.READ_ONLY);
        RecordingLedgerPort ledger = new RecordingLedgerPort();
        ledger.preloadPrepared("dispatch:v1:" + sha256(
                "turn\0webSearch\0" + sha256("{\"q\":\"same\"}")));
        AgentRunBudget repeatedBudget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 4, 4, 4, 60_000), System.nanoTime());
        var repeated = new AgentToolExecutionCoordinator(List.of(readOnly), 4)
                .executeCoordinated(
                        promptFor("r1", "webSearch", "{\"q\":\"same\"}"),
                        responseFor("r1", "webSearch", "{\"q\":\"same\"}"),
                        new ToolDispatchContext(
                                "session", "turn", null, ledger, repeatedBudget,
                                new ToolExecutionDescriptorResolver(List.of(readOnly))));
        assertThat(repeated.outcomes().get(0).code())
                .isEqualTo(ToolCallOutcome.Code.REPEATED_CALL_BLOCKED);
        assertThat(repeatedDispatches).hasValue(0);
        assertThat(repeatedBudget.getActualDispatchesConsumed()).isZero();
    }

    @Test
    void springToolRetrievalFailureProducesTypedRetryableFailure() {
        ToolCallOutcome outcome = ToolCallOutcome.classify(
                "call-1", "Contract retrieval failed: DEPENDENCY_FAILURE");

        assertThat(outcome.code()).isEqualTo(ToolCallOutcome.Code.CALLBACK_FAILURE);
        assertThat(outcome.safeReasonCode())
                .isEqualTo("TOOL_RETRIEVAL_DEPENDENCY_FAILURE");
        assertThat(outcome.retryable("Contract retrieval failed: DEPENDENCY_FAILURE")).isTrue();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private static ToolCallback stubCallback(String name, String result, AtomicInteger dispatchCount, boolean readOnly) {
        ToolDefinition def = ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return def;
            }

            @Override
            public String call(String toolInput) {
                dispatchCount.incrementAndGet();
                return result;
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return call(toolInput);
            }
        };
    }

    private static ToolCallback describedCallback(String name, String result,
                                                   AtomicInteger dispatchCount,
                                                   ToolEffectClass effectClass) {
        return describedCallback(name, result, dispatchCount, effectClass, 0);
    }

    private static ToolCallback describedCallback(String name, String result,
                                                   AtomicInteger dispatchCount,
                                                   ToolEffectClass effectClass,
                                                   int perRunDispatchCap) {
        ToolCallback delegate = stubCallback(name, result, dispatchCount, effectClass == ToolEffectClass.READ_ONLY);
        return new DescribedToolCallback(delegate, new ToolExecutionDescriptor(
                name, effectClass, DeadlineMode.ENFORCED, false, perRunDispatchCap));
    }

    private static TurnExecutionContract approvedContinuation(
            String approvalId,
            ToolExecutionDescriptor descriptor,
            String taskId,
            int taskIndex) {
        TurnExecutionContract base = ContractTestSupport.contract("approved action");
        ApprovedToolProposal approved = new ApprovedToolProposal(
                approvalId,
                descriptor.callbackName(),
                "{}",
                sha256("{}"),
                descriptor.stableHash(),
                "policy-v2",
                TurnExecutionContract.VERSION);
        ToolPolicy tools = new ToolPolicy(
                base.tools().allowedTools(),
                base.tools().retrievalVisible(),
                approved,
                taskId,
                taskIndex,
                null,
                null);
        return new TurnExecutionContract(
                base.version(), base.taskPlan(), base.clarification(), tools,
                base.memory(), base.answer(), base.ordering());
    }

    private static Prompt promptFor(String id, String name, String arguments) {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        id, "function", name, arguments)))
                .build();
        return Prompt.builder().messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false).build())
                .build();
    }

    private static ChatResponse responseFor(String id, String name, String arguments) {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        id, "function", name, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    static class RecordingApprovalPort implements ToolApprovalPort {
        int stagedCount;
        ToolApprovalRequest lastRequest;

        @Override
        public ToolApprovalChallenge stageProposal(ToolApprovalRequest request) {
            stagedCount++;
            lastRequest = request;
            return new ToolApprovalChallenge("appr-1", request.toolName(), request.rawArguments(),
                    sha256(request.rawArguments()), "{}", null);
        }
    }

    private static AgentRunPolicy policyWithTinyBudget() {
        return new AgentRunPolicy(1, 1, 1, 1, 1, 60_000L);
    }

    private static String sha256(String text) {
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(d.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "x";
        }
    }

    /** 记录 ledger 调用次数与终态的测试替身。 */
    static class RecordingLedgerPort implements ToolExecutionLedgerPort {
        int prepareCount;
        int tryDispatchCount;
        int commitTerminalCount;
        String lastTerminalState;
        String lastPreparedKey;
        boolean retryEnabled;
        boolean failRetryDispatch;
        boolean advanceRetryToTerminal;
        Runnable afterPrepareRetry = () -> { };
        private final Map<String, JournalEntry> rows = new HashMap<>();
        private final Map<String, ToolResponseMessage.ToolResponse> committedResponses = new HashMap<>();

        @Override
        public Optional<JournalEntry> prepare(JournalEntry entry) {
            prepareCount++;
            lastPreparedKey = entry.executionKey();
            if (rows.containsKey(entry.executionKey())) {
                return Optional.empty();
            }
            rows.put(entry.executionKey(), entry);
            return Optional.of(entry);
        }

        @Override
        public boolean tryDispatch(String executionKey, String expectedState, int attempt, LocalDateTime dispatchedAt) {
            tryDispatchCount++;
            JournalEntry entry = rows.get(executionKey);
            if (entry == null || !expectedState.equals(entry.state()) || attempt != entry.attempt()) {
                return false;
            }
            if (attempt == 2 && (failRetryDispatch || advanceRetryToTerminal)) {
                if (advanceRetryToTerminal) {
                    rows.put(executionKey, new JournalEntry(
                            entry.id(), entry.executionKey(), entry.sessionId(), entry.turnId(),
                            entry.approvalId(), entry.assistantMessageId(), entry.toolCallId(),
                            entry.toolName(), entry.argumentHash(), entry.effectClass(), 2,
                            "SUCCEEDED", null, "advanced-message", "advanced-hash",
                            dispatchedAt, entry.callDeadlineMs(), entry.createdAt(), LocalDateTime.now()));
                    committedResponses.put(executionKey, new ToolResponseMessage.ToolResponse(
                            entry.toolCallId(), entry.toolName(), "advanced-result"));
                }
                return false;
            }
            rows.put(executionKey, new JournalEntry(
                    entry.id(), entry.executionKey(), entry.sessionId(), entry.turnId(), entry.approvalId(),
                    entry.assistantMessageId(), entry.toolCallId(), entry.toolName(), entry.argumentHash(),
                    entry.effectClass(), attempt, "DISPATCHING", entry.safeErrorCode(),
                    entry.responseMessageId(), entry.responseHash(), dispatchedAt,
                    entry.callDeadlineMs(), entry.createdAt(), LocalDateTime.now()));
            return true;
        }

        @Override
        public boolean prepareRetry(
                String executionKey,
                int expectedAttempt,
                int nextAttempt,
                String safeErrorCode) {
            JournalEntry entry = rows.get(executionKey);
            if (!retryEnabled || entry == null || entry.attempt() != expectedAttempt
                    || !"DISPATCHING".equals(entry.state())) {
                return false;
            }
            rows.put(executionKey, new JournalEntry(
                    entry.id(), entry.executionKey(), entry.sessionId(), entry.turnId(), entry.approvalId(),
                    entry.assistantMessageId(), entry.toolCallId(), entry.toolName(), entry.argumentHash(),
                    entry.effectClass(), nextAttempt, "PREPARED", safeErrorCode,
                    entry.responseMessageId(), entry.responseHash(), entry.dispatchedAt(),
                    entry.callDeadlineMs(), entry.createdAt(), LocalDateTime.now()));
            afterPrepareRetry.run();
            return true;
        }

        @Override
        public boolean commitTerminal(String executionKey, String expectedState, TerminalUpdate update) {
            commitTerminalCount++;
            lastTerminalState = update.newState();
            JournalEntry e = rows.get(executionKey);
            if (e == null || !expectedState.equals(e.state())
                    || e.attempt() != update.expectedAttempt()) {
                return false;
            }
            rows.put(executionKey, new JournalEntry(
                    e.id(), e.executionKey(), e.sessionId(), e.turnId(), e.approvalId(),
                    e.assistantMessageId(), e.toolCallId(), e.toolName(), e.argumentHash(),
                    e.effectClass(), e.attempt(), update.newState(), update.safeErrorCode(),
                    update.responseMessageId(), update.responseHash(), e.dispatchedAt(),
                    e.callDeadlineMs(), e.createdAt(), LocalDateTime.now()));
            return true;
        }

        @Override
        public PersistedToolResponse commitTerminalResponse(
                String executionKey,
                String expectedState,
                TerminalUpdate update,
                ToolResponseCommitRequest response) {
            if (!commitTerminal(executionKey, expectedState, update)) {
                throw new IllegalStateException("terminal CAS conflict");
            }
            JournalEntry e = rows.get(executionKey);
            String messageId = "message-" + commitTerminalCount;
            rows.put(executionKey, new JournalEntry(
                    e.id(), e.executionKey(), e.sessionId(), e.turnId(), e.approvalId(),
                    e.assistantMessageId(), e.toolCallId(), e.toolName(), e.argumentHash(),
                    e.effectClass(), e.attempt(), e.state(), e.safeErrorCode(),
                    messageId, e.responseHash(), e.dispatchedAt(), e.callDeadlineMs(),
                    e.createdAt(), LocalDateTime.now()));
            committedResponses.put(executionKey, response.response());
            return new PersistedToolResponse(messageId, 1L, response);
        }

        @Override
        public Optional<JournalEntry> findByExecutionKey(String executionKey) {
            return Optional.ofNullable(rows.get(executionKey));
        }

        @Override
        public Optional<ToolResponseMessage.ToolResponse> loadCommittedResponse(String executionKey) {
            return Optional.ofNullable(committedResponses.get(executionKey));
        }

        void preloadSucceeded(String executionKey) {
            preloadSucceeded(executionKey, "c1", "webSearch", "stored-result");
        }

        void preloadSucceeded(String executionKey, String callId, String toolName, String responseData) {
            rows.put(executionKey, new JournalEntry(
                    "id", executionKey, "session-1", "turn-1", null, null, callId, toolName,
                    "h", "READ_ONLY", 1, "SUCCEEDED", null, "message-1", "rh",
                    null, null, null, null));
            committedResponses.put(executionKey,
                    new ToolResponseMessage.ToolResponse(callId, toolName, responseData));
        }

        void preloadPrepared(String executionKey) {
            rows.put(executionKey, new JournalEntry(
                    "id", executionKey, "session", "turn", null, null, "r1", "webSearch",
                    "h", "READ_ONLY", 1, "PREPARED", null, null, null,
                    null, null, null, null));
        }

        JournalEntry row(String executionKey) {
            return rows.get(executionKey);
        }
    }

    static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advanceSeconds(long seconds) {
            instant = instant.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
