package com.yulong.chatagent.ratelimit.capacity;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Offline BP01 negatives for the shared container-validation helpers of
 * {@link AgentRunCapacityLimiterRedisFailureIT}. Pure JVM: no Docker, no network,
 * no limiter mocks.
 */
class AgentRunFailureIsolationTest {

    private static final String FULL_ID = "0123456789abcdef".repeat(4);

    @Test
    void containerIdMustBeFullLowercaseHex() {
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT.validateContainerId(FULL_ID))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT.validateContainerId(null))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT.validateContainerId("  "))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateContainerId(FULL_ID.substring(0, 63)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("full 64-char lowercase hex id");
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateContainerId(FULL_ID.toUpperCase()))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateContainerId("z".repeat(64)))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void dockerEndpointMustBeLocalUnixOrNpipeOnly() {
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT.validateLocalDockerEndpoint(null))
                .as("unset DOCKER_HOST means the default local daemon")
                .doesNotThrowAnyException();
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT.validateLocalDockerEndpoint(" "))
                .doesNotThrowAnyException();
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateLocalDockerEndpoint("unix:///var/run/docker.sock"))
                .doesNotThrowAnyException();
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateLocalDockerEndpoint("npipe:////./pipe/docker_engine"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateLocalDockerEndpoint("tcp://10.0.0.5:2375"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("rejected");
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateLocalDockerEndpoint("tcp://127.0.0.1:2375"))
                .as("even loopback tcp is a remote transport override and must be rejected")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateLocalDockerEndpoint("ssh://user@build-host"))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void composeLabelsMustMatchLoadTestProjectAndRedisService() {
        assertThatCode(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateComposeLabels("chatagent-loadtest", "redis"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateComposeLabels("other-project", "redis"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("chatagent-loadtest");
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateComposeLabels("chatagent-loadtest", "postgres"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("redis service");
        assertThatThrownBy(() -> AgentRunCapacityLimiterRedisFailureIT
                .validateComposeLabels("", ""))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void portsMustBindOnly6379TcpExclusivelyToLoopback6379() {
        assertThatCode(() -> validatePorts(
                "{\"6379/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"6379\"}]}"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> validatePorts("{}"))
                .as("container without the 6379/tcp binding must be rejected")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts(
                "{\"6379/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"6379\"}]}"))
                .as("a wildcard host binding exposes redis beyond loopback")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts(
                "{\"6379/tcp\":[{\"HostIp\":\"127.0.0.2\",\"HostPort\":\"6379\"}]}"))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts(
                "{\"6379/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"16379\"}]}"))
                .as("host port must be exclusively 6379, not a random published port")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts(
                "{\"6379/tcp\":["
                        + "{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"6379\"},"
                        + "{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"6380\"}]}"))
                .as("multiple bindings for one container port are ambiguous and rejected")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts("{\"6379/tcp\":null}"))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts(
                "{\"6379/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"6379\"}],"
                        + "\"15432/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"15432\"}]}"))
                .as("any additional published port means this is not the isolated redis container")
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> validatePorts("<html>404 not found</html>"))
                .as("non-JSON output must not pass validation")
                .isInstanceOf(IOException.class);
    }

    private static void validatePorts(String portsJson) throws IOException {
        AgentRunCapacityLimiterRedisFailureIT.validatePortsBinding(portsJson, FULL_ID);
    }
}
