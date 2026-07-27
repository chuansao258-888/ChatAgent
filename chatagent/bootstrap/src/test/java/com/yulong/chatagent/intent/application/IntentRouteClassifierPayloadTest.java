package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.JsonNode;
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
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import com.yulong.chatagent.support.text.TextBudgetEstimator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Captures the fully rendered classifier prompt.
 *
 * <p>A JSON-envelope assertion alone cannot tell whether the model actually sees enough to separate
 * two leaves that read alike, so these tests inspect the rendered candidate content and the
 * resulting input budget instead of the wire shape.</p>
 */
class IntentRouteClassifierPayloadTest {

    private static final String NO_MATCH_RESPONSE =
            "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"NO_MATCH\",\"nodeIds\":[]}]}";
    private static final String PAYLOAD_MARKER = "Tasks and allowlisted candidates JSON:";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldGiveEveryCandidateItsFullPathNameAndCapabilitySummary() throws Exception {
        CurrentIntentTree tree = crossPathTree();
        String prompt = capturePrompt(tree, Set.of("orderExportTool"), question("帮我处理一下这个"));

        JsonNode candidates = candidatesOf(prompt);
        JsonNode salesStatus = candidateById(candidates, "sales-status");
        JsonNode supportStatus = candidateById(candidates, "support-status");

        // Same leaf name under two different parents: only the path separates them.
        assertThat(salesStatus.get("name").asText()).isEqualTo("Status");
        assertThat(supportStatus.get("name").asText()).isEqualTo("Status");
        assertThat(pathOf(salesStatus)).containsExactly("Sales", "Orders", "Status");
        assertThat(pathOf(supportStatus)).containsExactly("Support", "Tickets", "Status");
        assertThat(salesStatus.get("description").asText()).isEqualTo("Sales order status");
        assertThat(salesStatus.get("capability").get("available").asBoolean()).isTrue();
    }

    @Test
    void shouldDescribeToolCandidatesByTheirCurrentlyReachableTools() throws Exception {
        CurrentIntentTree tree = toolTree();
        String prompt = capturePrompt(tree, Set.of("orderExportTool"), action("导出订单"));

        JsonNode candidates = candidatesOf(prompt);
        JsonNode exportNode = candidateById(candidates, "export");

        assertThat(exportNode.get("kind").asText()).isEqualTo("TOOL");
        assertThat(exportNode.get("capability").get("available").asBoolean()).isTrue();
        assertThat(exportNode.get("capability").get("tools")).singleElement()
                .satisfies(tool -> assertThat(tool.asText()).isEqualTo("orderExportTool"));
    }

    @Test
    void shouldDescribeKnowledgeBaseCandidatesByScopeShapeOnly() throws Exception {
        CurrentIntentTree tree = new CurrentIntentTree("agent", List.of(
                leaf("bound", "Bound", "Bound knowledge", null,
                        List.of("bound one", "bound two"), IntentKind.KB),
                leaf("fallback", "Fallback", "Fallback knowledge", null,
                        List.of("fallback one", "fallback two"), IntentKind.KB)),
                Map.of("bound", List.of("kb-default")));
        String prompt = capturePrompt(tree, Set.of(), question("帮我处理一下这个"));

        JsonNode candidates = candidatesOf(prompt);
        assertThat(candidateById(candidates, "bound").get("capability").get("scope").asText())
                .isEqualTo("NODE_BOUND");
        assertThat(candidateById(candidates, "bound").get("capability")
                .get("boundKnowledgeBaseCount").asInt()).isEqualTo(1);
        assertThat(candidateById(candidates, "fallback").get("capability").get("scope").asText())
                .isEqualTo("ASSISTANT_DEFAULT");
        // Identifiers and content stay server-side.
        assertThat(prompt).doesNotContain("kb-default");
    }

    @Test
    void shouldKeepTheFullTwelveTopicPromptUnderThreeQuartersOfTheInputBudget() throws Exception {
        String prompt = capturePrompt(twelveTopicTree(), Set.of(), question("请帮我看看这个问题该找谁"));

        int units = TextBudgetEstimator.estimateUnits(prompt);
        assertThat(units)
                .as("12-topic rendered classifier prompt must stay well inside the fixed input gate")
                .isLessThan(12_288);
    }

