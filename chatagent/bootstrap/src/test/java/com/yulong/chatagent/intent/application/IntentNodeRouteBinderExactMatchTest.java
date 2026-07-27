package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers the deterministic path and the catalog-quality gates that PHASE-03 fixes:
 * unique exact name/alias matching, compatibility filtering independent of sort order,
 * and the HIGH/MEDIUM severity mapping that decides fail-closed vs node-local exclusion.
 *
 * <p>These paths never reach the classifier: the model router is left {@code null}, so any model
 * call would surface as a failure rather than silently resolving. Each test asserts the
 * deterministic MATCHED binding and reason code instead.</p>
 */
class IntentNodeRouteBinderExactMatchTest {

    @Test
    void shouldMatchByExactNameWithoutCallingClassifier() {
        // The correct node is sorted last; a correct compatibility filter must still see it.
        CurrentIntentTree tree = tree(
                leaf("n-other", "Expense Claims", "Expense claims",
                        List.of("expense claim one", "expense claim two"), 2),
                leaf("n-leave", "Annual Leave", "Paid time off",
                        List.of("annual leave one", "annual leave two"), 1));
        AgentToolCatalogService catalog = catalogWithKb("n-leave", "n-other");

        IntentNodeRouteBinder.Result result = binder(catalog).bind(
                "agent", kbQuestion("Annual Leave", "T1"), tree);

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.MATCHED);
        assertThat(result.plan().tasks().get(0).governanceBinding().nodeId()).isEqualTo("n-leave");
        assertThat(result.plan().tasks().get(0).governanceBinding().reasonCode())
                .isEqualTo("MATCHED_INTENT_NODE");
    }

    @Test
    void shouldMatchByExactAliasWithoutCallingClassifier() {
        IntentNodeDTO node = leaf("n-leave", "Annual Leave", "Paid time off",
                List.of("annual leave one", "annual leave two"), 1);
        node.setAliases(List.of("PTO"));
        AgentToolCatalogService catalog = catalogWithKb("n-leave");

        IntentNodeRouteBinder.Result result = binder(catalog).bind(
                "agent", kbQuestion("PTO", "T1"), new CurrentIntentTree("agent", List.of(node), Map.of()));

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().nodeId()).isEqualTo("n-leave");
    }

    @Test
    void shouldMatchByExactReviewedExampleWithoutCallingClassifier() {
        IntentNodeDTO node = leaf("n-leave", "Annual Leave", "Paid time off",
                List.of("how much leave do I have left", "annual leave balance"), 1);
        AgentToolCatalogService catalog = catalogWithKb("n-leave");

        IntentNodeRouteBinder.Result result = binder(catalog).bind(
                "agent", kbQuestion("  how much LEAVE do i have left ", "T1"),
                new CurrentIntentTree("agent", List.of(node), Map.of()));

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().nodeId()).isEqualTo("n-leave");
    }

    @Test
    void shouldFailClosedWhenTwoNodesClaimTheSameName() {
        // duplicate_sibling_name_or_alias is HIGH: the whole tree must not route this turn.
        CurrentIntentTree tree = tree(
                leaf("n-a", "Annual Leave", "d1", List.of("a one", "a two"), 1),
                leaf("n-b", "Annual Leave", "d2", List.of("b one", "b two"), 2));
        AgentToolCatalogService catalog = catalogWithKb("n-a", "n-b");

        IntentNodeRouteBinder.Result result = binder(catalog).bind(
                "agent", kbQuestion("Annual Leave", "T1"), tree);

        assertThat(result.failure()).isEqualTo(RouteBindingFailure.CATALOG_INVALID);
        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.FAILED);
        assertThat(result.plan().tasks().get(0).governanceBinding().reasonCode())
                .isEqualTo("FAILED_CATALOG_INVALID");
    }

    @Test
    void shouldExcludeOnlyThinNodeAndKeepRoutingTheRest() {
        // blank_leaf_description / insufficient_reviewed_examples are MEDIUM: the thin node loses
        // eligibility, the healthy sibling still routes deterministically.
        CurrentIntentTree tree = tree(
                leaf("n-thin", "Leave", null, List.of("only one"), 1),
                leaf("n-expense", "Expense Claims", "Expense claims",
                        List.of("expense claim one", "expense claim two"), 2));
        AgentToolCatalogService catalog = catalogWithKb("n-thin", "n-expense");

        IntentNodeRouteBinder.Result result = binder(catalog).bind(
                "agent", kbQuestion("Expense Claims", "T1"), tree);

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().nodeId()).isEqualTo("n-expense");
    }

    private IntentNodeRouteBinder binder(AgentToolCatalogService catalog) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        return new IntentNodeRouteBinder(
                noFindingValidator(), catalog, null, null, new ObjectMapper(),
                new AgentKnowledgeBaseScopeResolver(links, bases), mock(IntentMetricsRecorder.class), "model", false);
    }

    @SuppressWarnings("unchecked")
    private AgentToolCatalogService catalogWithKb(String... nodeIds) {
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(Set.of());
        return catalog;
    }

    private CurrentIntentTree tree(IntentNodeDTO... nodes) {
        return new CurrentIntentTree("agent", List.of(nodes), Map.of());
    }

    private IntentNodeDTO leaf(String id, String name, String description,
                               List<String> examples, int sortOrder) {
        // Root-level nodes must declare DOMAIN: the shared quality gate treats a missing or wrong
        // level as a HIGH structural finding and fails the whole tree closed.
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).intentKind(IntentKind.KB).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(sortOrder)
                .build();
    }

    private TurnTaskPlan kbQuestion(String objective, String taskId) {
        TurnTask task = new TurnTask(
                taskId, objective, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest(taskId + ":E1", EvidenceSource.KNOWLEDGE_BASE, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    /** A validator whose registry/knowledge-base reads report nothing wrong. */
    private IntentTreeQualityValidator noFindingValidator() {
        return new IntentTreeQualityValidator(
                mock(com.yulong.chatagent.agent.application.AgentToolCatalogService.class),
                mock(KnowledgeBaseRepository.class));
    }
}
