-- Independent of host, PID and wall clock. A nextval reserves 1024 consecutive decimal IDs.
-- The range starts above existing Snowflake IDs and stays within a signed bigint.
CREATE SEQUENCE rag_id_blocks AS bigint
    START WITH 7000000000000000000
    INCREMENT BY 1024
    MAXVALUE 9223372036854774784
    NO CYCLE;
