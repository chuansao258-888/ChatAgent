package com.yulong.chatagent.conversation.controller;

import com.yulong.chatagent.conversation.application.ChatMessageFacadeService;
import com.yulong.chatagent.conversation.application.ConversationOrchestratorService;
import com.yulong.chatagent.conversation.application.SessionConcurrencyGuard;
import com.yulong.chatagent.conversation.model.request.CreateChatMessageRequest;
import com.yulong.chatagent.conversation.model.response.CreateChatMessageResponse;
import com.yulong.chatagent.exception.SessionConflictException;
import com.yulong.chatagent.exception.GlobalExceptionHandler;
import com.yulong.chatagent.ratelimit.entry.EntryRateLimiter;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.trace.TraceContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatMessageControllerTest {

    @AfterEach
    void clearTrace() {
        TraceContext.clear();
    }

    @Test
    void createChatMessageShouldStopAtSessionConflict() {
        ChatMessageFacadeService chatMessageFacadeService = mock(ChatMessageFacadeService.class);
        ConversationOrchestratorService conversationOrchestratorService = mock(ConversationOrchestratorService.class);
        SessionConcurrencyGuard sessionConcurrencyGuard = mock(SessionConcurrencyGuard.class);
        EntryRateLimiter entryRateLimiter = mock(EntryRateLimiter.class);
        HttpServletRequest httpRequest = mock(HttpServletRequest.class);
        ChatMessageController subject = new ChatMessageController(
                chatMessageFacadeService,
                conversationOrchestratorService,
                sessionConcurrencyGuard,
                entryRateLimiter
        );

        CreateChatMessageRequest request = CreateChatMessageRequest.builder()
                .sessionId("session-1")
                .turnId("123e4567-e89b-12d3-a456-426614174000")
                .role(ChatMessageDTO.RoleType.USER)
                .content("hello")
                .build();

        when(sessionConcurrencyGuard.acquire("session-1"))
                .thenThrow(new SessionConflictException("Another request is already starting a turn for this session"));

        assertThatThrownBy(() -> subject.createChatMessage(request, httpRequest))
                .isInstanceOf(SessionConflictException.class);

        verifyNoInteractions(conversationOrchestratorService);
    }

    @Test
    void retiredExecutionModeReturnsExact400BeforeTurnSideEffects() throws Exception {
        ChatMessageFacadeService messages = mock(ChatMessageFacadeService.class);
        ConversationOrchestratorService orchestrator = mock(ConversationOrchestratorService.class);
        SessionConcurrencyGuard guard = mock(SessionConcurrencyGuard.class);
        EntryRateLimiter limiter = mock(EntryRateLimiter.class);
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ChatMessageController(messages, orchestrator, guard, limiter))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        TraceContext.setTraceId("trace-phase-01");

        mockMvc.perform(post("/api/chat-messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "session-1",
                                  "turnId": "123e4567-e89b-12d3-a456-426614174000",
                                  "role": "user",
                                  "content": "hello",
                                  "executionMode": "DEEPTHINK"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(
                        "CHAT_REQUEST_RETIRED_FIELD: request field 'executionMode' is retired"))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").value("trace-phase-01"));

        verifyNoInteractions(messages, orchestrator, guard, limiter);
    }

    @Test
    void nonRetiredUnknownFieldRemainsIgnored() throws Exception {
        ChatMessageFacadeService messages = mock(ChatMessageFacadeService.class);
        ConversationOrchestratorService orchestrator = mock(ConversationOrchestratorService.class);
        SessionConcurrencyGuard guard = mock(SessionConcurrencyGuard.class);
        EntryRateLimiter limiter = mock(EntryRateLimiter.class);
        SessionConcurrencyGuard.SessionLock lock = mock(SessionConcurrencyGuard.SessionLock.class);
        when(guard.acquire("session-1")).thenReturn(lock);
        when(orchestrator.handleUserTurn(any(CreateChatMessageRequest.class)))
                .thenReturn(CreateChatMessageResponse.builder()
                        .chatMessageId("message-1")
                        .turnId("123e4567-e89b-12d3-a456-426614174000")
                        .build());
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ChatMessageController(messages, orchestrator, guard, limiter))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(post("/api/chat-messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "session-1",
                                  "turnId": "123e4567-e89b-12d3-a456-426614174000",
                                  "role": "user",
                                  "content": "hello",
                                  "futureClientHint": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(orchestrator).handleUserTurn(any(CreateChatMessageRequest.class));
    }

    @Test
    void tombstoneMarkerPropertyRemainsIgnored() throws Exception {
        ChatMessageFacadeService messages = mock(ChatMessageFacadeService.class);
        ConversationOrchestratorService orchestrator = mock(ConversationOrchestratorService.class);
        SessionConcurrencyGuard guard = mock(SessionConcurrencyGuard.class);
        EntryRateLimiter limiter = mock(EntryRateLimiter.class);
        SessionConcurrencyGuard.SessionLock lock = mock(SessionConcurrencyGuard.SessionLock.class);
        when(guard.acquire("session-1")).thenReturn(lock);
        when(orchestrator.handleUserTurn(any(CreateChatMessageRequest.class)))
                .thenReturn(CreateChatMessageResponse.builder()
                        .chatMessageId("message-1")
                        .turnId("123e4567-e89b-12d3-a456-426614174000")
                        .build());
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ChatMessageController(messages, orchestrator, guard, limiter))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(post("/api/chat-messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "session-1",
                                  "turnId": "123e4567-e89b-12d3-a456-426614174000",
                                  "role": "user",
                                  "content": "hello",
                                  "retiredExecutionModePresent": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(orchestrator).handleUserTurn(any(CreateChatMessageRequest.class));
    }
}
