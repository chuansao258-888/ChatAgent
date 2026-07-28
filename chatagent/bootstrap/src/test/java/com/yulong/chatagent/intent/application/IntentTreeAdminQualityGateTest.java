package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.intent.model.request.UpsertIntentNodeRequest;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.AgentDTO;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The administrator write path against the <em>real</em> shared quality validator.
 *
 * <p>Mocking the validator here would only prove the facade calls something. What matters is that a
 * write the API accepts is a write the runtime will actually route: a leaf saved without a
 * description or without enough reviewed examples would silently lose auto-route eligibility, so the
 * admin gate must refuse it with the same rule the runtime applies.</p>
 */
class IntentTreeAdminQualityGateTest {

    private static final String ASSISTANT_ID = "assistant-1";

    private IntentNodeRepository intentNodeRepository;
    private IntentTreeCacheManager intentTreeCacheManager;
    private IntentTreeFacadeServiceImpl facadeService;

    @BeforeEach
    void setUp() {
        InternalAssistantService assistantService = mock(InternalAssistantService.class);
        when(assistantService.getRequiredAssistant())
                .thenReturn(AgentDTO.builder().id(ASSISTANT_ID).build());
        intentNodeRepository = mock(IntentNodeRepository.class);
        when(intentNodeRepository.save(any())).thenReturn(true);
        when(intentNodeRepository.update(any())).thenReturn(true);
        IntentKnowledgeBaseRepository intentKnowledgeBaseRepository =
                mock(IntentKnowledgeBaseRepository.class);
        when(intentKnowledgeBaseRepository.findByIntentNodeIds(any())).thenReturn(List.of());
        KnowledgeBaseRepository knowledgeBaseRepository = mock(KnowledgeBaseRepository.class);
        intentTreeCacheManager = mock(IntentTreeCacheManager.class);

        AgentToolCatalogService toolCatalogService = mock(AgentToolCatalogService.class);
        when(toolCatalogService.knownToolNames()).thenReturn(Set.of("orderExportTool"));
        IntentTreeQualityValidator realValidator = new IntentTreeQualityValidator(
                toolCatalogService, mock(KnowledgeBaseRepository.class));

        facadeService = new IntentTreeFacadeServiceImpl(
                assistantService, intentNodeRepository, intentKnowledgeBaseRepository,
                knowledgeBaseRepository, intentTreeCacheManager, mock(IntentNodeRouteBinder.class),
                realValidator, mock(StructuredUserTaskPlanner.class), mock(IntentMetricsRecorder.class),
                mock(IntentStructuralDiagnostics.class));
    }

    @Test
    void shouldRejectCreatingALeafWithoutADescription() {
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());

