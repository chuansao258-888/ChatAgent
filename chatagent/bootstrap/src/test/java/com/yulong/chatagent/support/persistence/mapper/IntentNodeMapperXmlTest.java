package com.yulong.chatagent.support.persistence.mapper;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class IntentNodeMapperXmlTest {

    @Test
    void shouldUseNullIfForNullableParentUuidBinding() throws IOException {
        try (var stream = getClass().getClassLoader().getResourceAsStream("mapper/IntentNodeMapper.xml")) {
            assertThat(stream).isNotNull();
            String xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(xml).contains("CAST(NULLIF(#{parentId}, '') AS uuid)");
            assertThat(xml).doesNotContain("CASE WHEN #{parentId} IS NULL");
            // The current tree has no version/status columns and no publish-time batch insert.
            assertThat(xml).doesNotContain("#{version}");
            assertThat(xml).doesNotContain("#{status}");
            assertThat(xml).doesNotContain("batchInsert");
            assertThat(xml).contains("negative_examples");
            assertThat(xml).contains("aliases");
        }
    }
}
