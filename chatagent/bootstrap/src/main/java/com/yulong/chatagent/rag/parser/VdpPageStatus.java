package com.yulong.chatagent.rag.parser;

/**
 * Result status for one visually parsed page or image.
 */
public enum VdpPageStatus {
    SUCCESS,
    EMPTY_CONFIRMED,
    FAILED,
    DEGRADED
}
