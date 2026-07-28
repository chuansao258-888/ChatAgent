package com.yulong.chatagent.intent.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** POS-AC-001..004 privacy, template, category, and DEBUG behavior for ADMIN route preview. */
class IntentTreeRoutePreviewDiagnosticsTest {

    private static final String PRIVATE_TEXT = "PRIVATE_PREVIEW_TEXT";
    private static final String PRIVATE_AGENT = "PRIVATE_AGENT_ID";
    private Logger logger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger(IntentStructuralDiagnostics.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    void previewEmitsOnePinnedPrivacySafeShapeAndDebugDoesNotChangeTheResponse() {
        IntentTreeFacadeServiceImpl facade = facade();
        RoutePreviewRequest request = new RoutePreviewRequest();
        request.setTaskText(PRIVATE_TEXT);

        logger.setLevel(Level.DEBUG);
        RoutePreviewResponse debugResponse = facade.routePreview(request);
        List<String> debugLines = structuralLines();

        logger.setLevel(Level.INFO);
        RoutePreviewResponse infoResponse = facade.routePreview(request);

        assertThat(debugLines).singleElement().satisfies(line -> {
            assertThat(line).startsWith("Turn route structural shape: taskCount=1, operationCounts=");
            assertThat(line).contains(
                    "evidenceSourceCounts=", "evidenceRequestCount=1", "missingDimensionCount=0",
                    "nodeCount=0", "enabledNodeCount=0", "rootCount=0", "leafCount=0",
                    "leafKindCounts=", "kbBoundLeafCount=0", "toolConfiguredLeafCount=0");
            assertThat(line).doesNotContain(PRIVATE_TEXT, PRIVATE_AGENT, "T1", "E1", "policy");
        });
        assertThat(structuralLines()).hasSize(1);
        assertThat(logger.getName()).isEqualTo(
                "com.yulong.chatagent.intent.application.IntentStructuralDiagnostics");
        assertThat(infoResponse.getStatus()).isEqualTo(debugResponse.getStatus());
        assertThat(infoResponse.getNodeId()).isEqualTo(debugResponse.getNodeId());
        assertThat(infoResponse.getReasonCode()).isEqualTo(debugResponse.getReasonCode());
        assertThat(infoResponse.isTreeRoutable()).isEqualTo(debugResponse.isTreeRoutable());
    }

    private List<String> structuralLines() {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("Turn route structural shape:"))
                .toList();
    }

    private IntentTreeFacadeServiceImpl facade() {
        InternalAssistantService assistants = mock(InternalAssistantService.class);
        when(assistants.getRequiredAssistant()).thenReturn(AgentDTO.builder().id(PRIVATE_AGENT).build());
        StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
        when(planner.plan(any())).thenReturn(StructuredUserTaskPlanner.Result.success(plan()));
        IntentTreeCacheManager cache = mock(IntentTreeCacheManager.class);
        when(cache.loadCurrentTree(PRIVATE_AGENT)).thenReturn(CurrentIntentTree.empty(PRIVATE_AGENT));
        IntentNodeRouteBinder binder = mock(IntentNodeRouteBinder.class);
        when(binder.bind(anyString(), any(), any()))
                .thenReturn(IntentNodeRouteBinder.Result.failure(RouteBindingFailure.CATALOG_INVALID));
        return new IntentTreeFacadeServiceImpl(
                assistants, mock(IntentNodeRepository.class), mock(IntentKnowledgeBaseRepository.class),
                mock(KnowledgeBaseRepository.class), cache, binder, mock(IntentTreeQualityValidator.class),
                planner, mock(IntentMetricsRecorder.class), new IntentStructuralDiagnostics());
    }

    private TurnTaskPlan plan() {
        EvidenceRequest evidence = new EvidenceRequest(
                "E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                EvidenceRequestStatus.PENDING, null);
        TurnTask task = new TurnTask(
                "T1", PRIVATE_TEXT, TaskOperation.QA, null, null,
                List.of(evidence), null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }
}
