package com.documind.rag.service;

/** Terminal state assigned by the host. Only NO_EVIDENCE may trigger an isolated general answer. */
public enum EvidenceState {
    GROUNDED, PARTIAL, NO_EVIDENCE,
    /** Search completed, but the material cannot settle the question or authorize outside knowledge. */
    INSUFFICIENT, UNVERIFIED;

    public boolean supported() {
        return this == GROUNDED || this == PARTIAL;
    }
}
