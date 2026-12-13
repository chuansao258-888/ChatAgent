package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.KnowledgeBaseDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies P3-07: the session asset summary must not re-read chat_session when the caller
 * already knows the session's agent binding.
 */
@ExtendWith(MockitoExtension.class)
class AgentSessionFileSummaryResolverTest {

    private static final String SESSION_ID = "session-1";
    private static final String AGENT_ID = "agent-1";

    @Mock
    private ChatSessionFileRepository chatSessionFileRepository;

    @Mock
    private ChatSessionRepository chatSessionRepository;

    @Mock
    private AgentKnowledgeBaseRepository agentKnowledgeBaseRepository;

    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;

    private AgentSessionFileSummaryResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new AgentSessionFileSummaryResolver(
                chatSessionFileRepository, chatSessionRepository,
                agentKnowledgeBaseRepository, knowledgeBaseRepository);
    }

    @Test
    void shouldResolveFilesAndActiveKnowledgeBasesWithoutSessionLookupWhenAgentIdProvided() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of(
                ChatSessionFileDTO.builder()
                        .id("file-1").sessionId(SESSION_ID).originalFilename("spec.pdf").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId(AGENT_ID))
                .thenReturn(List.of("kb-active", "kb-retired"));
        when(knowledgeBaseRepository.findByIds(List.of("kb-active", "kb-retired"))).thenReturn(List.of(
                KnowledgeBaseDTO.builder().id("kb-active").name("Orders").status("ACTIVE").build(),
                KnowledgeBaseDTO.builder().id("kb-retired").name("Retired").status("INACTIVE").build()));

        String summary = resolver.resolveForSession(SESSION_ID, AGENT_ID);

        assertThat(summary).isEqualTo(
                "Attached session files: spec.pdf; Bound knowledge bases: Orders");
        verify(chatSessionRepository, never()).findById(anyString());
    }

    @Test
    void shouldKeepFileSummaryWithoutKnowledgeBasesWhenAgentHasNoBindings() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of(
                ChatSessionFileDTO.builder()
                        .id("file-1").sessionId(SESSION_ID).filename("notes.txt").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId(AGENT_ID)).thenReturn(List.of());

        String summary = resolver.resolveForSession(SESSION_ID, AGENT_ID);

        assertThat(summary).isEqualTo("Attached session files: notes.txt");
        verify(chatSessionRepository, never()).findById(anyString());
    }

    @Test
    void shouldFallBackToSessionLookupWhenAgentIdIsNullOrBlank() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of());
        when(chatSessionRepository.findById(SESSION_ID)).thenReturn(
                ChatSessionDTO.builder().id(SESSION_ID).agentId(AGENT_ID).build());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId(AGENT_ID))
                .thenReturn(List.of("kb-active"));
        when(knowledgeBaseRepository.findByIds(List.of("kb-active"))).thenReturn(List.of(
                KnowledgeBaseDTO.builder().id("kb-active").name("Orders").status("ACTIVE").build()));

        assertThat(resolver.resolveForSession(SESSION_ID, null)).isEqualTo("Bound knowledge bases: Orders");
        assertThat(resolver.resolveForSession(SESSION_ID, " ")).isEqualTo("Bound knowledge bases: Orders");
        verify(chatSessionRepository, times(2)).findById(SESSION_ID);
    }

    @Test
    void shouldStillResolveFromSessionWhenLegacySignatureIsUsed() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of());
        when(chatSessionRepository.findById(SESSION_ID)).thenReturn(
                ChatSessionDTO.builder().id(SESSION_ID).agentId(AGENT_ID).build());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId(AGENT_ID))
                .thenReturn(List.of("kb-active"));
        when(knowledgeBaseRepository.findByIds(List.of("kb-active"))).thenReturn(List.of(
                KnowledgeBaseDTO.builder().id("kb-active").name("Orders").status("ACTIVE").build()));

        assertThat(resolver.resolveForSession(SESSION_ID)).isEqualTo("Bound knowledge bases: Orders");
        verify(chatSessionRepository).findById(SESSION_ID);
    }

    @Test
    void shouldReturnNoMaterialsMessageWhenSessionIsMissingAndAgentIdAbsent() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of());
        when(chatSessionRepository.findById(SESSION_ID)).thenReturn(null);

        assertThat(resolver.resolveForSession(SESSION_ID))
                .isEqualTo("No attached session files or bound knowledge bases available");
        verify(agentKnowledgeBaseRepository, never()).findKnowledgeBaseIdsByAgentId(any());
    }

    @Test
    void shouldReturnNoMaterialsMessageWhenSessionHasNoAgentBinding() {
        when(chatSessionFileRepository.findBySessionId(SESSION_ID)).thenReturn(List.of());
        when(chatSessionRepository.findById(SESSION_ID)).thenReturn(
                ChatSessionDTO.builder().id(SESSION_ID).build());

        assertThat(resolver.resolveForSession(SESSION_ID))
                .isEqualTo("No attached session files or bound knowledge bases available");
        verify(agentKnowledgeBaseRepository, never()).findKnowledgeBaseIdsByAgentId(any());
    }
}