        UpsertIntentNodeRequest request = domainRequest();
        request.setDescription("   ");

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("blank_leaf_description");
        verify(intentNodeRepository, never()).save(any());
    }

    @Test
    void shouldRejectCreatingALeafWithNoReviewedExamples() {
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());

        UpsertIntentNodeRequest request = domainRequest();
        request.setExamples(List.of());

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("insufficient_reviewed_examples");
        verify(intentNodeRepository, never()).save(any());
    }

    @Test
    void shouldRejectCreatingALeafWithOnlyOneReviewedExample() {
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());

        UpsertIntentNodeRequest request = domainRequest();
        request.setExamples(List.of("only one"));

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("insufficient_reviewed_examples");
        verify(intentNodeRepository, never()).save(any());
    }

    @Test
    void shouldRejectAnUpdateThatBlanksAnExistingDescription() {
        IntentNodeDTO existing = node("domain-1", null, IntentNodeLevel.DOMAIN, "订单服务",
                "订单相关问题", List.of("订单在哪", "订单进度"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(existing));

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setDescription("");

        assertThatThrownBy(() -> facadeService.updateIntentNode("domain-1", request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("blank_leaf_description");
        verify(intentNodeRepository, never()).update(any());
    }

    @Test
    void shouldRejectAnUpdateThatDropsBelowTheReviewedExampleMinimum() {
        IntentNodeDTO existing = node("domain-1", null, IntentNodeLevel.DOMAIN, "订单服务",
                "订单相关问题", List.of("订单在哪", "订单进度"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(existing));

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setExamples(List.of("只剩一个"));

        assertThatThrownBy(() -> facadeService.updateIntentNode("domain-1", request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("insufficient_reviewed_examples");
        verify(intentNodeRepository, never()).update(any());
    }

    @Test
    void shouldAcceptTheDomainThenCategoryThenTopicBuildOrder() {
        // Incremental building must stay possible: each level is created in turn, and a node with
        // no children yet is a routable leaf, so each carries a description and two examples.
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());
        facadeService.createIntentNode(domainRequest());
        verify(intentNodeRepository).save(any());

        IntentNodeDTO domain = node("domain-1", null, IntentNodeLevel.DOMAIN, "订单服务",
                "订单相关问题", List.of("订单在哪", "订单进度"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(domain));
        UpsertIntentNodeRequest category = new UpsertIntentNodeRequest();
        category.setParentId("domain-1");
        category.setNodeLevel(IntentNodeLevel.CATEGORY);
        category.setName("订单查询");
        category.setDescription("订单查询类问题");
        category.setExamples(List.of("查订单状态", "查订单明细"));
        facadeService.createIntentNode(category);

        IntentNodeDTO categoryNode = node("category-1", "domain-1", IntentNodeLevel.CATEGORY, "订单查询",
                "订单查询类问题", List.of("查订单状态", "查订单明细"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID))
                .thenReturn(List.of(domain, categoryNode));
        UpsertIntentNodeRequest topic = new UpsertIntentNodeRequest();
        topic.setParentId("category-1");
        topic.setNodeLevel(IntentNodeLevel.TOPIC);
        topic.setName("采购订单查询");
        topic.setDescription("采购订单状态与流程");
        topic.setExamples(List.of("我的采购单到哪了", "采购单进度查询"));
        topic.setIntentKind(IntentKind.KB);
        facadeService.createIntentNode(topic);

        // Three healthy writes: each one is accepted and each one persists, exercising the full
        // DOMAIN → CATEGORY → TOPIC build order against the shared quality gate. The cache-evict
        // contract is owned elsewhere; here the gate is the contract under test.
        verify(intentNodeRepository, times(3)).save(any());
    }

    @Test
    void shouldStillAllowRepairingATreeThatAlreadyCarriesTheSameFinding() {
        // An already-thin sibling must not lock the administrator out of editing another node.
        IntentNodeDTO thin = node("thin", null, IntentNodeLevel.DOMAIN, "很薄的域",
                null, List.of(), null);
        IntentNodeDTO healthy = node("healthy", null, IntentNodeLevel.DOMAIN, "健康的域",
                "健康描述", List.of("例子一", "例子二"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(thin, healthy));

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setName("健康的域改名");
        facadeService.updateIntentNode("healthy", request);

        verify(intentNodeRepository).update(any());
    }

    @Test
    void shouldRejectATopicReferencingAToolTheRegistryDoesNotKnow() {
        IntentNodeDTO domain = node("domain-1", null, IntentNodeLevel.DOMAIN, "工具域",
                "工具相关", List.of("做点什么", "执行操作"), null);
        IntentNodeDTO category = node("category-1", "domain-1", IntentNodeLevel.CATEGORY, "工具分类",
                "工具分类描述", List.of("分类例子一", "分类例子二"), null);
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(domain, category));

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setParentId("category-1");
        request.setNodeLevel(IntentNodeLevel.TOPIC);
        request.setName("导出订单");
        request.setDescription("导出订单文件");
        request.setExamples(List.of("导出订单", "下载订单文件"));
        request.setIntentKind(IntentKind.TOOL);
        request.setAllowedTools(List.of("deletedTool"));

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("unknown_tool_reference");
        verify(intentNodeRepository, never()).save(any());
    }

    private UpsertIntentNodeRequest domainRequest() {
        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.DOMAIN);
        request.setName("订单服务");
        request.setDescription("订单相关问题");
        request.setExamples(List.of("订单在哪", "订单进度"));
        return request;
    }

    private IntentNodeDTO node(String id, String parentId, IntentNodeLevel level, String name,
                               String description, List<String> examples, IntentKind kind) {
        return IntentNodeDTO.builder()
                .id(id).agentId(ASSISTANT_ID).parentId(parentId).nodeLevel(level)
                .name(name).description(description).examples(examples).intentKind(kind)
                .enabled(true).sortOrder(0)
                .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now())
                .build();
    }
}
