package com.documind.kb.controller.dto;

import java.time.OffsetDateTime;

/** Complete replacement of governance metadata. Null optional values clear those fields. */
public record KnowledgeDocumentGovernanceRequest(
        String docFamilyId,
        String versionLabel,
        String supersedesDocId,
        String lifecycleStatus,
        OffsetDateTime effectiveFrom,
        OffsetDateTime effectiveTo,
        Integer authorityTier) {}
