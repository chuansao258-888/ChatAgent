package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Every route attempt must leave one {@code route.total} counter per bound task plus one latency
 *  and one candidate-count sample, and no high-cardinality tag. */
class IntentMetricsRecorderTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final IntentMetricsRecorder recorder = new IntentMetricsRecorder(provider(registry));

    @Test
    void shouldExposeEveryPlannedMeter() {
        recorder.recordRouteAttempt(
                List.of(new IntentMetricsRecorder.RouteTaskOutcome("success", "kb")), 4, 12L);
        recorder.recordCatalogQuality("valid");
        recorder.recordRoutePreview("matched", 7L);

        assertThat(count("chatagent.intent.route.total", "outcome", "success")).isEqualTo(1.0d);
        assertThat(registry.get("chatagent.intent.route.latency").timer().count()).isEqualTo(1L);
        assertThat(registry.get("chatagent.intent.route.candidate_count").summary().totalAmount())
                .isEqualTo(4.0d);
        assertThat(count("chatagent.intent.catalog.quality", "result", "valid")).isEqualTo(1.0d);
        assertThat(count("chatagent.intent.route.preview.total", "outcome", "matched")).isEqualTo(1.0d);
        assertThat(registry.get("chatagent.intent.route.preview.latency").timer().count()).isEqualTo(1L);
    }

    @Test
    void shouldStayInertWithoutAMeterRegistry() {
        IntentMetricsRecorder noRegistry = new IntentMetricsRecorder(provider(null));

        noRegistry.recordRouteAttempt(
                List.of(new IntentMetricsRecorder.RouteTaskOutcome("success", "kb")), 1, 1L);
        noRegistry.recordCatalogQuality("valid");
        noRegistry.recordRoutePreview("matched", 1L);

        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void shouldCountEachTaskWhenOneMatchesAndAnotherFindsNothing() {
        // "Dominant outcome" collapsing would report this mixed turn as a clean success.
        binder("{\"bindings\":["
                + "{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-a\"]},"
                + "{\"taskId\":\"T2\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}")
                .bind("agent", twoQuestions(), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "success")).isEqualTo(1.0d);
        assertThat(count("chatagent.intent.route.total", "outcome", "no_match")).isEqualTo(1.0d);
        // Latency and candidate count are per attempt, not per task.
        assertThat(registry.get("chatagent.intent.route.latency").timer().count()).isEqualTo(1L);
        assertThat(registry.get("chatagent.intent.route.candidate_count").summary().count())
                .isEqualTo(1L);
    }

    @Test
    void shouldCountEachTaskWhenOneMatchesAndAnotherIsAmbiguous() {
        binder("{\"bindings\":["
                + "{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-a\"]},"
                + "{\"taskId\":\"T2\",\"outcome\":\"AMBIGUOUS\",\"nodeIds\":[\"n-a\",\"n-b\"]}]}")
                .bind("agent", twoQuestions(), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "success")).isEqualTo(1.0d);
        assertThat(count("chatagent.intent.route.total", "outcome", "ambiguous")).isEqualTo(1.0d);
    }

    @Test
    void shouldKeepBothBoundKindsWhenATurnMixesKbAndTool() {
        IntentNodeRouteBinder binder = binder("{\"bindings\":["
                + "{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-a\"]}]}",
                Set.of("orderExportTool"));

        binder.bind("agent", kbAndToolTasks(), kbAndToolTree());

        // The KB task matched by classifier, the ACT task matched its TOOL node by exact name.
        assertThat(count("chatagent.intent.route.total", "outcome", "success", "kind", "kb"))
                .isEqualTo(1.0d);
        assertThat(count("chatagent.intent.route.total", "outcome", "success", "kind", "tool"))
                .isEqualTo(1.0d);
    }

    @Test
    void shouldCountEveryTaskWhenTheWholeBatchFails() {
        binder("not json at all").bind("agent", twoQuestions(), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "malformed")).isEqualTo(2.0d);
        assertThat(registry.get("chatagent.intent.route.latency").timer().count()).isEqualTo(1L);
    }

    @Test
    void shouldRecordExactlyOneSuccessOutcomePerBind() {
        IntentNodeRouteBinder binder = binder(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-a\"]}]}");

        binder.bind("agent", question("帮我处理一下这个"), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "success")).isEqualTo(1.0d);
        assertThat(count("chatagent.intent.catalog.quality", "result", "valid")).isEqualTo(1.0d);
        assertThat(registry.get("chatagent.intent.route.latency").timer().count()).isEqualTo(1L);
    }

    @Test
    void shouldRecordExactlyOneAmbiguousOutcomePerBind() {
        IntentNodeRouteBinder binder = binder(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\",\"nodeIds\":[\"n-a\",\"n-b\"]}]}");

        binder.bind("agent", question("帮我处理一下这个"), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "ambiguous")).isEqualTo(1.0d);
    }

    @Test
    void shouldRecordExactlyOneNoMatchOutcomePerBind() {
        IntentNodeRouteBinder binder = binder(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}");

        binder.bind("agent", question("帮我处理一下这个"), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "no_match")).isEqualTo(1.0d);
    }

    @Test
    void shouldRecordATypedFailureOutcomeExactlyOnce() {
        IntentNodeRouteBinder binder = binder("not json at all");

        binder.bind("agent", question("帮我处理一下这个"), tree());

        assertThat(count("chatagent.intent.route.total", "outcome", "malformed")).isEqualTo(1.0d);
    }

    @Test
    void shouldRecordAnInvalidCatalogOutcomeExactlyOnce() {
        IntentNodeRouteBinder binder = binder("unused");
        // A parent cycle is a HIGH structural finding: the whole tree fails closed this turn.
        IntentNodeDTO cyclic = leaf("n-a", "Alpha", "d", List.of("a one", "a two"));
        cyclic.setParentId("n-a");

        binder.bind("agent", question("帮我处理一下这个"),
                new CurrentIntentTree("agent", List.of(cyclic), Map.of()));

        assertThat(count("chatagent.intent.route.total", "outcome", "catalog_invalid")).isEqualTo(1.0d);
        assertThat(count("chatagent.intent.catalog.quality", "result", "invalid")).isEqualTo(1.0d);
    }

    @Test
    void shouldNotTagAnyMeterWithUserTextOrNodeIdentity() {
        IntentNodeRouteBinder binder = binder(
                "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"MATCH\",\"nodeIds\":[\"n-a\"]}]}");

        binder.bind("agent", question("PRIVATE_USER_TEXT_must_not_be_a_tag"), tree());

        assertThat(registry.getMeters()).allSatisfy(meter -> meter.getId().getTags()
                .forEach(tag -> assertThat(tag.getValue())
                        .doesNotContain("PRIVATE_USER_TEXT_must_not_be_a_tag", "n-a", "Alpha")));
    }

    private double count(String name, String tagKey, String tagValue) {
        return registry.get(name).tag(tagKey, tagValue).counter().count();
    }

    private double count(String name, String key1, String value1, String key2, String value2) {
        return registry.get(name).tag(key1, value1).tag(key2, value2).counter().count();
    }

    private TurnTaskPlan twoQuestions() {
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(
                questionTask("T1", "帮我处理一下这个"),
                questionTask("T2", "再帮我看看那个")));
    }

    /** One KB question plus one tool action, so the two bound kinds must both be observable. */
    private TurnTaskPlan kbAndToolTasks() {
        TurnTask act = new TurnTask(
                "T2", "Export", TaskOperation.ACT, null, null,
                List.of(new EvidenceRequest("T2:E1", EvidenceSource.WEB, "Export",
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(
                questionTask("T1", "帮我处理一下这个"), act));
    }

    private CurrentIntentTree kbAndToolTree() {
        IntentNodeDTO export = leaf("n-export", "Export", "Export orders",
                List.of("export the orders", "download the order file"));
        export.setIntentKind(IntentKind.TOOL);
        export.setAllowedTools(List.of("orderExportTool"));
        return new CurrentIntentTree("agent", List.of(
                leaf("n-a", "Alpha", "Alpha topic", List.of("alpha one", "alpha two")),
                leaf("n-b", "Beta", "Beta topic", List.of("beta one", "beta two")),
                export), Map.of());
    }

    private TurnTask questionTask(String taskId, String objective) {
        return new TurnTask(
                taskId, objective, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest(taskId + ":E1", EvidenceSource.KNOWLEDGE_BASE, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<MeterRegistry> provider(MeterRegistry meterRegistry) {
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(meterRegistry);
        return provider;
    }

    private IntentNodeRouteBinder binder(String classifierResponse) {
        return binder(classifierResponse, Set.of());
    }

    private IntentNodeRouteBinder binder(String classifierResponse, Set<String> toolNames) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(toolNames);
        when(catalog.knownToolNames()).thenReturn(toolNames);
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn(classifierResponse);
        return new IntentNodeRouteBinder(
                new IntentTreeQualityValidator(catalog, mock(KnowledgeBaseRepository.class)),
                catalog,
                new PromptLoader(new DefaultResourceLoader()),
                router,
                new ObjectMapper(),
                new AgentKnowledgeBaseScopeResolver(links, bases),
                recorder,
                "model",
                false);
    }

    private CurrentIntentTree tree() {
        return new CurrentIntentTree("agent", List.of(
                leaf("n-a", "Alpha", "Alpha topic", List.of("alpha one", "alpha two")),
                leaf("n-b", "Beta", "Beta topic", List.of("beta one", "beta two"))), Map.of());
    }

    private IntentNodeDTO leaf(String id, String name, String description, List<String> examples) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).intentKind(IntentKind.KB).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(0).build();
    }

    private TurnTaskPlan question(String objective) {
        TurnTask task = new TurnTask(
                "T1", objective, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }
}
