package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.model.RagSourceType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Regression coverage for the deterministic Parent/Child identity and ingestion revision
 * helpers introduced in PHASE-01 (ADR 0009 / plan §13.6).
 *
 * <p>The plan requires that a repeated ingestion of the same revision over identical parser
 * output produces the same {@code parentId}/{@code childId} values (RAG-AC-012) so SQL
 * unique constraints and Milvus primary keys stay stable across retries.
 */
class ParentChildIdentityTest {

    @Test
    void ingestionRevisionBindsContentHashToPipelineVersion() {
        String revision = ParentChildIdentity.ingestionRevision("abc123", null);

        assertThat(revision).startsWith("rev:rag-parent-child-v1:abc123");
        // Same input must be reproducible.
        assertThat(ParentChildIdentity.ingestionRevision("abc123", null)).isEqualTo(revision);
        // Different content yields a different revision.
        assertThat(ParentChildIdentity.ingestionRevision("def456", null)).isNotEqualTo(revision);
    }

    @Test
    void ingestionRevisionIsResilientToBlankInputs() {
        assertThat(ParentChildIdentity.ingestionRevision(null, null))
                .isEqualTo(ParentChildIdentity.ingestionRevision("", "  "));
    }

    @Test
    void parentIdIsDeterministicAndContentSensitive() {
        String parentA = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "rev-1", 0, "Text", "parent body");
        String parentARepeat = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "rev-1", 0, "Text", "parent body");

        assertThat(parentA).hasSize(64);
        assertThat(parentARepeat).isEqualTo(parentA);

        // Different parent content must change the identity.
        String parentDifferentBody = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "rev-1", 0, "Text", "different body");
        assertThat(parentDifferentBody).isNotEqualTo(parentA);

        // Different ordinal must change the identity (multi-Parent document).
        String parentDifferentOrdinal = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "rev-1", 1, "Text", "parent body");
        assertThat(parentDifferentOrdinal).isNotEqualTo(parentA);

        // Different revision must change the identity (pipeline upgrade / re-ingestion).
        String parentDifferentRevision = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "rev-2", 0, "Text", "parent body");
        assertThat(parentDifferentRevision).isNotEqualTo(parentA);
    }

    @Test
    void childIdIsDeterministicAndParentScoped() {
        String parentId = "p-abc";
        String childOne = ParentChildIdentity.childId(parentId, 0, "Text > block 1", "child body");
        String childOneRepeat = ParentChildIdentity.childId(parentId, 0, "Text > block 1", "child body");

        assertThatCode(() -> java.util.UUID.fromString(childOne)).doesNotThrowAnyException();
        assertThat(childOneRepeat).isEqualTo(childOne);

        // Different child content under the same parent must change the identity.
        String childDifferentBody = ParentChildIdentity.childId(parentId, 0, "Text > block 1", "different body");
        assertThat(childDifferentBody).isNotEqualTo(childOne);

        // Different parent identity must propagate to the child even with identical child input.
        String childDifferentParent = ParentChildIdentity.childId("p-def", 0, "Text > block 1", "child body");
        assertThat(childDifferentParent).isNotEqualTo(childOne);
    }

    @Test
    void sessionIdentitiesDoNotCollideWithKnowledgeIdentities() {
        // A session file and a knowledge document with otherwise-identical inputs must
        // produce distinct identities because the source type is part of the hash.
        String knowledgeParent = ParentChildIdentity.parentId(
                RagSourceType.KNOWLEDGE_BASE, "scope-1", "doc-1", "rev-1", 0, "Text", "body");
        String sessionParent = ParentChildIdentity.parentId(
                RagSourceType.SESSION_FILE, "scope-1", "doc-1", "rev-1", 0, "Text", "body");
        assertThat(knowledgeParent).isNotEqualTo(sessionParent);
    }
}
