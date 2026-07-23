package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.AgentToolExecutionCoordinator;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TaskToolScopeMode;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.DeadlineMode;
import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TaskToolScopeTest {

    @Test
    void shouldExposeOnlyCurrentTaskOwnerAndHideAllToolsDuringFinalSynthesis() {
        ToolCallback mailCallback = described("sendMail", "MailTool");
        ToolCallback calendarCallback = described("bookMeeting", "CalendarTool");
        TurnTask task = new TurnTask(
                "T1", "notify finance", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION,
                null, List.of(),
                new TaskToolPolicy(List.of("MailTool"), TaskToolScopeMode.STRICT_TOOL_ONLY),
                List.of());

        assertThat(ReactRuntimeEngine.scopeCallbacks(
                List.of(mailCallback, calendarCallback), task, false))
                .containsExactly(mailCallback);
        assertThat(ReactRuntimeEngine.scopeCallbacks(
                List.of(mailCallback, calendarCallback), task, true))
                .isEmpty();
    }

    @Test
    void shouldKeepDisjointToolTasksDisjoint() {
        ToolCallback mailCallback = described("sendMail", "MailTool");
        ToolCallback calendarCallback = described("bookMeeting", "CalendarTool");
        TurnTask mailTask = toolTask("T1", "MailTool");
        TurnTask calendarTask = toolTask("T2", "CalendarTool");

        assertThat(ReactRuntimeEngine.scopeCallbacks(
                List.of(mailCallback, calendarCallback), mailTask, false))
                .containsExactly(mailCallback)
                .doesNotContain(calendarCallback);
        assertThat(ReactRuntimeEngine.scopeCallbacks(
                List.of(mailCallback, calendarCallback), calendarTask, false))
                .containsExactly(calendarCallback)
                .doesNotContain(mailCallback);
    }

    @Test
    void unauthorizedCallShouldFailClosedBeforeExternalDispatch() {
        AtomicInteger dispatchCount = new AtomicInteger();
        ToolCallback mailCallback = described("sendMail", "MailTool", dispatchCount);
        TurnTask calendarTask = toolTask("T2", "CalendarTool");
        List<ToolCallback> scoped = ReactRuntimeEngine.scopeCallbacks(
                List.of(mailCallback), calendarTask, false);
        AgentToolExecutionCoordinator coordinator = new AgentToolExecutionCoordinator(scoped);
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        "call-1", "function", "sendMail", "{}")))
                .build();
        Prompt prompt = Prompt.builder()
                .messages(List.of(assistant))
                .chatOptions(DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false).build())
                .build();

        var result = coordinator.execute(
                prompt, new ChatResponse(List.of(new Generation(assistant))));
        ToolResponseMessage response = (ToolResponseMessage) result.conversationHistory()
                .get(result.conversationHistory().size() - 1);

        assertThat(dispatchCount.get()).isZero();
        assertThat(response.getResponses().get(0).responseData()).isEqualTo("TOOL_CALLBACK_FAILURE");
    }

    private TurnTask toolTask(String taskId, String allowedTool) {
        return new TurnTask(
                taskId, "act", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION,
                null, List.of(),
                new TaskToolPolicy(List.of(allowedTool), TaskToolScopeMode.STRICT_TOOL_ONLY),
                List.of());
    }

    private ToolCallback described(String callbackName, String ownerName) {
        return described(callbackName, ownerName, new AtomicInteger());
    }

    private ToolCallback described(String callbackName,
                                   String ownerName,
                                   AtomicInteger dispatchCount) {
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name(callbackName).description(callbackName).inputSchema("{}").build());
        when(delegate.call(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(ignored -> {
                    dispatchCount.incrementAndGet();
                    return "dispatched";
                });
        return new DescribedToolCallback(
                delegate,
                new ToolExecutionDescriptor(
                        callbackName, ToolEffectClass.UNKNOWN,
                        DeadlineMode.UNSUPPORTED, false, 0, true),
                ownerName);
    }
}
