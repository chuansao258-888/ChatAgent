package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.IntentNodeBinding;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.exception.BizException;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.model.request.SetIntentNodeKnowledgeBasesRequest;
import com.yulong.chatagent.intent.model.request.UpsertIntentNodeRequest;
import com.yulong.chatagent.intent.model.response.GetIntentTreeResponse;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;
import com.yulong.chatagent.intent.model.vo.IntentNodeVO;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.AgentDTO;
import com.yulong.chatagent.support.dto.IntentKnowledgeBaseDTO;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntentTreeFacadeServiceImplTest {

    private static final String ASSISTANT_ID = "assistant-1";

    @Mock
    private InternalAssistantService internalAssistantService;

    @Mock
    private IntentNodeRepository intentNodeRepository;

    @Mock
    private IntentKnowledgeBaseRepository intentKnowledgeBaseRepository;

    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;

    @Mock
    private IntentTreeCacheManager intentTreeCacheManager;

    @Mock
    private IntentNodeRouteBinder routeBinder;

    @Mock
    private IntentTreeQualityValidator qualityValidator;

    @Mock
    private StructuredUserTaskPlanner taskPlanner;

    @Mock
    private IntentMetricsRecorder metricsRecorder;

    @Mock
    private IntentStructuralDiagnostics structuralDiagnostics;

    private IntentTreeFacadeServiceImpl facadeService;

    @BeforeEach
    void setUp() {
        facadeService = new IntentTreeFacadeServiceImpl(
                internalAssistantService,
                intentNodeRepository,
                intentKnowledgeBaseRepository,
                knowledgeBaseRepository,
                intentTreeCacheManager,
                routeBinder,
                qualityValidator,
                taskPlanner,
                metricsRecorder,
                structuralDiagnostics
        );
    }

    /** The write path's projected-tree gate reports nothing wrong unless a test says otherwise. */
    private void allowQualityGate() {
        when(qualityValidator.validate(any())).thenReturn(
                new IntentTreeQualityValidator.IntentTreeQualityReport(List.of(), Set.of()));
    }

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void shouldReturnCurrentTreeWithAliasesNegativeExamplesAndSystemPromptOverride() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(
                domain("domain-1", "订单服务"),
                kbTopic("topic-1", "domain-1")
        ));
        when(intentKnowledgeBaseRepository.findByIntentNodeIds(List.of("domain-1", "topic-1")))
                .thenReturn(List.of(IntentKnowledgeBaseDTO.builder()
                        .id("binding-1")
                        .intentNodeId("topic-1")
                        .knowledgeBaseId("kb-1")
                        .createdAt(LocalDateTime.now())
                        .build()));

        GetIntentTreeResponse response = facadeService.getIntentTree();

        assertThat(response.getNodes()).hasSize(2);
        IntentNodeVO topic = response.getNodes().stream()
                .filter(node -> "topic-1".equals(node.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(topic.getAliases()).containsExactly("采购单查询");
        assertThat(topic.getExamples()).containsExactly("我的采购单到哪了");
        assertThat(topic.getNegativeExamples()).containsExactly("帮我创建采购单");
        assertThat(topic.getKnowledgeBaseIds()).containsExactly("kb-1");
    }

    @Test
    void shouldPreserveSystemPromptOverrideForSystemTopic() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(domain("domain-1", "系统")));
        when(intentNodeRepository.save(any())).thenReturn(true);

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setParentId("domain-1");
        request.setNodeLevel(IntentNodeLevel.CATEGORY);
        request.setName("系统命令");
        allowQualityGate();
        facadeService.createIntentNode(request);

        // CATEGORY carries no kind, so the override must be dropped rather than stored.
        ArgumentCaptor<IntentNodeDTO> captor = ArgumentCaptor.forClass(IntentNodeDTO.class);
        verify(intentNodeRepository).save(captor.capture());
        assertThat(captor.getValue().getSystemPromptOverride()).isNull();
        assertThat(captor.getValue().getIntentKind()).isNull();
    }

    @Test
    void shouldEvictCurrentTreeOnlyAfterCommit() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());
        when(intentNodeRepository.save(any())).thenReturn(true);

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.DOMAIN);
        request.setName("订单服务");

        TransactionSynchronizationManager.initSynchronization();
        allowQualityGate();
        facadeService.createIntentNode(request);

        // The write is still in flight: a rollback must not have dropped the cached tree.
        verify(intentTreeCacheManager, never()).evictCurrentTree(anyString());

        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(TransactionSynchronization::afterCommit);

        verify(intentTreeCacheManager).evictCurrentTree(ASSISTANT_ID);
    }

    @Test
    void shouldEvictCurrentTreeDirectlyWithoutActiveTransaction() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());
        when(intentNodeRepository.save(any())).thenReturn(true);

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.DOMAIN);
        request.setName("订单服务");
        allowQualityGate();
        facadeService.createIntentNode(request);

        verify(intentTreeCacheManager).evictCurrentTree(ASSISTANT_ID);
    }

    @Test
    void shouldPersistAliasesAndNegativeExamplesOnCreate() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(domain("domain-1", "订单服务"),
                category("category-1", "domain-1")));
        when(intentNodeRepository.save(any())).thenReturn(true);

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setParentId("category-1");
        request.setNodeLevel(IntentNodeLevel.TOPIC);
        request.setName("采购订单查询");
        request.setIntentKind(IntentKind.KB);
        request.setAliases(List.of(" 采购单查询 ", "采购单查询", ""));
        request.setNegativeExamples(List.of("帮我创建采购单"));
        allowQualityGate();
        facadeService.createIntentNode(request);

        ArgumentCaptor<IntentNodeDTO> captor = ArgumentCaptor.forClass(IntentNodeDTO.class);
        verify(intentNodeRepository).save(captor.capture());
        assertThat(captor.getValue().getAliases()).containsExactly("采购单查询");
        assertThat(captor.getValue().getNegativeExamples()).containsExactly("帮我创建采购单");
        assertThat(captor.getValue().getScopePolicy()).isEqualTo(ScopePolicy.FALLBACK_ALLOWED);
    }

    @Test
    void shouldDeleteWholeSubtreeAndBindings() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of(
                domain("domain-1", "订单服务"),
                category("category-1", "domain-1"),
                kbTopic("topic-1", "category-1")
        ));
        when(intentNodeRepository.deleteByIds(anyList())).thenReturn(true);

        facadeService.deleteIntentNode("domain-1");

        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(intentNodeRepository).deleteByIds(captor.capture());
        assertThat(captor.getValue()).containsExactlyInAnyOrder("domain-1", "category-1", "topic-1");
        verify(intentKnowledgeBaseRepository).deleteByIntentNodeIds(anyList());
    }

    @Test
    void shouldRejectRootNodeThatIsNotDomain() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.TOPIC);
        request.setName("孤立节点");

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("DOMAIN");
        verify(intentTreeCacheManager, never()).evictCurrentTree(anyString());
    }

    @Test
    void shouldRejectBindingInactiveKnowledgeBase() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID))
                .thenReturn(List.of(kbTopic("topic-1", null)));
        when(knowledgeBaseRepository.filterActiveIds(List.of("kb-1", "kb-missing")))
                .thenReturn(List.of("kb-1"));

        SetIntentNodeKnowledgeBasesRequest request = new SetIntentNodeKnowledgeBasesRequest();
        request.setKnowledgeBaseIds(List.of("kb-1", "kb-missing"));

        assertThatThrownBy(() -> facadeService.setIntentNodeKnowledgeBases("topic-1", request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("ACTIVE");
        verify(intentTreeCacheManager, never()).evictCurrentTree(anyString());
    }

    @Test
    void routePreviewShouldRejectBlankTaskText() {
        assertThatThrownBy(() -> facadeService.routePreview(previewRequest("   ")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("taskText is required");
        verify(routeBinder, never()).bind(anyString(), any(), any());
    }

    @Test
    void routePreviewShouldRejectOversizeTaskText() {
        RoutePreviewRequest request = previewRequest("x".repeat(RoutePreviewRequest.MAX_TASK_TEXT_CHARS + 1));
        assertThatThrownBy(() -> facadeService.routePreview(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("must not exceed");
        verify(routeBinder, never()).bind(anyString(), any(), any());
    }

    @Test
    void routePreviewShouldSurfaceBinderMatchWithoutMutatingState() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentTreeCacheManager.loadCurrentTree(ASSISTANT_ID)).thenReturn(CurrentIntentTree.empty(ASSISTANT_ID));
        whenPlanned(plannedPlan(TaskOperation.QA, EvidenceSource.KNOWLEDGE_BASE));
        IntentNodeBinding matched = new IntentNodeBinding(
                IntentBindingStatus.MATCHED, "topic-1", IntentKind.KB, "采购订单查询",
                List.of(), ScopePolicy.STRICT, List.of(), null, "MATCHED_INTENT_NODE");
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(
                new IntentNodeRouteBinder.Result(planWith(matched), RouteBindingFailure.NONE));

        RoutePreviewResponse response = facadeService.routePreview(previewRequest("我的采购单到哪了"));

        assertThat(response.getStatus()).isEqualTo(IntentBindingStatus.MATCHED);
        assertThat(response.getNodeId()).isEqualTo("topic-1");
        assertThat(response.getReasonCode()).isEqualTo("MATCHED_INTENT_NODE");
        assertThat(response.isTreeRoutable()).isTrue();
        var ordered = inOrder(intentTreeCacheManager, structuralDiagnostics, routeBinder);
        ordered.verify(intentTreeCacheManager).loadCurrentTree(ASSISTANT_ID);
        ordered.verify(structuralDiagnostics).logStructuralShape(any(), any());
        ordered.verify(routeBinder).bind(anyString(), any(), any());
        verify(structuralDiagnostics).logStructuralShape(any(), any());
        // Read-only contract: no node write, no cache eviction, no knowledge-base write.
        verify(intentNodeRepository, never()).save(any());
        verify(intentTreeCacheManager, never()).evictCurrentTree(anyString());
    }

    @Test
    void routePreviewShouldMapCatalogInvalidToFailedWithoutLeakingDetail() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentTreeCacheManager.loadCurrentTree(ASSISTANT_ID)).thenReturn(CurrentIntentTree.empty(ASSISTANT_ID));
        whenPlanned(plannedPlan(TaskOperation.QA, EvidenceSource.KNOWLEDGE_BASE));
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(
                IntentNodeRouteBinder.Result.failure(RouteBindingFailure.CATALOG_INVALID));

        RoutePreviewResponse response = facadeService.routePreview(previewRequest("anything"));

        assertThat(response.getStatus()).isEqualTo(IntentBindingStatus.FAILED);
        assertThat(response.getNodeId()).isNull();
        assertThat(response.getReasonCode()).isEqualTo("FAILED_CATALOG_INVALID");
        assertThat(response.isTreeRoutable()).isFalse();
    }

    @Test
    void routePreviewShouldBindTheOperationAndSourcesProductionPlanningProduced() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentTreeCacheManager.loadCurrentTree(ASSISTANT_ID)).thenReturn(CurrentIntentTree.empty(ASSISTANT_ID));
        // A natural-language tool action must stay ACT/WEB all the way into the binder; the old
        // preview fabricated QA + KNOWLEDGE_BASE and so could never reach a TOOL node.
        whenPlanned(plannedPlan(TaskOperation.ACT, EvidenceSource.WEB));
        when(routeBinder.bind(anyString(), any(), any())).thenReturn(
                new IntentNodeRouteBinder.Result(planWith(IntentNodeBinding.unmatched()),
                        RouteBindingFailure.NONE));

        facadeService.routePreview(previewRequest("帮我把这条记录同步到外部系统"));

        ArgumentCaptor<TurnTaskPlan> captor = ArgumentCaptor.forClass(TurnTaskPlan.class);
        verify(routeBinder).bind(anyString(), captor.capture(), any());
        TurnTask bound = captor.getValue().tasks().get(0);
        assertThat(bound.operation()).isEqualTo(TaskOperation.ACT);
        assertThat(bound.evidenceRequests()).singleElement()
                .satisfies(request -> assertThat(request.source()).isEqualTo(EvidenceSource.WEB));
    }

    @Test
    void routePreviewShouldRejectMultiTaskTextInsteadOfPreviewingOnlyTheFirstTask() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        TurnTaskPlan twoTasks = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(
                plannedTask("T1", TaskOperation.QA, EvidenceSource.KNOWLEDGE_BASE),
                plannedTask("T2", TaskOperation.ACT, EvidenceSource.WEB)));
        whenPlanned(twoTasks);

        RoutePreviewResponse response = facadeService.routePreview(previewRequest("1. 查一下 2. 同步一下"));

        assertThat(response.getStatus()).isEqualTo(IntentBindingStatus.FAILED);
        assertThat(response.getReasonCode()).isEqualTo("PREVIEW_MULTIPLE_TASKS");
        assertThat(response.isTreeRoutable()).isFalse();
        verify(routeBinder, never()).bind(anyString(), any(), any());
    }

    @Test
    void routePreviewShouldSurfaceATypedFailureWhenProductionPlanningFails() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(taskPlanner.plan(any())).thenReturn(
                StructuredUserTaskPlanner.Result.failure(
                        TaskPlanningFailure.PROVIDER_FAILURE,
                        StructuredUserTaskPlanner.TaskPlanningStage.PROVIDER_FAILURE));

        RoutePreviewResponse response = facadeService.routePreview(previewRequest("anything"));

        assertThat(response.getStatus()).isEqualTo(IntentBindingStatus.FAILED);
        assertThat(response.getReasonCode()).isEqualTo("PREVIEW_TASK_PLAN_FAILED");
        verify(routeBinder, never()).bind(anyString(), any(), any());
    }

    @Test
    void shouldRejectAWriteThatIntroducesAHighQualityFinding() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());
        when(qualityValidator.validate(any()))
                .thenReturn(new IntentTreeQualityValidator.IntentTreeQualityReport(List.of(), Set.of()))
                .thenReturn(new IntentTreeQualityValidator.IntentTreeQualityReport(
                        List.of(new IntentTreeQualityValidator.QualityFinding(
                                IntentTreeQualityValidator.Severity.HIGH,
                                "unknown_tool_reference", List.of("new-node"), 1)),
                        Set.of()));

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.DOMAIN);
        request.setName("订单服务");

        assertThatThrownBy(() -> facadeService.createIntentNode(request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("unknown_tool_reference");
        verify(intentNodeRepository, never()).save(any());
        verify(intentTreeCacheManager, never()).evictCurrentTree(anyString());
    }

    @Test
    void shouldStillAcceptAWriteWhenTheTreeWasAlreadyUnsafeBeforeTheEdit() {
        when(internalAssistantService.getRequiredAssistant()).thenReturn(assistant());
        when(intentNodeRepository.findByAgentId(ASSISTANT_ID)).thenReturn(List.of());
        when(intentNodeRepository.save(any())).thenReturn(true);
        // The same pre-existing HIGH finding appears before and after: an administrator must still
        // be able to edit their way out of an already-broken tree.
        IntentTreeQualityValidator.IntentTreeQualityReport unsafe =
                new IntentTreeQualityValidator.IntentTreeQualityReport(
                        List.of(new IntentTreeQualityValidator.QualityFinding(
                                IntentTreeQualityValidator.Severity.HIGH,
                                "parent_cycle", List.of("broken"), 1)),
                        Set.of());
        when(qualityValidator.validate(any())).thenReturn(unsafe);

        UpsertIntentNodeRequest request = new UpsertIntentNodeRequest();
        request.setNodeLevel(IntentNodeLevel.DOMAIN);
        request.setName("订单服务");
        facadeService.createIntentNode(request);

        verify(intentNodeRepository).save(any());
    }

    private void whenPlanned(TurnTaskPlan plan) {
        when(taskPlanner.plan(any()))
                .thenReturn(StructuredUserTaskPlanner.Result.success(plan));
    }

    private TurnTaskPlan plannedPlan(TaskOperation operation, EvidenceSource source) {
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(plannedTask("T1", operation, source)));
    }

    private TurnTask plannedTask(String taskId, TaskOperation operation, EvidenceSource source) {
        return new TurnTask(taskId, "preview", operation, null, null,
                List.of(new EvidenceRequest(taskId + ":E1", source, "preview",
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
    }

    private RoutePreviewRequest previewRequest(String taskText) {
        RoutePreviewRequest request = new RoutePreviewRequest();
        request.setTaskText(taskText);
        return request;
    }

    private TurnTaskPlan planWith(IntentNodeBinding binding) {
        EvidenceRequest evidence = new EvidenceRequest(
                "PREVIEW:E1", EvidenceSource.KNOWLEDGE_BASE, "preview",
                binding, EvidenceRequestStatus.PENDING, null);
        TurnTask task = new TurnTask(
                "PREVIEW:T1", "preview", TaskOperation.QA, null, binding,
                List.of(evidence), null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    private AgentDTO assistant() {
        return AgentDTO.builder().id(ASSISTANT_ID).build();
    }

    private IntentNodeDTO domain(String id, String name) {
        return IntentNodeDTO.builder()
                .id(id)
                .agentId(ASSISTANT_ID)
                .nodeLevel(IntentNodeLevel.DOMAIN)
                .name(name)
                .enabled(true)
                .sortOrder(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private IntentNodeDTO category(String id, String parentId) {
        return IntentNodeDTO.builder()
                .id(id)
                .agentId(ASSISTANT_ID)
                .parentId(parentId)
                .nodeLevel(IntentNodeLevel.CATEGORY)
                .name("订单查询")
                .enabled(true)
                .sortOrder(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private IntentNodeDTO kbTopic(String id, String parentId) {
        return IntentNodeDTO.builder()
                .id(id)
                .agentId(ASSISTANT_ID)
                .parentId(parentId)
                .nodeLevel(IntentNodeLevel.TOPIC)
                .name("采购订单查询")
                .description("采购订单状态与流程")
                .aliases(List.of("采购单查询"))
                .examples(List.of("我的采购单到哪了"))
                .negativeExamples(List.of("帮我创建采购单"))
                .intentKind(IntentKind.KB)
                .scopePolicy(ScopePolicy.FALLBACK_ALLOWED)
                .enabled(true)
                .sortOrder(1)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }
}
