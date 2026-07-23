package com.yulong.chatagent.agent.runtime;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * ReAct runtime budgets. Provider-level model reasoning switches are configured
 * in chat routing and are independent from the retired runtime.
 */
@Slf4j
@Data
@Component
@ConfigurationProperties(prefix = "chatagent.agent.runtime")
public class AgentRunPolicyProperties {

    private ReactPolicy react = new ReactPolicy();

    @Data
    public static class ReactPolicy {
        private int maxSteps = 20;
        private int maxToolCallsPerStep = 4;
        private int maxTotalToolProposals = 40;
        private int maxTotalToolCalls = 20;
        private int maxTotalLlmCalls = 24;
        private long maxElapsedMs = 300_000L;
    }

    @PostConstruct
    void validate() {
        ReactPolicy policy = react;
        requirePositive("react.maxSteps", policy.getMaxSteps());
        requirePositive("react.maxToolCallsPerStep", policy.getMaxToolCallsPerStep());
        requirePositive("react.maxTotalToolProposals", policy.getMaxTotalToolProposals());
        requirePositive("react.maxTotalToolCalls", policy.getMaxTotalToolCalls());
        requirePositive("react.maxTotalLlmCalls", policy.getMaxTotalLlmCalls());
        requirePositive("react.maxElapsedMs", policy.getMaxElapsedMs());
        log.info("Agent runtime budgets validated: react=[steps={}, toolCallsPerStep={}, "
                        + "toolProposals={}, toolCalls={}, llmCalls={}, elapsedMs={}]",
                policy.getMaxSteps(), policy.getMaxToolCallsPerStep(),
                policy.getMaxTotalToolProposals(), policy.getMaxTotalToolCalls(),
                policy.getMaxTotalLlmCalls(), policy.getMaxElapsedMs());
    }

    private static void requirePositive(String name, int value) {
        if (value <= 0) {
            throw new IllegalStateException(
                    "chatagent.agent.runtime " + name + " must be > 0 but was " + value);
        }
    }

    private static void requirePositive(String name, long value) {
        if (value <= 0L) {
            throw new IllegalStateException(
                    "chatagent.agent.runtime " + name + " must be > 0 but was " + value);
        }
    }
}
