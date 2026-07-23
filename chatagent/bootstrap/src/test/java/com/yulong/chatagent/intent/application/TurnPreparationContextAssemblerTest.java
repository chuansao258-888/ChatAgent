package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.support.dto.ChatMessageDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TurnPreparationContextAssemblerTest {

    @Test
    void shouldExcludeCurrentSystemAndToolMessages() {
        IntentPolicyProperties properties = new IntentPolicyProperties();
        TurnPreparationContextAssembler assembler = new TurnPreparationContextAssembler(properties);
        List<ChatMessageDTO> history = List.of(
                message("u1", "t1", 1L, ChatMessageDTO.RoleType.USER, "visible question", true),
                message("a1", "t1", 2L, ChatMessageDTO.RoleType.ASSISTANT, "visible answer", true),
                message("s1", "t0", 4L, ChatMessageDTO.RoleType.SYSTEM, "system prompt", true),
                message("tool", "t0", 5L, ChatMessageDTO.RoleType.TOOL, "raw tool result", true),
                message("current", "t2", 6L, ChatMessageDTO.RoleType.USER, "current input", false)
        );

        TurnPreparationContext context = assembler.assemble(
                "agent", "session", "current input", "current", history, "assets");

        assertThat(context.recentVisibleTurns()).extracting(IntentUnderstandingRequest.RecentTurn::text)
                .containsExactly("visible question", "visible answer")
                .doesNotContain("system prompt", "raw tool result", "current input");
    }

    @Test
    void shouldKeepNewestConfiguredTurnsAndTruncateOldestCharacters() {
        IntentPolicyProperties properties = new IntentPolicyProperties();
        properties.setRecentContextTurns(2);
        properties.setRecentContextMaxChars(12);
        TurnPreparationContextAssembler assembler = new TurnPreparationContextAssembler(properties);
        List<ChatMessageDTO> history = List.of(
                message("u1", "t1", 1L, ChatMessageDTO.RoleType.USER, "old-old", true),
                message("a1", "t1", 2L, ChatMessageDTO.RoleType.ASSISTANT, "old-answer", true),
                message("u2", "t2", 3L, ChatMessageDTO.RoleType.USER, "middle", true),
                message("a2", "t2", 4L, ChatMessageDTO.RoleType.ASSISTANT, "answer", true),
                message("u3", "t3", 5L, ChatMessageDTO.RoleType.USER, "newest", true),
                message("a3", "t3", 6L, ChatMessageDTO.RoleType.ASSISTANT, "reply", true)
        );

        TurnPreparationContext context = assembler.assemble(
                "agent", "session", "next", "current", history, null);

        assertThat(context.contextTruncated()).isTrue();
        assertThat(context.recentVisibleTurns()).extracting(IntentUnderstandingRequest.RecentTurn::text)
                .doesNotContain("old-old", "old-answer");
        assertThat(context.recentVisibleTurns().stream().mapToInt(turn -> turn.text().length()).sum())
                .isLessThanOrEqualTo(12);
    }

    private ChatMessageDTO message(String id, String turnId, Long seq,
                                   ChatMessageDTO.RoleType role, String content,
                                   boolean completed) {
        return ChatMessageDTO.builder()
                .id(id).turnId(turnId).seqNo(seq).role(role).content(content)
                .turnCompleted(completed)
                .build();
    }
}