    @Test
    void shouldAcceptAPromptExactlyAtTheInputBudgetAndRejectOneUnitOver() {
        assertThat(TextBudgetEstimator.estimateUnits("a".repeat(16_383)))
                .isLessThan(IntentNodeRouteBinder.MAX_ROUTE_INPUT_UNITS);
        assertThat(TextBudgetEstimator.estimateUnits("a".repeat(16_384)))
                .isEqualTo(IntentNodeRouteBinder.MAX_ROUTE_INPUT_UNITS);
        assertThat(TextBudgetEstimator.estimateUnits("a".repeat(16_385)))
                .isGreaterThan(IntentNodeRouteBinder.MAX_ROUTE_INPUT_UNITS);
    }

    @Test
    void shouldFailClosedWithCatalogTooLargeInsteadOfTruncatingCandidates() {
        // Descriptions are sized so the rendered prompt cannot fit inside the fixed input gate.
        List<IntentNodeDTO> nodes = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            nodes.add(leaf("n-" + index, "Topic " + index, "d".repeat(2_000), null,
                    List.of("example a " + index, "example b " + index), IntentKind.KB));
        }
        CurrentIntentTree tree = new CurrentIntentTree("agent", nodes, Map.of());

        IntentNodeRouteBinder.Result result =
                binder(Set.of(), NO_MATCH_RESPONSE).bind("agent", question("帮我处理一下这个"), tree);

