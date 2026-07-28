package com.yulong.chatagent.conversation.event;

import com.yulong.chatagent.mq.config.ChatAgentMqProperties;
import com.yulong.chatagent.mq.outbox.OutboxEventPublisher;
import com.yulong.chatagent.mq.support.MqMessageIdentity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class MqChatEventDispatcherTest {
    @Test
    void shouldReuseClarificationDispatchIdentityAcrossDifferentRetryTurns() {
        OutboxEventPublisher publisher = mock(OutboxEventPublisher.class);
        MqChatEventDispatcher dispatcher =
                new MqChatEventDispatcher(publisher, new ChatAgentMqProperties());

        dispatcher.dispatch(event("turn-1", "dispatch-stable"));
        dispatcher.dispatch(event("turn-2", "dispatch-stable"));

        ArgumentCaptor<MqMessageIdentity> identities =
                ArgumentCaptor.forClass(MqMessageIdentity.class);
        verify(publisher, times(2)).publish(
                anyString(), anyString(), anyString(), any(), identities.capture());
        assertThat(identities.getAllValues()).extracting(MqMessageIdentity::idempotencyKey)
                .containsOnly("session:clarification:dispatch-stable");
    }

    @Test
    void shouldKeepTheExistingSessionTurnIdentityForOrdinaryDispatch() {
        OutboxEventPublisher publisher = mock(OutboxEventPublisher.class);
        MqChatEventDispatcher dispatcher =
                new MqChatEventDispatcher(publisher, new ChatAgentMqProperties());

        dispatcher.dispatch(event("turn-1", null));

        ArgumentCaptor<MqMessageIdentity> identity =
                ArgumentCaptor.forClass(MqMessageIdentity.class);
        verify(publisher).publish(anyString(), anyString(), anyString(), any(), identity.capture());
        assertThat(identity.getValue().idempotencyKey()).isEqualTo("session:turn-1");
    }

    private ChatEvent event(String turnId, String dispatchKey) {
        return new ChatEvent("agent", "session", turnId, 1L, "message", "reply",
                0, "user", null, dispatchKey);
    }
}
