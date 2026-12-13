package com.yulong.chatagent.mq.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.core.task.VirtualThreadTaskExecutor;

import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * P4-A2 guard: blocking LLM consumer turns run on virtual threads while the
 * RabbitMQ container keeps owning concurrency, prefetch and manual ack.
 */
class MqRuntimeConfigurationTest {

    private final MqRuntimeConfiguration configuration = new MqRuntimeConfiguration();

    @Test
    void agentRunFactoryUsesVirtualThreadsButKeepsContainerGovernedConsumption() throws Exception {
        ChatAgentMqProperties properties = new ChatAgentMqProperties();
        SimpleRabbitListenerContainerFactoryConfigurer configurer =
                new SimpleRabbitListenerContainerFactoryConfigurer(new RabbitProperties());

        SimpleRabbitListenerContainerFactory factory = configuration.agentRunListenerContainerFactory(
                configurer, mock(ConnectionFactory.class), properties);

        assertThat(readField(factory, "taskExecutor")).isInstanceOf(VirtualThreadTaskExecutor.class);
        assertThat(readField(factory, "acknowledgeMode")).isEqualTo(AcknowledgeMode.MANUAL);
        assertThat(readField(factory, "concurrentConsumers"))
                .isEqualTo(properties.getConsumers().getAgentConcurrency());
        assertThat(readField(factory, "maxConcurrentConsumers"))
                .isEqualTo(properties.getConsumers().getAgentConcurrency());
        assertThat(readField(factory, "prefetchCount"))
                .isEqualTo(properties.getConsumers().getAgentPrefetch());
        assertThat(readField(factory, "defaultRequeueRejected")).isEqualTo(Boolean.FALSE);
    }

    private static Object readField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ex) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
