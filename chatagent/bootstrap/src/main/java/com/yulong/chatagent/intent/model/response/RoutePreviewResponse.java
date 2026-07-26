package com.yulong.chatagent.intent.model.response;

import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * Typed outcome of a read-only route preview.
 *
 * <p>The response exposes only the routing decision and a bounded reason code. It deliberately
 * does not return the rendered classifier prompt, the provider's raw output, or any candidate
 * node content beyond an identifier: this is a diagnostic, not a window into prompt or data.</p>
 */
@Data
@AllArgsConstructor
public class RoutePreviewResponse {

    /** High-level outcome the binder produced for the previewed task. */
    private IntentBindingStatus status;

    /** Node identifier when the binder matched a single node; otherwise {@code null}. */
    private String nodeId;

    /**
     * Bounded reason code shared with the runtime route path (e.g. {@code MATCHED_INTENT_NODE},
     * {@code AMBIGUOUS_INTENT_CANDIDATES}, {@code FAILED_CATALOG_INVALID}). Never the provider
     * raw output or the rendered prompt.
     */
    private String reasonCode;

    /**
     * Outcome of the catalog-quality gate the runtime shares with the admin write path.
     * {@code true} means the tree routed (or produced a typed AMBIGUOUS); {@code false} means a
     * HIGH/unknown finding or input-budget violation made the catalog unsafe this turn.
     */
    private boolean treeRoutable;
}