        assertThat(result.failure()).isEqualTo(RouteBindingFailure.CATALOG_TOO_LARGE);
        assertThat(result.plan().tasks().get(0).governanceBinding().reasonCode())
                .isEqualTo("FAILED_CATALOG_TOO_LARGE");
    }

    private String capturePrompt(CurrentIntentTree tree, Set<String> toolNames, TurnTaskPlan plan) {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn(NO_MATCH_RESPONSE);
        // Deep-stub setup itself calls prompt(...); only the binder's own call is of interest.
        clearInvocations(client);

        binder(toolNames, router).bind("agent", plan, tree);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(client).prompt(captor.capture());
        return captor.getValue();
    }

    private JsonNode candidatesOf(String prompt) throws Exception {
        // The template's schema example also contains JSON, so anchor on the payload marker.
        int start = prompt.indexOf(PAYLOAD_MARKER);
        assertThat(start).as("rendered prompt must embed the task/candidate JSON").isNotNegative();
        JsonNode tasks = objectMapper.readTree(
                prompt.substring(start + PAYLOAD_MARKER.length()).trim());
        return tasks.get(0).get("candidates");
    }

    private JsonNode candidateById(JsonNode candidates, String nodeId) {
        for (JsonNode candidate : candidates) {
            if (nodeId.equals(candidate.get("nodeId").asText())) {
                return candidate;
            }
        }
        throw new AssertionError("Candidate not rendered: " + nodeId);
    }

    private List<String> pathOf(JsonNode candidate) {
        List<String> path = new ArrayList<>();
        candidate.get("path").forEach(segment -> path.add(segment.asText()));
        return path;
    }

    private IntentNodeRouteBinder binder(Set<String> toolNames, String classifierResponse) {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn(classifierResponse);
        return binder(toolNames, router);
    }

    private IntentNodeRouteBinder binder(Set<String> toolNames, ChatModelRouter router) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(toolNames);
        when(catalog.knownToolNames()).thenReturn(toolNames);
        // Every knowledge base referenced by these fixtures is still ACTIVE.
        KnowledgeBaseRepository allActive = mock(KnowledgeBaseRepository.class);
        when(allActive.filterActiveIds(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return new IntentNodeRouteBinder(
                new IntentTreeQualityValidator(catalog, allActive),
                catalog,
                new PromptLoader(new DefaultResourceLoader()),
                router,
                objectMapper,
                new AgentKnowledgeBaseScopeResolver(links, bases),
                mock(IntentMetricsRecorder.class),
                "model",
                false);
    }

    private CurrentIntentTree crossPathTree() {
        return new CurrentIntentTree("agent", List.of(
                domain("sales", "Sales"),
                category("sales-orders", "Orders", "sales"),
                leaf("sales-status", "Status", "Sales order status", "sales-orders",
                        List.of("where is my sales order", "sales order progress"), IntentKind.KB),
                domain("support", "Support"),
                category("support-tickets", "Tickets", "support"),
                leaf("support-status", "Status", "Support ticket status", "support-tickets",
                        List.of("where is my ticket", "ticket progress"), IntentKind.KB)), Map.of());
    }

    private CurrentIntentTree toolTree() {
        IntentNodeDTO export = leaf("export", "Export", "Export orders", null,
                List.of("export the orders", "download the order file"), IntentKind.TOOL);
        export.setAllowedTools(List.of("orderExportTool"));
        export.setScopePolicy(ScopePolicy.STRICT);
        IntentNodeDTO archive = leaf("archive", "Archive", "Archive orders", null,
                List.of("archive the orders", "store the order file"), IntentKind.TOOL);
        archive.setAllowedTools(List.of("orderExportTool"));
        archive.setScopePolicy(ScopePolicy.STRICT);
        return new CurrentIntentTree("agent", List.of(export, archive), Map.of());
    }

    /** A realistic 12-topic tree: four domains, each with one category and three topics. */
    private CurrentIntentTree twelveTopicTree() {
        List<IntentNodeDTO> nodes = new ArrayList<>();
        Map<String, List<String>> knowledgeBaseIds = new LinkedHashMap<>();
        String[] domains = {"订单服务", "售后支持", "财务结算", "人事行政"};
        for (int domainIndex = 0; domainIndex < domains.length; domainIndex++) {
            String domainId = "d-" + domainIndex;
            String categoryId = "c-" + domainIndex;
            nodes.add(domain(domainId, domains[domainIndex]));
            nodes.add(category(categoryId, domains[domainIndex] + "分类", domainId));
            for (int topicIndex = 0; topicIndex < 3; topicIndex++) {
                String topicId = "t-" + domainIndex + "-" + topicIndex;
                IntentNodeDTO topic = leaf(topicId, domains[domainIndex] + "主题" + topicIndex,
                        domains[domainIndex] + "主题" + topicIndex + "的处理范围、责任人与常见流程说明。",
                        categoryId,
                        List.of(domains[domainIndex] + "主题" + topicIndex + "怎么处理",
                                domains[domainIndex] + "主题" + topicIndex + "找谁负责"),
                        IntentKind.KB);
                topic.setNegativeExamples(List.of(domains[domainIndex] + "主题" + topicIndex + "不适用的场景"));
                topic.setAliases(List.of(domains[domainIndex] + "别名" + topicIndex));
                nodes.add(topic);
                knowledgeBaseIds.put(topicId, List.of("kb-default"));
            }
        }
        return new CurrentIntentTree("agent", nodes, knowledgeBaseIds);
    }

    private IntentNodeDTO domain(String id, String name) {
        return IntentNodeDTO.builder().id(id).name(name).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(0).build();
    }

    private IntentNodeDTO category(String id, String name, String parentId) {
        return IntentNodeDTO.builder().id(id).name(name).parentId(parentId)
                .nodeLevel(IntentNodeLevel.CATEGORY).enabled(true).sortOrder(0).build();
    }

    private IntentNodeDTO leaf(String id, String name, String description, String parentId,
                               List<String> examples, IntentKind kind) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .parentId(parentId).examples(examples).intentKind(kind)
                .nodeLevel(parentId == null ? IntentNodeLevel.DOMAIN : IntentNodeLevel.TOPIC)
                .enabled(true).sortOrder(0).build();
    }

    private TurnTaskPlan question(String objective) {
        return plan(objective, TaskOperation.QA, EvidenceSource.KNOWLEDGE_BASE);
    }

    private TurnTaskPlan action(String objective) {
        return plan(objective, TaskOperation.ACT, EvidenceSource.WEB);
    }

    private TurnTaskPlan plan(String objective, TaskOperation operation, EvidenceSource source) {
        TurnTask task = new TurnTask(
                "T1", objective, operation, null, null,
                List.of(new EvidenceRequest("T1:E1", source, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }
}
