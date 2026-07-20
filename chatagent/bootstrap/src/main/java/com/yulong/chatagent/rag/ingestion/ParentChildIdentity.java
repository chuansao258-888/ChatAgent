package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.model.RagSourceType;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Deterministic Parent/Child identity and ingestion-revision helpers.
 *
 * <p>Identities are SHA-256 derived so a retry of the same revision over identical
 * parser output produces byte-identical {@code parentId}/{@code childId} values. This
 * keeps SQL unique constraints and Milvus primary keys stable across replays and lets
 * stale-revision cleanup be idempotent.</p>
 *
 * <p>Per the plan, this code belongs to the RAG shared identity surface; it must not
 * depend on MQ, persistence or vector-store internals.</p>
 */
public final class ParentChildIdentity {

    /** Code-owned pipeline version baked into every ingestion revision. */
    public static final String PIPELINE_VERSION = "rag-parent-child-v1";

    private ParentChildIdentity() {
    }

    /**
     * Computes the deterministic ingestion revision binding file content identity to
     * the code-owned pipeline version.
     *
     * @param contentHash    hex SHA-256 of the stored file bytes (blank-resilient)
     * @param pipelineVersion code-owned pipeline version; when blank, {@link #PIPELINE_VERSION}
     * @return deterministic revision string, never {@code null}
     */
    public static String ingestionRevision(String contentHash, String pipelineVersion) {
        String effectivePipeline = (pipelineVersion == null || pipelineVersion.isBlank())
                ? PIPELINE_VERSION
                : pipelineVersion;
        String effectiveHash = (contentHash == null || contentHash.isBlank()) ? "no-content" : contentHash.trim();
        return "rev:" + effectivePipeline + ":" + effectiveHash;
    }

    /**
     * Computes the deterministic Parent identity per the plan formula.
     */
    public static String parentId(RagSourceType sourceType,
                                  String sourceId,
                                  String documentId,
                                  String ingestionRevision,
                                  int parentOrdinal,
                                  String parentLocator,
                                  String rawParentContent) {
        String input = join(
                sourceType == null ? "" : sourceType.name(),
                nullToEmpty(sourceId),
                nullToEmpty(documentId),
                nullToEmpty(ingestionRevision),
                Integer.toString(parentOrdinal),
                nullToEmpty(parentLocator),
                sha256Hex(rawParentContent)
        );
        return sha256Hex(input);
    }

    /**
     * Computes the deterministic Child identity per the plan formula.
     */
    public static String childId(String parentId,
                                 int childOrdinal,
                                 String childLocator,
                                 String rawChildContent) {
        String input = join(
                nullToEmpty(parentId),
                Integer.toString(childOrdinal),
                nullToEmpty(childLocator),
                sha256Hex(rawChildContent)
        );
        return sha256Uuid(input).toString();
    }

    private static String join(String... parts) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                builder.append('|');
            }
            builder.append(parts[i]);
        }
        return builder.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable for deterministic chunk identity", e);
        }
    }

    /**
     * Produces a deterministic UUID from SHA-256 input so the existing PostgreSQL UUID
     * chunk primary key remains the child identity authority. No random value participates
     * in a retry.
     */
    private static UUID sha256Uuid(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            ByteBuffer bytes = ByteBuffer.wrap(hash);
            return new UUID(bytes.getLong(), bytes.getLong());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable for deterministic chunk identity", e);
        }
    }
}
