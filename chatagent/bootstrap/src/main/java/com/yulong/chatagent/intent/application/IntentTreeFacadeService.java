package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.model.request.SetIntentNodeKnowledgeBasesRequest;
import com.yulong.chatagent.intent.model.request.UpsertIntentNodeRequest;
import com.yulong.chatagent.intent.model.response.CreateIntentNodeResponse;
import com.yulong.chatagent.intent.model.response.GetIntentTreeResponse;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;

/**
 * Administrator-facing management of the single current intent tree.
 *
 * <p>Writes take effect for the next turn once their transaction commits; there
 * is no draft, publish or version-activation step.</p>
 */
public interface IntentTreeFacadeService {

    GetIntentTreeResponse getIntentTree();

    CreateIntentNodeResponse createIntentNode(UpsertIntentNodeRequest request);

    void updateIntentNode(String nodeId, UpsertIntentNodeRequest request);

    void deleteIntentNode(String nodeId);

    void setIntentNodeKnowledgeBases(String nodeId, SetIntentNodeKnowledgeBasesRequest request);

    /**
     * Read-only dry-run of the production route decision for one bounded task text. It reuses
     * the same {@code IntentNodeRouteBinder} and {@code IntentTreeQualityValidator} as a routed
     * turn, reads the current tree/catalog, and never persists, dispatches or mutates cache.
     */
    RoutePreviewResponse routePreview(RoutePreviewRequest request);
}
