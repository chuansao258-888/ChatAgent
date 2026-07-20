package com.yulong.chatagent.rag.vector.milvus;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultKnowledgeBaseMilvusIndexServiceTest {

    @Test
    void bm25TextSanitizerRemovesReplacementCharactersAndUnpairedSurrogates() {
        String text = "## Contents What\uFFFD\uFFFDs New \uD800 items";

        assertThat(DefaultKnowledgeBaseMilvusIndexService.sanitizeBm25Text(text))
                .isEqualTo("## Contents What s New items");
    }

    @Test
    void bm25TextSanitizerPreservesValidUnicodeAndCollapsesWhitespace() {
        String text = "  stable\n中文 \uD83D\uDE80  query  ";

        assertThat(DefaultKnowledgeBaseMilvusIndexService.sanitizeBm25Text(text))
                .isEqualTo("stable 中文 \uD83D\uDE80 query");
    }

    @Test
    void milvusTextSanitizerPreservesLayoutWhileRemovingInvalidCodePoints() {
        String text = "first\nWhat\uFFFD\uFFFDs New \uD800 section";

        assertThat(DefaultKnowledgeBaseMilvusIndexService.sanitizeMilvusText(text, 65_535, false))
                .isEqualTo("first\nWhat  s New   section");
    }

    @Test
    void milvusTextSanitizerTruncatesAtUtf8ByteBoundary() {
        String sanitized = DefaultKnowledgeBaseMilvusIndexService.sanitizeMilvusText("ab中文cd", 5, false);

        assertThat(sanitized).isEqualTo("ab中");
        assertThat(sanitized.getBytes(StandardCharsets.UTF_8)).hasSize(5);
    }

    @Test
    void createsFixedEvidencePreservingV2SchemaWithoutLegacyContextText() {
        MilvusClientV2 client = mock(MilvusClientV2.class);
        MilvusProperties properties = new MilvusProperties();
        properties.setDimension(16);
        properties.setBm25Enabled(false);
        KnowledgeBaseMilvusProperties knowledgeProperties = new KnowledgeBaseMilvusProperties();
        knowledgeProperties.setCollection("isolated_parent_child_v2");
        CreateCollectionReq.CollectionSchema schema = CreateCollectionReq.CollectionSchema.builder().build();
        when(client.hasCollection(any())).thenReturn(false);
        when(client.createSchema()).thenReturn(schema);

        new DefaultKnowledgeBaseMilvusIndexService(client, properties, knowledgeProperties).ensureCollection();

        Map<String, CreateCollectionReq.FieldSchema> fields = schema.getFieldSchemaList().stream()
                .collect(Collectors.toMap(CreateCollectionReq.FieldSchema::getName, Function.identity()));
        assertThat(fields.keySet()).containsExactlyInAnyOrder(
                "child_id", "source_type", "source_id", "document_id", "chunk_index",
                "document_name", "section_path", "raw_child_content", "retrieval_text",
                "parent_id", "raw_parent_content", "document_context", "context_prefix",
                "source_locator", "ingestion_revision", "embedding");
        assertThat(fields).doesNotContainKey("context_text");
        assertThat(fields.get("ingestion_revision").getMaxLength()).isGreaterThanOrEqualTo(91);
        verify(client).createCollection(any());
    }
}
