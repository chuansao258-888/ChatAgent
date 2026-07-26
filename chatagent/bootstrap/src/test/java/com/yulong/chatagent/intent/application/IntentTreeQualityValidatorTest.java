package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IntentTreeQualityValidatorTest {

    private final IntentTreeQualityValidator validator = new IntentTreeQualityValidator();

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

    private IntentNodeDTO leaf(String id, String name, String description,
                               List<String> examples, String parentId) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).parentId(parentId).intentKind(IntentKind.KB).enabled(true).build();
    }

    private CurrentIntentTree tree(IntentNodeDTO... nodes) {
        return new CurrentIntentTree("agent", List.of(nodes), Map.of());
    }
}
