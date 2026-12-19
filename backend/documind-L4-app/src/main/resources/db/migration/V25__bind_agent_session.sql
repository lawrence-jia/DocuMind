-- Store only the binding to the active Agent. Keel owns the session and its memory.
ALTER TABLE t_conversation
    ADD COLUMN agent_id varchar(64),
    ADD COLUMN agent_session_id varchar(64),
    ADD CONSTRAINT ck_conversation_agent_pair CHECK ((agent_id IS NULL) = (agent_session_id IS NULL));
