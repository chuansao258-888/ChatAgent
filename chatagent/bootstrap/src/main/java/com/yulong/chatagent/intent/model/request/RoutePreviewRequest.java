package com.yulong.chatagent.intent.model.request;

import lombok.Data;

/**
 * Read-only diagnostic payload for the route-preview admin endpoint.
 *
 * <p>This carries a bounded task text only. It never carries a planned task, evidence
 * request or clarification identity: the preview is a dry-run of routing against the
 * current tree, not an execution or storage entry point. The character bound is enforced
 * in the service layer alongside the other request validations in this package.</p>
 */
@Data
public class RoutePreviewRequest {

    /** Upper bound on the submitted task text, mirroring the documented route-preview budget. */
    public static final int MAX_TASK_TEXT_CHARS = 4_000;

    private String taskText;
}
