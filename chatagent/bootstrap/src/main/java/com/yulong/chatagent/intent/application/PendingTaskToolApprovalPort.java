package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.tools.ToolApprovalChallenge;
import com.yulong.chatagent.agent.tools.ToolApprovalChallengeBuilder;
import com.yulong.chatagent.agent.tools.ToolApprovalPort;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Stages runtime approvals in their own v2 state and Redis namespace. */
@Component
public class PendingTaskToolApprovalPort implements ToolApprovalPort {

    private final PendingToolApprovalStore pendingStore;
    private final ToolApprovalChallengeBuilder challengeBuilder;
    private final ObjectMapper objectMapper;

    public PendingTaskToolApprovalPort(PendingToolApprovalStore pendingStore, ObjectMapper objectMapper) {
        this.pendingStore = pendingStore;
        this.challengeBuilder = new ToolApprovalChallengeBuilder(objectMapper);
        this.objectMapper = objectMapper;
    }

    @Override
    public ToolApprovalChallenge stageProposal(ToolApprovalRequest request) {
        String approvalId = "appr-" + UUID.randomUUID();
        ToolApprovalChallenge challenge = challengeBuilder.build(
                approvalId, request.toolName(), request.rawArguments());
        if (!challenge.isAcceptable()) {
            return challenge;
        }
        pendingStore.save(new PendingToolApproval(
                PendingToolApproval.VERSION,
                request.sessionId(),
                request.turnId(),
                request.taskId(),
                request.taskIndex(),
                challenge.approvalId(),
                challenge.toolName(),
                challenge.canonicalArguments(),
                challenge.argumentHash(),
                request.descriptorHash(),
                request.policyVersion(),
                request.contractVersion(),
                challenge.safePreview(),
                null,
                null,
                false,
                request.continuation(),
                planHash(request),
                request.budgetSnapshot(),
                List.of()));
        return challenge;
    }

    private String planHash(ToolApprovalRequest request) {
        try {
            byte[] bytes = objectMapper.writeValueAsString(request.continuation())
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize approval continuation", exception);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
