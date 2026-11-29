CREATE TABLE t_stored_resource (
    handle VARCHAR(22) PRIMARY KEY,
    scope_id VARCHAR(128) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    bucket VARCHAR(255) NOT NULL,
    object_key VARCHAR(768) NOT NULL,
    mime_type VARCHAR(255) NOT NULL,
    original_name VARCHAR(512) NOT NULL,
    size BIGINT NOT NULL CHECK (size >= 0),
    content_hash VARCHAR(64) NOT NULL,
    dedup_key VARCHAR(64),
    state VARCHAR(16) NOT NULL DEFAULT 'staging',
    orphan_after TIMESTAMP NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_resource_state CHECK (state IN ('staging', 'active', 'deleting', 'deleted')),
    UNIQUE (bucket, object_key)
);
CREATE UNIQUE INDEX uk_resource_content ON t_stored_resource(scope_id, dedup_key)
    WHERE dedup_key IS NOT NULL AND state IN ('staging', 'active');
CREATE INDEX idx_resource_cleanup ON t_stored_resource(state, orphan_after);

CREATE TABLE t_resource_binding (
    handle VARCHAR(22) NOT NULL REFERENCES t_stored_resource(handle),
    owner_type VARCHAR(32) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    relation VARCHAR(32) NOT NULL,
    claim_key VARCHAR(64) NOT NULL DEFAULT '',
    expires_at TIMESTAMP,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(handle, owner_type, owner_id, relation, claim_key)
);
CREATE INDEX idx_resource_binding_owner ON t_resource_binding(owner_type, owner_id);
CREATE INDEX idx_resource_binding_expiry ON t_resource_binding(expires_at) WHERE expires_at IS NOT NULL;

CREATE TABLE t_resource_access_grant (
    token_hash VARCHAR(64) PRIMARY KEY,
    handle VARCHAR(22) NOT NULL REFERENCES t_stored_resource(handle),
    user_id VARCHAR(64) NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    revoked_at TIMESTAMP,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_resource_grant_expiry ON t_resource_access_grant(expires_at);

-- Old extraction artifacts stay readable. New artifacts store object references, not image BYTEA.
ALTER TABLE t_knowledge_document_asset ADD COLUMN resource_ref VARCHAR(64);
ALTER TABLE t_knowledge_document_asset ALTER COLUMN content DROP NOT NULL;
ALTER TABLE t_knowledge_document_asset ADD CONSTRAINT ck_extraction_asset_storage
    CHECK (content IS NOT NULL OR resource_ref IS NOT NULL);

CREATE TABLE t_chat_attachment (
    id VARCHAR(20) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(20),
    message_id VARCHAR(20),
    name VARCHAR(512) NOT NULL,
    file_type VARCHAR(32) NOT NULL,
    mime_type VARCHAR(255) NOT NULL,
    size BIGINT NOT NULL,
    file_hash VARCHAR(64) NOT NULL,
    resource_ref VARCHAR(64) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    extraction_json JSONB,
    error_message VARCHAR(512),
    expires_at TIMESTAMP,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_chat_attachment_kind CHECK(kind IN ('image', 'document')),
    CONSTRAINT ck_chat_attachment_status CHECK(status IN ('parsing', 'ready', 'failed', 'expired', 'deleted'))
);
CREATE INDEX idx_chat_attachment_owner ON t_chat_attachment(user_id, id);
CREATE INDEX idx_chat_attachment_message ON t_chat_attachment(message_id);
CREATE INDEX idx_chat_attachment_expiry ON t_chat_attachment(expires_at) WHERE expires_at IS NOT NULL;
ALTER TABLE t_message ADD COLUMN images JSONB NOT NULL DEFAULT '[]';
ALTER TABLE t_message ADD COLUMN attachments JSONB NOT NULL DEFAULT '[]';
COMMENT ON TABLE t_stored_resource IS '稳定 resource:// 句柄与私有对象存储映射；物理位置不进入正文';
COMMENT ON TABLE t_resource_binding IS '文档、消息、临时附件的资源归属与独立有效期';
