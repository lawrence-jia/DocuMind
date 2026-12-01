CREATE TABLE t_knowledge_data_source (
    id VARCHAR(20) PRIMARY KEY,
    kb_id VARCHAR(20) NOT NULL REFERENCES t_knowledge_base(id),
    name VARCHAR(100) NOT NULL,
    kind VARCHAR(12) NOT NULL CHECK (kind IN ('urls', 'feed')),
    addresses TEXT NOT NULL,
    interval_minutes INTEGER NOT NULL CHECK (interval_minutes IN (0, 15, 60, 360, 1440)),
    paused BOOLEAN NOT NULL DEFAULT FALSE,
    next_sync_at TIMESTAMPTZ,
    create_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_knowledge_data_source_kb ON t_knowledge_data_source(kb_id);
CREATE INDEX idx_knowledge_data_source_due ON t_knowledge_data_source(next_sync_at)
    WHERE paused = FALSE AND next_sync_at IS NOT NULL;

CREATE TABLE t_knowledge_data_source_run (
    id VARCHAR(20) PRIMARY KEY,
    source_id VARCHAR(20) NOT NULL REFERENCES t_knowledge_data_source(id) ON DELETE CASCADE,
    trigger VARCHAR(12) NOT NULL,
    status VARCHAR(12) NOT NULL,
    create_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    imported INTEGER NOT NULL DEFAULT 0,
    updated INTEGER NOT NULL DEFAULT 0,
    skipped INTEGER NOT NULL DEFAULT 0,
    failed INTEGER NOT NULL DEFAULT 0,
    message TEXT
);

CREATE INDEX idx_knowledge_data_source_run_history ON t_knowledge_data_source_run(source_id, create_time DESC);
CREATE UNIQUE INDEX uk_knowledge_data_source_active_run ON t_knowledge_data_source_run(source_id)
    WHERE status IN ('queued', 'running');
CREATE INDEX idx_knowledge_data_source_run_queue ON t_knowledge_data_source_run(create_time)
    WHERE status = 'queued';

ALTER TABLE t_knowledge_document ADD COLUMN data_source_id VARCHAR(20)
    REFERENCES t_knowledge_data_source(id) ON DELETE SET NULL;

CREATE UNIQUE INDEX uk_knowledge_document_source_url ON t_knowledge_document(data_source_id, source_location)
    WHERE deleted = 0 AND data_source_id IS NOT NULL;
