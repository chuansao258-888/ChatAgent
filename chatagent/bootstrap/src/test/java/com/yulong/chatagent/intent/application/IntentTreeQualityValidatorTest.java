package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IntentTreeQualityValidatorTest {

    private final AgentToolCatalogService toolCatalogService = mock(AgentToolCatalogService.class);
    private final KnowledgeBaseRepository knowledgeBaseRepository = mock(KnowledgeBaseRepository.class);
    private final IntentTreeQualityValidator validator =
            new IntentTreeQualityValidator(toolCatalogService, knowledgeBaseRepository);

    @Test
    void shouldMarkReviewedDistinctLeavesEligible() {
        var report = validator.validate(tree(
                leaf("leave", "Leave", "Paid time off", List.of("annual leave", "vacation"), null),
                leaf("expense", "Expense", "Expense claims", List.of("travel claim", "receipt claim"), null)
        ));

        assertThat(report.findings()).isEmpty();
        assertThat(report.autoRouteEligibleNodeIds()).containsExactlyInAnyOrder("leave", "expense");
        assertThat(report.treeUnsafeToRoute()).isFalse();
    }

    @Test
    void shouldFailWholeTreeOnDuplicateSiblingNameWithoutLeakingNames() {
        var report = validator.validate(tree(
                leaf("a", "Leave", "d1", List.of("e1", "e2"), null),
                leaf("b", " leave ", "d2", List.of("e3", "e4"), null)
        ));

        assertThat(report.findings()).anySatisfy(finding -> {
            assertThat(finding.code()).isEqualTo("duplicate_sibling_name_or_alias");
            assertThat(finding.nodeIds()).containsExactlyInAnyOrder("a", "b");
            assertThat(finding.toString()).doesNotContain("Leave", "leave ");
        });
        assertThat(report.autoRouteEligibleNodeIds()).doesNotContain("a", "b");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeWhenAnAliasCollidesWithASiblingName() {
        IntentNodeDTO alias = leaf("b", "Beta", "d2", List.of("e3", "e4"), null);
        alias.setAliases(List.of("Alpha"));

        var report = validator.validate(tree(
                leaf("a", "Alpha", "d1", List.of("e1", "e2"), null), alias));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("duplicate_sibling_name_or_alias");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeWhenANodeClaimsAndRejectsTheSamePhrase() {
        IntentNodeDTO conflicted = leaf("a", "Alpha", "d1",
                List.of("create a purchase order", "raise a purchase order"), null);
        conflicted.setNegativeExamples(List.of("Create A Purchase Order"));

        var report = validator.validate(tree(conflicted));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("positive_negative_conflict");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldOnlyExcludeTheThinNodeAndKeepTheTreeRoutable() {
        var report = validator.validate(tree(
                leaf("thin", "Leave", null, List.of("only one"), null),
                leaf("healthy", "Expense", "Expense claims", List.of("travel claim", "receipt claim"), null)
        ));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("blank_leaf_description", "insufficient_reviewed_examples");
        assertThat(report.isAutoRouteEligible("thin")).isFalse();
        // A thin sibling must not take the whole tree offline.
        assertThat(report.isAutoRouteEligible("healthy")).isTrue();
        assertThat(report.treeUnsafeToRoute()).isFalse();
    }

    @Test
    void shouldExcludeSiblingExampleCollisionsWithoutLeakingExampleText() {
        var report = validator.validate(tree(
                leaf("a", "Alpha", "d1", List.of("shared phrase", "alpha only"), null),
                leaf("b", "Beta", "d2", List.of("shared phrase", "beta only"), null)
        ));

        assertThat(report.findings()).anySatisfy(finding -> {
            assertThat(finding.code()).isEqualTo("duplicate_sibling_example");
            assertThat(finding.toString()).doesNotContain("shared phrase");
        });
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldIgnoreDisabledSiblingWhenComputingEligibility() {
        IntentNodeDTO enabled = leaf("enabled", "Annual Leave", "description",
                List.of("annual leave balance", "annual leave process"), null);
        IntentNodeDTO disabled = leaf("disabled", "Annual Leave", "description",
                List.of("annual leave balance", "annual leave process"), null);
        disabled.setEnabled(false);

        var report = validator.validate(tree(enabled, disabled));

        assertThat(report.isAutoRouteEligible("enabled")).isTrue();
        assertThat(report.findings()).isEmpty();
    }

    @Test
    void shouldFailWholeTreeOnDanglingParentReference() {
        IntentNodeDTO orphan = leaf("orphan", "Orphan", "d", List.of("e1", "e2"), "missing-parent");
        orphan.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(orphan));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("unknown_parent_reference");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeOnSelfParentCycleInBoundedTime() {
        IntentNodeDTO selfCycle = leaf("a", "Alpha", "d", List.of("e1", "e2"), "a");
        selfCycle.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(selfCycle));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("parent_cycle");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeOnTwoNodeParentCycleInBoundedTime() {
        IntentNodeDTO first = leaf("a", "Alpha", "d", List.of("e1", "e2"), "b");
        first.setNodeLevel(IntentNodeLevel.TOPIC);
        IntentNodeDTO second = leaf("b", "Beta", "d", List.of("e3", "e4"), "a");
        second.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(first, second));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("parent_cycle");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeWhenARootNodeIsNotADomain() {
        IntentNodeDTO wrongLevel = leaf("a", "Alpha", "d", List.of("e1", "e2"), null);
        wrongLevel.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(wrongLevel));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("invalid_node_level");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldFailWholeTreeWhenALevelSkipsCategory() {
        IntentNodeDTO domain = leaf("d1", "Domain", "d", List.of("e1", "e2"), null);
        IntentNodeDTO topic = leaf("t1", "Topic", "d", List.of("e3", "e4"), "d1");
        topic.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(domain, topic));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("invalid_node_level");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldAcceptTheFullDomainCategoryTopicChain() {
        IntentNodeDTO domain = leaf("d1", "Domain", "d", List.of("e1", "e2"), null);
        IntentNodeDTO category = leaf("c1", "Category", "d", List.of("e3", "e4"), "d1");
        category.setNodeLevel(IntentNodeLevel.CATEGORY);
        IntentNodeDTO topic = leaf("t1", "Topic", "d", List.of("e5", "e6"), "c1");
        topic.setNodeLevel(IntentNodeLevel.TOPIC);

        var report = validator.validate(tree(domain, category, topic));

        assertThat(report.findings()).isEmpty();
        assertThat(report.treeUnsafeToRoute()).isFalse();
    }

    @Test
    void shouldFailWholeTreeOnAToolReferenceTheRegistryDoesNotKnow() {
        when(toolCatalogService.knownToolNames()).thenReturn(Set.of("weatherTool"));
        IntentNodeDTO toolNode = leaf("a", "Alpha", "d", List.of("e1", "e2"), null);
        toolNode.setIntentKind(IntentKind.TOOL);
        toolNode.setAllowedTools(List.of("deletedTool"));

        var report = validator.validate(tree(toolNode));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("unknown_tool_reference");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldKeepTheTreeRoutableWhenEveryToolReferenceStillExists() {
        when(toolCatalogService.knownToolNames()).thenReturn(Set.of("weatherTool"));
        IntentNodeDTO toolNode = leaf("a", "Alpha", "d", List.of("e1", "e2"), null);
        toolNode.setIntentKind(IntentKind.TOOL);
        toolNode.setAllowedTools(List.of("weatherTool"));

        var report = validator.validate(tree(toolNode));

        assertThat(report.findings()).isEmpty();
        assertThat(report.treeUnsafeToRoute()).isFalse();
    }

    @Test
    void shouldFailWholeTreeOnAKnowledgeBaseReferenceThatIsNoLongerActive() {
        when(knowledgeBaseRepository.filterActiveIds(anyList())).thenReturn(List.of());
        IntentNodeDTO kbNode = leaf("a", "Alpha", "d", List.of("e1", "e2"), null);

        var report = validator.validate(new CurrentIntentTree(
                "agent", List.of(kbNode), Map.of("a", List.of("kb-1"))));

        assertThat(report.findings()).extracting(IntentTreeQualityValidator.QualityFinding::code)
                .contains("unknown_knowledge_base_reference");
        assertThat(report.treeUnsafeToRoute()).isTrue();
    }

    @Test
    void shouldKeepTheTreeRoutableWhenEveryKnowledgeBaseReferenceIsActive() {
        when(knowledgeBaseRepository.filterActiveIds(anyList())).thenReturn(List.of("kb-1"));
        IntentNodeDTO kbNode = leaf("a", "Alpha", "d", List.of("e1", "e2"), null);

        var report = validator.validate(new CurrentIntentTree(
                "agent", List.of(kbNode), Map.of("a", List.of("kb-1"))));

        assertThat(report.findings()).isEmpty();
        assertThat(report.treeUnsafeToRoute()).isFalse();
    }

    private IntentNodeDTO leaf(String id, String name, String description,
                               List<String> examples, String parentId) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).parentId(parentId).intentKind(IntentKind.KB)
                .nodeLevel(parentId == null ? IntentNodeLevel.DOMAIN : IntentNodeLevel.CATEGORY)
                .enabled(true).build();
    }

    private CurrentIntentTree tree(IntentNodeDTO... nodes) {
        return new CurrentIntentTree("agent", List.of(nodes), Map.of());
    }
}
