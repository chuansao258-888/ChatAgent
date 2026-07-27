package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Pinpoints the strict typed-outcome contract that the rewritten route prompt and parser share.
 *
 * <p>The previous prompt asked for a {@code nodeId/null} value and the parser scanned for it. The
 * rewritten prompt and parser both require {@code taskId/outcome/nodeIds}, and failure must surface
 * as {@link RouteBindingFailure#MALFORMED} rather than silently resolving to no-match.</p>
 */
class IntentNodeRouteBinderParseTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private IntentNodeRouteBinder binder() {
        return new IntentNodeRouteBinder(
                noFindingValidator(), null, null, null, objectMapper,
                null, mock(IntentMetricsRecorder.class), "model", false);
    }

    private Map<String, List<IntentNodeDTO>> unresolved(String taskId, String... nodeIds) {
        Map<String, List<IntentNodeDTO>> map = new LinkedHashMap<>();
        java.util.List<IntentNodeDTO> nodes = java.util.Arrays.stream(nodeIds)
                .map(id -> IntentNodeDTO.builder().id(id).name(id).intentKind(null).enabled(true).build())
                .toList();
        map.put(taskId, nodes);
        return map;
    }

    private Map<String, List<IntentNodeDTO>> twoTasks() {
        Map<String, List<IntentNodeDTO>> map = new LinkedHashMap<>();
        map.put("T1", List.of(node("n-1"), node("n-2"), node("n-3")));
        map.put("T2", List.of(node("n-4")));
        return map;
    }

    private IntentNodeDTO node(String id) {
        return IntentNodeDTO.builder().id(id).name(id).intentKind(null).enabled(true).build();
    }

    @Test
    void shouldResolveMatchForExactlyOneNodeId() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-1\"]}]}",
                unresolved("T1", "n-1", "n-2"));

        assertThat(result.successful()).isTrue();
        assertThat(result.decisions()).containsOnlyKeys("T1");
        IntentNodeRouteBinder.RouteDecision decision = result.decisions().get("T1");
        assertThat(decision.outcome()).isEqualTo(IntentNodeRouteBinder.RouteOutcome.MATCH);
        assertThat(decision.nodeIds()).containsExactly("n-1");
    }

    @Test
    void shouldResolveAmbiguityForTwoOrThreeChoices() {
        IntentNodeRouteBinder.BatchResult two = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\",\"nodeIds\":[\"n-1\",\"n-2\"]}]}",
                unresolved("T1", "n-1", "n-2", "n-3"));
        assertThat(two.successful()).isTrue();
        assertThat(two.decisions().get("T1").outcome())
                .isEqualTo(IntentNodeRouteBinder.RouteOutcome.AMBIGUOUS);

        IntentNodeRouteBinder.BatchResult three = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\","
                        + "\"nodeIds\":[\"n-1\",\"n-2\",\"n-3\"]}]}",
                unresolved("T1", "n-1", "n-2", "n-3"));
        assertThat(three.successful()).isTrue();
        assertThat(three.decisions().get("T1").nodeIds()).hasSize(3);
    }

    @Test
    void shouldRejectAmbiguityWithTooManyChoices() {
        // The clarification UI can present at most MAX_AMBIGUOUS_CHOICES (3) options.
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\","
                        + "\"nodeIds\":[\"n-1\",\"n-2\",\"n-3\",\"n-4\"]}]}",
                unresolved("T1", "n-1", "n-2", "n-3", "n-4"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldResolveNoMatchWithEmptyNodeIds() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}",
                unresolved("T1", "n-1", "n-2"));
        assertThat(result.successful()).isTrue();
        assertThat(result.decisions().get("T1").outcome())
                .isEqualTo(IntentNodeRouteBinder.RouteOutcome.NO_MATCH);
        assertThat(result.decisions().get("T1").nodeIds()).isEmpty();
    }

    @Test
    void shouldFailClosedWhenMatchCarriesAmbiguousNodeIds() {
        // MATCH must pin exactly one node; collapsing ambiguity into a pick is not allowed.
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\","
                        + "\"nodeIds\":[\"n-1\",\"n-2\"]}]}",
                unresolved("T1", "n-1", "n-2"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedOnUnknownOutcome() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MAYBE\",\"nodeIds\":[\"n-1\"]}]}",
                unresolved("T1", "n-1"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedOnNodeIdOutsideAllowlist() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"unknown\"]}]}",
                unresolved("T1", "n-1"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedOnDuplicateTaskIdWithinBindings() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":["
                        + "{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]},"
                        + "{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}"
                        + "]}",
                twoTasks());
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldResolveMultipleTasksInOneCall() {
        // One batched call must cover every unresolved task, never more, never less.
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":["
                        + "{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\",\"nodeIds\":[\"n-1\",\"n-2\"]},"
                        + "{\"taskId\":\"T2\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-4\"]}"
                        + "]}",
                twoTasks());
        assertThat(result.successful()).isTrue();
        assertThat(result.decisions()).containsOnlyKeys("T1", "T2");
    }

    @Test
    void shouldFailClosedWhenAnyTaskIsMissing() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}",
                twoTasks());
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedOnUnknownTaskId() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":["
                        + "{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]},"
                        + "{\"taskId\":\"T9\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}"
                        + "]}",
                twoTasks());
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedOnMalformedEnvelope() {
        assertThat(binder().parseBatch("", unresolved("T1", "n-1")).failure())
                .isEqualTo(RouteBindingFailure.MALFORMED);
        assertThat(binder().parseBatch("not json", unresolved("T1", "n-1")).failure())
                .isEqualTo(RouteBindingFailure.MALFORMED);
        // The root object must carry exactly the bindings array and nothing else.
        assertThat(binder().parseBatch(
                "{\"bindings\":[],\"extra\":1}", unresolved("T1", "n-1")).failure())
                .isEqualTo(RouteBindingFailure.MALFORMED);
        assertThat(binder().parseBatch("[1,2,3]", unresolved("T1", "n-1")).failure())
                .isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedWhenBindingHasExtraField() {
        // Each binding object must have exactly taskId/outcome/nodeIds.
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\","
                        + "\"nodeIds\":[],\"reason\":\"none\"}]}",
                unresolved("T1", "n-1"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    @Test
    void shouldFailClosedWhenNodeIdIsDuplicatedWithinAMatch() {
        IntentNodeRouteBinder.BatchResult result = binder().parseBatch(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\","
                        + "\"nodeIds\":[\"n-1\",\"n-1\"]}]}",
                unresolved("T1", "n-1"));
        assertThat(result.failure()).isEqualTo(RouteBindingFailure.MALFORMED);
    }

    /** A validator whose registry/knowledge-base reads report nothing wrong. */
    private IntentTreeQualityValidator noFindingValidator() {
        return new IntentTreeQualityValidator(
                mock(com.yulong.chatagent.agent.application.AgentToolCatalogService.class),
                mock(KnowledgeBaseRepository.class));
    }
}
