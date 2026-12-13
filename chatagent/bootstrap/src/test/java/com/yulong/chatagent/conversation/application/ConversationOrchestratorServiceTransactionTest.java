package com.yulong.chatagent.conversation.application;

import com.yulong.chatagent.conversation.model.request.CreateChatMessageRequest;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationOrchestratorServiceTransactionTest {

    @Test
    void handleUserTurnShouldNotBeAnnotatedWithTransactional() throws NoSuchMethodException {
        // The entrypoint now relies on two explicit short transactions around an untransacted
        // prepare step; a method-level @Transactional would re-wrap the whole turn again.
        Method method = ConversationOrchestratorService.class
                .getMethod("handleUserTurn", CreateChatMessageRequest.class);

        assertThat(method.isAnnotationPresent(Transactional.class)).isFalse();
    }
}