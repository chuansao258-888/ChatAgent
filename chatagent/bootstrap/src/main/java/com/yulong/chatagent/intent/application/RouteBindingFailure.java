package com.yulong.chatagent.intent.application;

public enum RouteBindingFailure {
    NONE,
    MALFORMED,
    TIMEOUT,
    PROVIDER_FAILURE,
    /** The compatible tree serializes beyond the classifier's fixed input budget. */
    CATALOG_TOO_LARGE,
    /** The current tree carries a finding that makes routing unsafe this turn. */
    CATALOG_INVALID
}
