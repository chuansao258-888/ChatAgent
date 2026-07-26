package com.yulong.chatagent.support.persistence.adapter.conversation;

import com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort;
import com.yulong.chatagent.conversation.application.ChatMessageFacadeService;
import com.yulong.chatagent.conversation.model.response.CreateChatMessageResponse;
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.support.persistence.mapper.ToolExecutionJournalMapper;
import com.yulong.chatagent.support.persistence.entity.ToolExecutionJournal;
import com.yulong.chatagent.conversation.port.ChatMessageRepository;
import com.yulong.chatagent.rag.model.CitationMetadata;
import com.yulong.chatagent.rag.model.RagSourceType;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MyBatisToolExecutionLedgerPortTest {

    @Test
    void committedEvidenceRequiresExactLedgerMessageSessionAndOriginatingTurn() {
        ToolExecutionJournalMapper mapper = mock(ToolExecutionJournalMapper.class);
        ChatMessageRepository repository = mock(ChatMessageRepository.class);
        ToolExecutionJournal journal = new ToolExecutionJournal();
        journal.setExecutionKey("exec-1");
        journal.setState("SUCCEEDED");
        journal.setSessionId("session-1");
        journal.setTurnId("turn-1");
        journal.setResponseMessageId("message-1");
        journal.setToolCallId("call-1");
        journal.setToolName("tool-1");
        journal.setResponseHash(
                com.yulong.chatagent.agent.tools.ToolArgumentCanonicalizer.sha256("ok"));
        CitationMetadata citation = new CitationMetadata(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "document",
                "section", 0, "snippet", 1.0, "RERANK", false);
        ToolResponseMessage.ToolResponse response =
                new ToolResponseMessage.ToolResponse("call-1", "tool-1", "ok");
        ChatMessageDTO message = ChatMessageDTO.builder()
                .sessionId("session-1")
                .turnId("turn-1")
                .role(ChatMessageDTO.RoleType.TOOL)
                .content("ok")
                .metadata(ChatMessageDTO.MetaData.builder()
                        .toolResponse(response)
                        .citations(java.util.List.of(citation))
                        .build())
                .build();
        when(mapper.selectByExecutionKey("exec-1")).thenReturn(journal);
        when(repository.findById("message-1")).thenReturn(message);
        MyBatisToolExecutionLedgerPort port =
                new MyBatisToolExecutionLedgerPort(mapper, mock(ChatMessageFacadeService.class), repository);

        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "session-1", "turn-1"))
                .hasValueSatisfying(evidence -> {
                    assertThat(evidence.response()).isEqualTo(response);
                    assertThat(evidence.citations()).containsExactly(citation);
                });
        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "other-session", "turn-1")).isEmpty();
        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "session-1", "other-turn")).isEmpty();
        assertThat(port.loadCommittedEvidence(
                "exec-1", "other-message", "session-1", "turn-1")).isEmpty();

        journal.setToolCallId("other-call");
        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "session-1", "turn-1")).isEmpty();
        journal.setToolCallId("call-1");
        journal.setToolName("other-tool");
        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "session-1", "turn-1")).isEmpty();
        journal.setToolName("tool-1");
        journal.setResponseHash("wrong-hash");
        assertThat(port.loadCommittedEvidence(
                "exec-1", "message-1", "session-1", "turn-1")).isEmpty();
    }

    @Test
    void atomicCommitUsesPersistedMessageIdAndMatchingAttempt() {
        ToolExecutionJournalMapper mapper = mock(ToolExecutionJournalMapper.class);
        ChatMessageFacadeService messages = mock(ChatMessageFacadeService.class);
        when(messages.createChatMessage(any(ChatMessageDTO.class))).thenReturn(
                CreateChatMessageResponse.builder().chatMessageId("message-1").turnSeq(7L).build());
        when(mapper.casToTerminal("exec-1", "DISPATCHING", "SUCCEEDED", 2,
                "message-1", "response-hash", null)).thenReturn(1);
        MyBatisToolExecutionLedgerPort port = new MyBatisToolExecutionLedgerPort(mapper, messages);

        ToolExecutionLedgerPort.PersistedToolResponse persisted = port.commitTerminalResponse(
                "exec-1", "DISPATCHING",
                new ToolExecutionLedgerPort.TerminalUpdate(
                        "SUCCEEDED", null, "response-hash", null, 2),
                request());

        assertThat(persisted.messageId()).isEqualTo("message-1");
        assertThat(persisted.turnSeq()).isEqualTo(7L);
        verify(mapper).casToTerminal("exec-1", "DISPATCHING", "SUCCEEDED", 2,
                "message-1", "response-hash", null);
    }

    @Test
    void terminalCasConflictFailsTheTransactionBoundary() {
        ToolExecutionJournalMapper mapper = mock(ToolExecutionJournalMapper.class);
        ChatMessageFacadeService messages = mock(ChatMessageFacadeService.class);
        when(messages.createChatMessage(any(ChatMessageDTO.class))).thenReturn(
                CreateChatMessageResponse.builder().chatMessageId("message-1").turnSeq(7L).build());
        when(mapper.casToTerminal(anyString(), anyString(), anyString(), anyInt(),
                anyString(), anyString(), nullable(String.class))).thenReturn(0);
        MyBatisToolExecutionLedgerPort port = new MyBatisToolExecutionLedgerPort(mapper, messages);

        assertThatThrownBy(() -> port.commitTerminalResponse(
                "exec-1", "DISPATCHING",
                new ToolExecutionLedgerPort.TerminalUpdate(
                        "SUCCEEDED", null, "response-hash", null, 1),
                request()))
                .isInstanceOf(MyBatisToolExecutionLedgerPort.ToolTerminalCommitConflictException.class);
    }

    private static ToolExecutionLedgerPort.ToolResponseCommitRequest request() {
        return new ToolExecutionLedgerPort.ToolResponseCommitRequest(
                "session-1", "turn-1",
                new ToolResponseMessage.ToolResponse("call-1", "tool-1", "ok"));
    }
}
