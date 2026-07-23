package com.yulong.chatagent.agent.runtime;

/**
 * Immutable ReAct run-policy snapshot.
 */
public class AgentRunPolicy {

    private final int maxSteps;
    private final int maxToolCallsPerStep;
    private final int maxTotalToolCalls;
    private final int maxTotalLlmCalls;
    private final int maxTotalToolProposals;
    private final long maxElapsedMs;

    public AgentRunPolicy(int maxSteps, int maxToolCallsPerStep) {
        this(maxSteps, maxToolCallsPerStep, 0, 0, 0, 0L);
    }

    public AgentRunPolicy(int maxSteps,
                          int maxToolCallsPerStep,
                          int maxTotalToolCalls,
                          int maxTotalLlmCalls,
                          int maxTotalToolProposals,
                          long maxElapsedMs) {
        this.maxSteps = maxSteps;
        this.maxToolCallsPerStep = maxToolCallsPerStep;
        this.maxTotalToolCalls = maxTotalToolCalls;
        this.maxTotalLlmCalls = maxTotalLlmCalls;
        this.maxTotalToolProposals = maxTotalToolProposals;
        this.maxElapsedMs = maxElapsedMs;
    }

    public static AgentRunPolicy react(AgentRunPolicyProperties properties) {
        AgentRunPolicyProperties effective = properties == null
                ? new AgentRunPolicyProperties() : properties;
        AgentRunPolicyProperties.ReactPolicy react = effective.getReact();
        return new AgentRunPolicy(
                react.getMaxSteps(),
                react.getMaxToolCallsPerStep(),
                react.getMaxTotalToolCalls(),
                react.getMaxTotalLlmCalls(),
                react.getMaxTotalToolProposals(),
                react.getMaxElapsedMs()
        );
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public int getMaxToolCallsPerStep() {
        return maxToolCallsPerStep;
    }

    public int getMaxTotalToolCalls() {
        return maxTotalToolCalls;
    }

    public int getMaxTotalLlmCalls() {
        return maxTotalLlmCalls;
    }

    public int getMaxTotalToolProposals() {
        return maxTotalToolProposals;
    }

    public long getMaxElapsedMs() {
        return maxElapsedMs;
    }
}
