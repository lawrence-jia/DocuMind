-- Existing knowledge bases remain document-only until an administrator opts in.
ALTER TABLE t_knowledge_base
    ADD COLUMN fallback_policy varchar(24) NOT NULL DEFAULT 'STRICT_ABSTAIN'
        CHECK (fallback_policy IN ('STRICT_ABSTAIN', 'GENERAL_FALLBACK'));
