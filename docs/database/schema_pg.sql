--
-- PostgreSQL database dump
--


-- Dumped from database version 16.15 (Debian 16.15-1.pgdg12+2)
-- Dumped by pg_dump version 16.15 (Debian 16.15-1.pgdg12+2)

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Name: vector; Type: EXTENSION; Schema: -; Owner: -
--

CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;


--
-- Name: EXTENSION vector; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON EXTENSION vector IS 'vector data type and ivfflat and hnsw access methods';


SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: t_biz_change_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_biz_change_log (
    id character varying(20) NOT NULL,
    biz_type character varying(64) NOT NULL,
    biz_id character varying(64) NOT NULL,
    operation_type character varying(32) NOT NULL,
    action_desc character varying(512),
    before_snapshot jsonb,
    after_snapshot jsonb,
    change_diff jsonb,
    operator_id character varying(64),
    operator_name character varying(128),
    operator_role character varying(64),
    success boolean DEFAULT true NOT NULL,
    error_message text,
    class_name character varying(255),
    method_name character varying(255),
    ip character varying(64),
    user_agent character varying(512),
    create_time timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: TABLE t_biz_change_log; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_biz_change_log IS '业务数据变更审计日志表';


--
-- Name: COLUMN t_biz_change_log.biz_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.biz_type IS '业务对象类型';


--
-- Name: COLUMN t_biz_change_log.biz_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.biz_id IS '业务对象主键';


--
-- Name: COLUMN t_biz_change_log.operation_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.operation_type IS '操作类型';


--
-- Name: COLUMN t_biz_change_log.action_desc; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.action_desc IS '操作描述';


--
-- Name: COLUMN t_biz_change_log.before_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.before_snapshot IS '变更前快照';


--
-- Name: COLUMN t_biz_change_log.after_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.after_snapshot IS '变更后快照';


--
-- Name: COLUMN t_biz_change_log.change_diff; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.change_diff IS '变更差异';


--
-- Name: COLUMN t_biz_change_log.operator_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.operator_id IS '操作人ID';


--
-- Name: COLUMN t_biz_change_log.operator_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.operator_name IS '操作人名称';


--
-- Name: COLUMN t_biz_change_log.operator_role; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.operator_role IS '操作人角色';


--
-- Name: COLUMN t_biz_change_log.success; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.success IS '是否成功';


--
-- Name: COLUMN t_biz_change_log.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.error_message IS '失败信息';


--
-- Name: COLUMN t_biz_change_log.class_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.class_name IS '触发类名';


--
-- Name: COLUMN t_biz_change_log.method_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.method_name IS '触发方法名';


--
-- Name: COLUMN t_biz_change_log.ip; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.ip IS '来源IP';


--
-- Name: COLUMN t_biz_change_log.user_agent; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.user_agent IS 'User-Agent';


--
-- Name: COLUMN t_biz_change_log.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_biz_change_log.create_time IS '创建时间';


--
-- Name: t_chat_task; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_chat_task (
    id character varying(20) NOT NULL,
    user_id character varying(20) NOT NULL,
    conversation_id character varying(20) NOT NULL,
    request_id character varying(64) NOT NULL,
    request_fingerprint character varying(64) NOT NULL,
    kb_id character varying(20),
    user_message_id character varying(20) NOT NULL,
    assistant_message_id character varying(20) NOT NULL,
    status character varying(16) NOT NULL,
    error_code character varying(32),
    error_message character varying(255),
    deadline_at timestamp without time zone NOT NULL,
    finished_at timestamp without time zone,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    CONSTRAINT ck_chat_task_finished CHECK ((((status)::text = 'RUNNING'::text) = (finished_at IS NULL))),
    CONSTRAINT t_chat_task_status_check CHECK (((status)::text = ANY ((ARRAY['RUNNING'::character varying, 'SUCCESS'::character varying, 'FAILED'::character varying, 'CANCELLED'::character varying])::text[])))
);


--
-- Name: t_conversation; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_conversation (
    id character varying(20) NOT NULL,
    conversation_id character varying(20) NOT NULL,
    user_id character varying(20) NOT NULL,
    title character varying(128) NOT NULL,
    last_time timestamp without time zone,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0
);


--
-- Name: TABLE t_conversation; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_conversation IS '会话列表';


--
-- Name: COLUMN t_conversation.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.id IS '主键ID';


--
-- Name: COLUMN t_conversation.conversation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.conversation_id IS '会话ID';


--
-- Name: COLUMN t_conversation.user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.user_id IS '用户ID';


--
-- Name: COLUMN t_conversation.title; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.title IS '会话名称';


--
-- Name: COLUMN t_conversation.last_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.last_time IS '最近消息时间';


--
-- Name: COLUMN t_conversation.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.create_time IS '创建时间';


--
-- Name: COLUMN t_conversation.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.update_time IS '更新时间';


--
-- Name: COLUMN t_conversation.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_conversation_summary; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_conversation_summary (
    id character varying(20) NOT NULL,
    conversation_id character varying(20) NOT NULL,
    user_id character varying(20) NOT NULL,
    last_message_id character varying(20) NOT NULL,
    content text NOT NULL,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0,
    last_task_id character varying(20),
    version bigint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_conversation_summary; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_conversation_summary IS '会话摘要表（与消息表分离存储）';


--
-- Name: COLUMN t_conversation_summary.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.id IS '主键ID';


--
-- Name: COLUMN t_conversation_summary.conversation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.conversation_id IS '会话ID';


--
-- Name: COLUMN t_conversation_summary.user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.user_id IS '用户ID';


--
-- Name: COLUMN t_conversation_summary.last_message_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.last_message_id IS '摘要最后消息ID';


--
-- Name: COLUMN t_conversation_summary.content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.content IS '会话摘要内容';


--
-- Name: COLUMN t_conversation_summary.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.create_time IS '创建时间';


--
-- Name: COLUMN t_conversation_summary.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.update_time IS '更新时间';


--
-- Name: COLUMN t_conversation_summary.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_conversation_summary.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_ingestion_pipeline; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_ingestion_pipeline (
    id character varying(20) NOT NULL,
    name character varying(100) NOT NULL,
    description text,
    created_by character varying(20) DEFAULT ''::character varying,
    updated_by character varying(20) DEFAULT ''::character varying,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_ingestion_pipeline; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_ingestion_pipeline IS '摄取流水线表';


--
-- Name: COLUMN t_ingestion_pipeline.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.id IS 'ID';


--
-- Name: COLUMN t_ingestion_pipeline.name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.name IS '流水线名称';


--
-- Name: COLUMN t_ingestion_pipeline.description; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.description IS '流水线描述';


--
-- Name: COLUMN t_ingestion_pipeline.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.created_by IS '创建人';


--
-- Name: COLUMN t_ingestion_pipeline.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.updated_by IS '更新人';


--
-- Name: COLUMN t_ingestion_pipeline.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.create_time IS '创建时间';


--
-- Name: COLUMN t_ingestion_pipeline.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.update_time IS '更新时间';


--
-- Name: COLUMN t_ingestion_pipeline.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_ingestion_pipeline_node; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_ingestion_pipeline_node (
    id character varying(20) NOT NULL,
    pipeline_id character varying(20) NOT NULL,
    node_id character varying(20) NOT NULL,
    node_type character varying(16) NOT NULL,
    next_node_id character varying(20),
    settings_json jsonb,
    condition_json jsonb,
    created_by character varying(20) DEFAULT ''::character varying,
    updated_by character varying(20) DEFAULT ''::character varying,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_ingestion_pipeline_node; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_ingestion_pipeline_node IS '摄取流水线节点表';


--
-- Name: COLUMN t_ingestion_pipeline_node.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.id IS 'ID';


--
-- Name: COLUMN t_ingestion_pipeline_node.pipeline_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.pipeline_id IS '流水线ID';


--
-- Name: COLUMN t_ingestion_pipeline_node.node_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.node_id IS '节点标识(同一流水线内唯一)';


--
-- Name: COLUMN t_ingestion_pipeline_node.node_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.node_type IS '节点类型';


--
-- Name: COLUMN t_ingestion_pipeline_node.next_node_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.next_node_id IS '下一个节点ID';


--
-- Name: COLUMN t_ingestion_pipeline_node.settings_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.settings_json IS '节点配置JSON';


--
-- Name: COLUMN t_ingestion_pipeline_node.condition_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.condition_json IS '条件JSON';


--
-- Name: COLUMN t_ingestion_pipeline_node.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.created_by IS '创建人';


--
-- Name: COLUMN t_ingestion_pipeline_node.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.updated_by IS '更新人';


--
-- Name: COLUMN t_ingestion_pipeline_node.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.create_time IS '创建时间';


--
-- Name: COLUMN t_ingestion_pipeline_node.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.update_time IS '更新时间';


--
-- Name: COLUMN t_ingestion_pipeline_node.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_pipeline_node.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_ingestion_task; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_ingestion_task (
    id character varying(20) NOT NULL,
    pipeline_id character varying(20) NOT NULL,
    source_type character varying(20) NOT NULL,
    source_location text,
    source_file_name character varying(255),
    status character varying(16) NOT NULL,
    chunk_count integer DEFAULT 0,
    error_message text,
    logs_json jsonb,
    metadata_json jsonb,
    started_at timestamp without time zone,
    completed_at timestamp without time zone,
    created_by character varying(20) DEFAULT ''::character varying,
    updated_by character varying(20) DEFAULT ''::character varying,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_ingestion_task; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_ingestion_task IS '摄取任务表';


--
-- Name: COLUMN t_ingestion_task.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.id IS 'ID';


--
-- Name: COLUMN t_ingestion_task.pipeline_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.pipeline_id IS '流水线ID';


--
-- Name: COLUMN t_ingestion_task.source_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.source_type IS '来源类型';


--
-- Name: COLUMN t_ingestion_task.source_location; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.source_location IS '来源地址或URL';


--
-- Name: COLUMN t_ingestion_task.source_file_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.source_file_name IS '原始文件名';


--
-- Name: COLUMN t_ingestion_task.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.status IS '任务状态';


--
-- Name: COLUMN t_ingestion_task.chunk_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.chunk_count IS '分块数量';


--
-- Name: COLUMN t_ingestion_task.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.error_message IS '错误信息';


--
-- Name: COLUMN t_ingestion_task.logs_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.logs_json IS '节点日志JSON';


--
-- Name: COLUMN t_ingestion_task.metadata_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.metadata_json IS '扩展元数据JSON';


--
-- Name: COLUMN t_ingestion_task.started_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.started_at IS '开始时间';


--
-- Name: COLUMN t_ingestion_task.completed_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.completed_at IS '完成时间';


--
-- Name: COLUMN t_ingestion_task.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.created_by IS '创建人';


--
-- Name: COLUMN t_ingestion_task.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.updated_by IS '更新人';


--
-- Name: COLUMN t_ingestion_task.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.create_time IS '创建时间';


--
-- Name: COLUMN t_ingestion_task.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.update_time IS '更新时间';


--
-- Name: COLUMN t_ingestion_task.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_ingestion_task_node; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_ingestion_task_node (
    id character varying(20) NOT NULL,
    task_id character varying(20) NOT NULL,
    pipeline_id character varying(20) NOT NULL,
    node_id character varying(20) NOT NULL,
    node_type character varying(16) NOT NULL,
    node_order integer DEFAULT 0 NOT NULL,
    status character varying(16) NOT NULL,
    duration_ms bigint DEFAULT 0 NOT NULL,
    message text,
    error_message text,
    output_json text,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_ingestion_task_node; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_ingestion_task_node IS '摄取任务节点表';


--
-- Name: COLUMN t_ingestion_task_node.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.id IS 'ID';


--
-- Name: COLUMN t_ingestion_task_node.task_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.task_id IS '任务ID';


--
-- Name: COLUMN t_ingestion_task_node.pipeline_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.pipeline_id IS '流水线ID';


--
-- Name: COLUMN t_ingestion_task_node.node_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.node_id IS '节点标识';


--
-- Name: COLUMN t_ingestion_task_node.node_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.node_type IS '节点类型';


--
-- Name: COLUMN t_ingestion_task_node.node_order; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.node_order IS '节点顺序';


--
-- Name: COLUMN t_ingestion_task_node.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.status IS '节点状态';


--
-- Name: COLUMN t_ingestion_task_node.duration_ms; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.duration_ms IS '执行耗时(毫秒)';


--
-- Name: COLUMN t_ingestion_task_node.message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.message IS '节点消息';


--
-- Name: COLUMN t_ingestion_task_node.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.error_message IS '错误信息';


--
-- Name: COLUMN t_ingestion_task_node.output_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.output_json IS '节点输出JSON(全量)';


--
-- Name: COLUMN t_ingestion_task_node.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.create_time IS '创建时间';


--
-- Name: COLUMN t_ingestion_task_node.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.update_time IS '更新时间';


--
-- Name: COLUMN t_ingestion_task_node.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_ingestion_task_node.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_intent_node; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_intent_node (
    id character varying(20) NOT NULL,
    kb_id character varying(20),
    intent_code character varying(64) NOT NULL,
    name character varying(64) NOT NULL,
    level smallint NOT NULL,
    parent_code character varying(64),
    description character varying(512),
    examples text,
    collection_name character varying(128),
    top_k integer,
    mcp_tool_id character varying(128),
    kind smallint DEFAULT 0 NOT NULL,
    prompt_snippet text,
    prompt_template text,
    param_prompt_template text,
    sort_order integer DEFAULT 0 NOT NULL,
    enabled smallint DEFAULT 1 NOT NULL,
    create_by character varying(20),
    update_by character varying(20),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL,
    collection_names jsonb DEFAULT '[]'::jsonb NOT NULL,
    require_confirm smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_intent_node; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_intent_node IS '意图树节点配置表';


--
-- Name: COLUMN t_intent_node.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.id IS '自增主键';


--
-- Name: COLUMN t_intent_node.kb_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.kb_id IS '知识库ID';


--
-- Name: COLUMN t_intent_node.intent_code; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.intent_code IS '业务唯一标识';


--
-- Name: COLUMN t_intent_node.name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.name IS '展示名称';


--
-- Name: COLUMN t_intent_node.level; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.level IS '层级 0：DOMAIN 1：CATEGORY 2：TOPIC';


--
-- Name: COLUMN t_intent_node.parent_code; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.parent_code IS '父节点标识';


--
-- Name: COLUMN t_intent_node.description; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.description IS '语义描述';


--
-- Name: COLUMN t_intent_node.examples; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.examples IS '示例问题';


--
-- Name: COLUMN t_intent_node.collection_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.collection_name IS '关联的Collection名称';


--
-- Name: COLUMN t_intent_node.top_k; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.top_k IS '知识库检索TopK';


--
-- Name: COLUMN t_intent_node.mcp_tool_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.mcp_tool_id IS 'MCP工具ID';


--
-- Name: COLUMN t_intent_node.kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.kind IS '类型 0：RAG知识库类 1：SYSTEM系统交互类';


--
-- Name: COLUMN t_intent_node.prompt_snippet; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.prompt_snippet IS '提示词片段';


--
-- Name: COLUMN t_intent_node.prompt_template; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.prompt_template IS '提示词模板';


--
-- Name: COLUMN t_intent_node.param_prompt_template; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.param_prompt_template IS '参数提取提示词模板（MCP模式专属）';


--
-- Name: COLUMN t_intent_node.sort_order; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.sort_order IS '排序字段';


--
-- Name: COLUMN t_intent_node.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.enabled IS '是否启用 1：启用 0：禁用';


--
-- Name: COLUMN t_intent_node.create_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.create_by IS '创建人';


--
-- Name: COLUMN t_intent_node.update_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.update_by IS '修改人';


--
-- Name: COLUMN t_intent_node.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.create_time IS '创建时间';


--
-- Name: COLUMN t_intent_node.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.update_time IS '修改时间';


--
-- Name: COLUMN t_intent_node.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: COLUMN t_intent_node.collection_names; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_intent_node.collection_names IS '关联知识库的 Collection 列表，兼容旧单库字段';


--
-- Name: t_knowledge_base; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_base (
    id character varying(20) NOT NULL,
    name character varying(128) NOT NULL,
    embedding_model character varying(64) NOT NULL,
    collection_name character varying(64) NOT NULL,
    created_by character varying(20) NOT NULL,
    updated_by character varying(20),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL,
    init_status character varying(16) DEFAULT 'ready'::character varying NOT NULL,
    init_error text,
    next_init_time timestamp without time zone
);


--
-- Name: TABLE t_knowledge_base; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_base IS '知识库表';


--
-- Name: COLUMN t_knowledge_base.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.id IS '主键 ID';


--
-- Name: COLUMN t_knowledge_base.name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.name IS '知识库名称';


--
-- Name: COLUMN t_knowledge_base.embedding_model; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.embedding_model IS '嵌入模型标识';


--
-- Name: COLUMN t_knowledge_base.collection_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.collection_name IS 'Collection名称';


--
-- Name: COLUMN t_knowledge_base.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.created_by IS '创建人';


--
-- Name: COLUMN t_knowledge_base.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.updated_by IS '修改人';


--
-- Name: COLUMN t_knowledge_base.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_base.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.update_time IS '更新时间';


--
-- Name: COLUMN t_knowledge_base.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_base.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_knowledge_chunk; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_chunk (
    id character varying(20) NOT NULL,
    kb_id character varying(20) NOT NULL,
    doc_id character varying(20) NOT NULL,
    chunk_index integer NOT NULL,
    content text NOT NULL,
    content_hash character varying(64),
    char_count integer,
    token_count integer,
    enabled smallint DEFAULT 1 NOT NULL,
    created_by character varying(20) NOT NULL,
    updated_by character varying(20),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_knowledge_chunk; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_chunk IS '知识库文档分块表';


--
-- Name: COLUMN t_knowledge_chunk.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.id IS 'ID';


--
-- Name: COLUMN t_knowledge_chunk.kb_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.kb_id IS '知识库ID';


--
-- Name: COLUMN t_knowledge_chunk.doc_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.doc_id IS '文档ID';


--
-- Name: COLUMN t_knowledge_chunk.chunk_index; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.chunk_index IS '分块序号';


--
-- Name: COLUMN t_knowledge_chunk.content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.content IS '分块内容';


--
-- Name: COLUMN t_knowledge_chunk.content_hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.content_hash IS '内容哈希';


--
-- Name: COLUMN t_knowledge_chunk.char_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.char_count IS '字符数';


--
-- Name: COLUMN t_knowledge_chunk.token_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.token_count IS 'Token数';


--
-- Name: COLUMN t_knowledge_chunk.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.enabled IS '是否启用';


--
-- Name: COLUMN t_knowledge_chunk.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.created_by IS '创建人';


--
-- Name: COLUMN t_knowledge_chunk.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.updated_by IS '修改人';


--
-- Name: COLUMN t_knowledge_chunk.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_chunk.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.update_time IS '更新时间';


--
-- Name: COLUMN t_knowledge_chunk.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_chunk.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_knowledge_document; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_document (
    id character varying(20) NOT NULL,
    kb_id character varying(20) NOT NULL,
    doc_name character varying(256) NOT NULL,
    enabled smallint DEFAULT 1 NOT NULL,
    chunk_count integer DEFAULT 0,
    file_url character varying(1024) NOT NULL,
    file_type character varying(64) NOT NULL,
    file_size bigint,
    process_mode character varying(16) DEFAULT 'chunk'::character varying,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    source_type character varying(16),
    source_location character varying(1024),
    schedule_enabled smallint,
    schedule_cron character varying(64),
    chunk_strategy character varying(32),
    chunk_config jsonb,
    pipeline_id character varying(20),
    created_by character varying(20) NOT NULL,
    updated_by character varying(20),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL,
    chunk_task_id character varying(20),
    chunk_version bigint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_knowledge_document; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_document IS '知识库文档表';


--
-- Name: COLUMN t_knowledge_document.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.id IS 'ID';


--
-- Name: COLUMN t_knowledge_document.kb_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.kb_id IS '知识库ID';


--
-- Name: COLUMN t_knowledge_document.doc_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.doc_name IS '文档名称';


--
-- Name: COLUMN t_knowledge_document.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.enabled IS '是否启用 1：启用 0：禁用';


--
-- Name: COLUMN t_knowledge_document.chunk_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.chunk_count IS '分块数量';


--
-- Name: COLUMN t_knowledge_document.file_url; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.file_url IS '文件存储路径';


--
-- Name: COLUMN t_knowledge_document.file_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.file_type IS '文件类型';


--
-- Name: COLUMN t_knowledge_document.file_size; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.file_size IS '文件大小（字节）';


--
-- Name: COLUMN t_knowledge_document.process_mode; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.process_mode IS '处理模式：chunk/pipeline';


--
-- Name: COLUMN t_knowledge_document.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.status IS '状态：pending/running/success/failed';


--
-- Name: COLUMN t_knowledge_document.source_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.source_type IS '来源类型：file/url';


--
-- Name: COLUMN t_knowledge_document.source_location; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.source_location IS '来源地址';


--
-- Name: COLUMN t_knowledge_document.schedule_enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.schedule_enabled IS '是否启用定时刷新';


--
-- Name: COLUMN t_knowledge_document.schedule_cron; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.schedule_cron IS '定时表达式';


--
-- Name: COLUMN t_knowledge_document.chunk_strategy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.chunk_strategy IS '分块策略';


--
-- Name: COLUMN t_knowledge_document.chunk_config; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.chunk_config IS '分块配置JSON';


--
-- Name: COLUMN t_knowledge_document.pipeline_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.pipeline_id IS 'Pipeline ID';


--
-- Name: COLUMN t_knowledge_document.created_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.created_by IS '创建人';


--
-- Name: COLUMN t_knowledge_document.updated_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.updated_by IS '修改人';


--
-- Name: COLUMN t_knowledge_document.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_document.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.update_time IS '更新时间';


--
-- Name: COLUMN t_knowledge_document.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: COLUMN t_knowledge_document.chunk_task_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.chunk_task_id IS '最近一次分块任务 ID，关联分块日志主键';


--
-- Name: COLUMN t_knowledge_document.chunk_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document.chunk_version IS '文档分块/配置版本，用于拒绝过期任务';


--
-- Name: t_knowledge_document_chunk_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_document_chunk_log (
    id character varying(20) NOT NULL,
    doc_id character varying(20) NOT NULL,
    status character varying(16) NOT NULL,
    process_mode character varying(16),
    chunk_strategy character varying(16),
    pipeline_id character varying(20),
    extract_duration bigint,
    chunk_duration bigint,
    embed_duration bigint,
    persist_duration bigint,
    total_duration bigint,
    chunk_count integer,
    error_message text,
    start_time timestamp without time zone,
    end_time timestamp without time zone,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    task_version bigint,
    deadline timestamp without time zone,
    schedule_id character varying(20),
    schedule_token character varying(128),
    stage character varying(16)
);


--
-- Name: TABLE t_knowledge_document_chunk_log; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_document_chunk_log IS '知识库文档分块日志表';


--
-- Name: COLUMN t_knowledge_document_chunk_log.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.id IS 'ID';


--
-- Name: COLUMN t_knowledge_document_chunk_log.doc_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.doc_id IS '文档ID';


--
-- Name: COLUMN t_knowledge_document_chunk_log.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.status IS '状态';


--
-- Name: COLUMN t_knowledge_document_chunk_log.process_mode; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.process_mode IS '处理模式';


--
-- Name: COLUMN t_knowledge_document_chunk_log.chunk_strategy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.chunk_strategy IS '分块策略';


--
-- Name: COLUMN t_knowledge_document_chunk_log.pipeline_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.pipeline_id IS 'Pipeline ID';


--
-- Name: COLUMN t_knowledge_document_chunk_log.extract_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.extract_duration IS '提取耗时（毫秒）';


--
-- Name: COLUMN t_knowledge_document_chunk_log.chunk_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.chunk_duration IS '分块耗时（毫秒）';


--
-- Name: COLUMN t_knowledge_document_chunk_log.embed_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.embed_duration IS '向量化耗时（毫秒）';


--
-- Name: COLUMN t_knowledge_document_chunk_log.persist_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.persist_duration IS 'DB持久化耗时（毫秒）';


--
-- Name: COLUMN t_knowledge_document_chunk_log.total_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.total_duration IS '总耗时（毫秒）';


--
-- Name: COLUMN t_knowledge_document_chunk_log.chunk_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.chunk_count IS '分块数量';


--
-- Name: COLUMN t_knowledge_document_chunk_log.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.error_message IS '错误信息';


--
-- Name: COLUMN t_knowledge_document_chunk_log.start_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.start_time IS '开始时间';


--
-- Name: COLUMN t_knowledge_document_chunk_log.end_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.end_time IS '结束时间';


--
-- Name: COLUMN t_knowledge_document_chunk_log.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_document_chunk_log.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.update_time IS '更新时间';


--
-- Name: COLUMN t_knowledge_document_chunk_log.task_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.task_version IS '本次提交时取得的文档版本，历史日志为空';


--
-- Name: COLUMN t_knowledge_document_chunk_log.deadline; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_chunk_log.deadline IS '从提交起的截止时间，超时仅失败，不重试';


--
-- Name: t_knowledge_document_schedule; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_document_schedule (
    id character varying(20) NOT NULL,
    doc_id character varying(20) NOT NULL,
    kb_id character varying(20) NOT NULL,
    cron_expr character varying(64),
    enabled smallint DEFAULT 0,
    next_run_time timestamp without time zone,
    last_run_time timestamp without time zone,
    last_success_time timestamp without time zone,
    last_status character varying(16),
    last_error character varying(512),
    last_etag character varying(256),
    last_modified character varying(256),
    last_content_hash character varying(128),
    lock_owner character varying(128),
    lock_until timestamp without time zone,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL
);


--
-- Name: TABLE t_knowledge_document_schedule; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_document_schedule IS '知识库文档定时刷新任务表';


--
-- Name: COLUMN t_knowledge_document_schedule.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.id IS 'ID';


--
-- Name: COLUMN t_knowledge_document_schedule.doc_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.doc_id IS '文档ID';


--
-- Name: COLUMN t_knowledge_document_schedule.kb_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.kb_id IS '知识库ID';


--
-- Name: COLUMN t_knowledge_document_schedule.cron_expr; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.cron_expr IS 'Cron表达式';


--
-- Name: COLUMN t_knowledge_document_schedule.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.enabled IS '是否启用';


--
-- Name: COLUMN t_knowledge_document_schedule.next_run_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.next_run_time IS '下次执行时间';


--
-- Name: COLUMN t_knowledge_document_schedule.last_run_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_run_time IS '上次执行时间';


--
-- Name: COLUMN t_knowledge_document_schedule.last_success_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_success_time IS '上次成功时间';


--
-- Name: COLUMN t_knowledge_document_schedule.last_status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_status IS '上次状态';


--
-- Name: COLUMN t_knowledge_document_schedule.last_error; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_error IS '上次错误';


--
-- Name: COLUMN t_knowledge_document_schedule.last_etag; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_etag IS '上次ETag';


--
-- Name: COLUMN t_knowledge_document_schedule.last_modified; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_modified IS '上次修改时间';


--
-- Name: COLUMN t_knowledge_document_schedule.last_content_hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.last_content_hash IS '上次内容哈希';


--
-- Name: COLUMN t_knowledge_document_schedule.lock_owner; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.lock_owner IS '锁持有者';


--
-- Name: COLUMN t_knowledge_document_schedule.lock_until; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.lock_until IS '锁过期时间';


--
-- Name: COLUMN t_knowledge_document_schedule.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_document_schedule.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule.update_time IS '更新时间';


--
-- Name: t_knowledge_document_schedule_exec; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_document_schedule_exec (
    id character varying(20) NOT NULL,
    schedule_id character varying(20) NOT NULL,
    doc_id character varying(20) NOT NULL,
    kb_id character varying(20) NOT NULL,
    status character varying(16) NOT NULL,
    message character varying(512),
    start_time timestamp without time zone,
    end_time timestamp without time zone,
    file_name character varying(512),
    file_size bigint,
    content_hash character varying(128),
    etag character varying(256),
    last_modified character varying(256),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    lock_token character varying(128),
    deadline timestamp without time zone,
    next_run_time timestamp without time zone,
    old_file_url character varying(1024),
    candidate_url character varying(1024)
);


--
-- Name: TABLE t_knowledge_document_schedule_exec; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_document_schedule_exec IS '知识库文档定时刷新执行记录';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.id IS 'ID';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.schedule_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.schedule_id IS '调度ID';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.doc_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.doc_id IS '文档ID';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.kb_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.kb_id IS '知识库ID';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.status IS '状态';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.message IS '消息';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.start_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.start_time IS '开始时间';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.end_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.end_time IS '结束时间';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.file_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.file_name IS '文件名';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.file_size; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.file_size IS '文件大小';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.content_hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.content_hash IS '内容哈希';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.etag; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.etag IS 'ETag';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.last_modified; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.last_modified IS '最后修改时间';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.create_time IS '创建时间';


--
-- Name: COLUMN t_knowledge_document_schedule_exec.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_document_schedule_exec.update_time IS '更新时间';


--
-- Name: t_knowledge_file_cleanup; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_file_cleanup (
    id character varying(20) NOT NULL,
    doc_id character varying(20) NOT NULL,
    file_url character varying(1024) NOT NULL,
    exec_id character varying(20),
    state character varying(16) DEFAULT 'staged'::character varying NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    next_attempt_time timestamp without time zone,
    last_error text,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deadline timestamp without time zone
);


--
-- Name: t_knowledge_vector; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_vector (
    id character varying(20) NOT NULL,
    collection_name character varying(64) NOT NULL,
    content text,
    metadata jsonb,
    embedding public.vector(768)
);


--
-- Name: TABLE t_knowledge_vector; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_vector IS '知识库向量存储表';


--
-- Name: COLUMN t_knowledge_vector.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_vector.id IS '分块ID';


--
-- Name: COLUMN t_knowledge_vector.collection_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_vector.collection_name IS '知识库Collection';


--
-- Name: COLUMN t_knowledge_vector.content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_vector.content IS '分块文本内容';


--
-- Name: COLUMN t_knowledge_vector.metadata; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_vector.metadata IS '元数据';


--
-- Name: COLUMN t_knowledge_vector.embedding; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_knowledge_vector.embedding IS '向量';


--
-- Name: t_message; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_message (
    id character varying(20) NOT NULL,
    conversation_id character varying(20) NOT NULL,
    user_id character varying(20) NOT NULL,
    role character varying(16) NOT NULL,
    content text NOT NULL,
    thinking_content text,
    thinking_duration integer,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0,
    sources jsonb DEFAULT '[]'::jsonb NOT NULL
);


--
-- Name: TABLE t_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_message IS '会话消息记录表';


--
-- Name: COLUMN t_message.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.id IS '主键ID';


--
-- Name: COLUMN t_message.conversation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.conversation_id IS '会话ID';


--
-- Name: COLUMN t_message.user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.user_id IS '用户ID';


--
-- Name: COLUMN t_message.role; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.role IS '角色：user/assistant';


--
-- Name: COLUMN t_message.content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.content IS '消息内容';


--
-- Name: COLUMN t_message.thinking_content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.thinking_content IS '深度思考内容';


--
-- Name: COLUMN t_message.thinking_duration; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.thinking_duration IS '深度思考耗时（秒）';


--
-- Name: COLUMN t_message.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.create_time IS '创建时间';


--
-- Name: COLUMN t_message.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.update_time IS '更新时间';


--
-- Name: COLUMN t_message.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_message_feedback; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_message_feedback (
    id character varying(20) NOT NULL,
    message_id character varying(20) NOT NULL,
    conversation_id character varying(20) NOT NULL,
    user_id character varying(20) NOT NULL,
    vote smallint NOT NULL,
    reason character varying(255),
    comment character varying(1024),
    create_time timestamp without time zone NOT NULL,
    update_time timestamp without time zone NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL,
    event_version bigint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_message_feedback; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_message_feedback IS '会话消息反馈表';


--
-- Name: COLUMN t_message_feedback.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.id IS '主键ID';


--
-- Name: COLUMN t_message_feedback.message_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.message_id IS '消息ID';


--
-- Name: COLUMN t_message_feedback.conversation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.conversation_id IS '会话ID';


--
-- Name: COLUMN t_message_feedback.user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.user_id IS '用户ID';


--
-- Name: COLUMN t_message_feedback.vote; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.vote IS '投票 1：赞 -1：踩';


--
-- Name: COLUMN t_message_feedback.reason; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.reason IS '反馈原因';


--
-- Name: COLUMN t_message_feedback.comment; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.comment IS '反馈评论';


--
-- Name: COLUMN t_message_feedback.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.create_time IS '创建时间';


--
-- Name: COLUMN t_message_feedback.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.update_time IS '更新时间';


--
-- Name: COLUMN t_message_feedback.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: COLUMN t_message_feedback.event_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_message_feedback.event_version IS '服务端受理版本，阻止旧反馈事件覆盖较新提交/取消';


--
-- Name: t_query_term_mapping; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_query_term_mapping (
    id character varying(20) NOT NULL,
    domain character varying(64),
    source_term character varying(128) NOT NULL,
    target_term character varying(128) NOT NULL,
    match_type smallint DEFAULT 1 NOT NULL,
    priority integer DEFAULT 100 NOT NULL,
    enabled smallint DEFAULT 1 NOT NULL,
    remark character varying(255),
    create_by character varying(20),
    update_by character varying(20),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    deleted smallint DEFAULT 0 NOT NULL
);


--
-- Name: TABLE t_query_term_mapping; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_query_term_mapping IS '关键词归一化映射表';


--
-- Name: COLUMN t_query_term_mapping.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.id IS 'ID';


--
-- Name: COLUMN t_query_term_mapping.domain; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.domain IS '领域';


--
-- Name: COLUMN t_query_term_mapping.source_term; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.source_term IS '源词';


--
-- Name: COLUMN t_query_term_mapping.target_term; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.target_term IS '目标词';


--
-- Name: COLUMN t_query_term_mapping.match_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.match_type IS '匹配类型 1：精确 2：模糊';


--
-- Name: COLUMN t_query_term_mapping.priority; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.priority IS '优先级';


--
-- Name: COLUMN t_query_term_mapping.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.enabled IS '是否启用';


--
-- Name: COLUMN t_query_term_mapping.remark; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.remark IS '备注';


--
-- Name: COLUMN t_query_term_mapping.create_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.create_by IS '创建人';


--
-- Name: COLUMN t_query_term_mapping.update_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.update_by IS '修改人';


--
-- Name: COLUMN t_query_term_mapping.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.create_time IS '创建时间';


--
-- Name: COLUMN t_query_term_mapping.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.update_time IS '修改时间';


--
-- Name: COLUMN t_query_term_mapping.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_query_term_mapping.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_rag_trace_node; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_rag_trace_node (
    id character varying(20) NOT NULL,
    trace_id character varying(20) NOT NULL,
    node_id character varying(20) NOT NULL,
    parent_node_id character varying(20),
    depth integer DEFAULT 0,
    node_type character varying(16),
    node_name character varying(128),
    class_name character varying(256),
    method_name character varying(128),
    status character varying(16) DEFAULT 'RUNNING'::character varying NOT NULL,
    error_message character varying(1000),
    start_time timestamp(3) without time zone,
    end_time timestamp(3) without time zone,
    duration_ms bigint,
    extra_data text,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0
);


--
-- Name: TABLE t_rag_trace_node; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_rag_trace_node IS 'Trace 节点记录表';


--
-- Name: COLUMN t_rag_trace_node.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.id IS 'ID';


--
-- Name: COLUMN t_rag_trace_node.trace_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.trace_id IS '所属链路ID';


--
-- Name: COLUMN t_rag_trace_node.node_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.node_id IS '节点ID';


--
-- Name: COLUMN t_rag_trace_node.parent_node_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.parent_node_id IS '父节点ID';


--
-- Name: COLUMN t_rag_trace_node.depth; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.depth IS '节点深度';


--
-- Name: COLUMN t_rag_trace_node.node_type; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.node_type IS '节点类型';


--
-- Name: COLUMN t_rag_trace_node.node_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.node_name IS '节点名称';


--
-- Name: COLUMN t_rag_trace_node.class_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.class_name IS '类名';


--
-- Name: COLUMN t_rag_trace_node.method_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.method_name IS '方法名';


--
-- Name: COLUMN t_rag_trace_node.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.status IS 'RUNNING/SUCCESS/ERROR';


--
-- Name: COLUMN t_rag_trace_node.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.error_message IS '错误信息';


--
-- Name: COLUMN t_rag_trace_node.start_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.start_time IS '开始时间';


--
-- Name: COLUMN t_rag_trace_node.end_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.end_time IS '结束时间';


--
-- Name: COLUMN t_rag_trace_node.duration_ms; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.duration_ms IS '耗时毫秒';


--
-- Name: COLUMN t_rag_trace_node.extra_data; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.extra_data IS '扩展字段(JSON)';


--
-- Name: COLUMN t_rag_trace_node.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.create_time IS '创建时间';


--
-- Name: COLUMN t_rag_trace_node.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.update_time IS '更新时间';


--
-- Name: COLUMN t_rag_trace_node.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_node.deleted IS '是否删除';


--
-- Name: t_rag_trace_run; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_rag_trace_run (
    id character varying(20) NOT NULL,
    trace_id character varying(64) NOT NULL,
    trace_name character varying(128),
    entry_method character varying(256),
    conversation_id character varying(20),
    task_id character varying(20),
    user_id character varying(20),
    status character varying(16) DEFAULT 'RUNNING'::character varying NOT NULL,
    error_message character varying(1000),
    start_time timestamp(3) without time zone,
    end_time timestamp(3) without time zone,
    duration_ms bigint,
    extra_data text,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0
);


--
-- Name: TABLE t_rag_trace_run; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_rag_trace_run IS 'Trace 运行记录表';


--
-- Name: COLUMN t_rag_trace_run.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.id IS 'ID';


--
-- Name: COLUMN t_rag_trace_run.trace_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.trace_id IS '全局链路ID';


--
-- Name: COLUMN t_rag_trace_run.trace_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.trace_name IS '链路名称';


--
-- Name: COLUMN t_rag_trace_run.entry_method; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.entry_method IS '入口方法';


--
-- Name: COLUMN t_rag_trace_run.conversation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.conversation_id IS '会话ID';


--
-- Name: COLUMN t_rag_trace_run.task_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.task_id IS '任务ID';


--
-- Name: COLUMN t_rag_trace_run.user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.user_id IS '用户ID';


--
-- Name: COLUMN t_rag_trace_run.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.status IS 'RUNNING/SUCCESS/ERROR';


--
-- Name: COLUMN t_rag_trace_run.error_message; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.error_message IS '错误信息';


--
-- Name: COLUMN t_rag_trace_run.start_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.start_time IS '开始时间';


--
-- Name: COLUMN t_rag_trace_run.end_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.end_time IS '结束时间';


--
-- Name: COLUMN t_rag_trace_run.duration_ms; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.duration_ms IS '耗时毫秒';


--
-- Name: COLUMN t_rag_trace_run.extra_data; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.extra_data IS '扩展字段(JSON)';


--
-- Name: COLUMN t_rag_trace_run.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.create_time IS '创建时间';


--
-- Name: COLUMN t_rag_trace_run.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.update_time IS '更新时间';


--
-- Name: COLUMN t_rag_trace_run.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_rag_trace_run.deleted IS '是否删除';


--
-- Name: t_sample_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_sample_question (
    id character varying(20) NOT NULL,
    title character varying(64),
    description character varying(255),
    question character varying(255) NOT NULL,
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0
);


--
-- Name: TABLE t_sample_question; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_sample_question IS '示例问题表';


--
-- Name: COLUMN t_sample_question.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.id IS 'ID';


--
-- Name: COLUMN t_sample_question.title; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.title IS '展示标题';


--
-- Name: COLUMN t_sample_question.description; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.description IS '描述或提示';


--
-- Name: COLUMN t_sample_question.question; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.question IS '示例问题内容';


--
-- Name: COLUMN t_sample_question.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.create_time IS '创建时间';


--
-- Name: COLUMN t_sample_question.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.update_time IS '更新时间';


--
-- Name: COLUMN t_sample_question.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_sample_question.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: t_user; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_user (
    id character varying(20) NOT NULL,
    username character varying(64) NOT NULL,
    password character varying(128) NOT NULL,
    role character varying(32) NOT NULL,
    avatar character varying(512),
    create_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    update_time timestamp without time zone DEFAULT CURRENT_TIMESTAMP,
    deleted smallint DEFAULT 0,
    avatar_key character varying(256),
    preferences jsonb DEFAULT '{"theme": "system", "pageSize": 10}'::jsonb NOT NULL
);


--
-- Name: TABLE t_user; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_user IS '系统用户表';


--
-- Name: COLUMN t_user.id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.id IS '主键ID';


--
-- Name: COLUMN t_user.username; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.username IS '用户名，唯一';


--
-- Name: COLUMN t_user.password; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.password IS '密码';


--
-- Name: COLUMN t_user.role; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.role IS '角色：admin/user';


--
-- Name: COLUMN t_user.avatar; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.avatar IS '用户头像 HTTP(S) 地址，最多 512 字符';


--
-- Name: COLUMN t_user.create_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.create_time IS '创建时间';


--
-- Name: COLUMN t_user.update_time; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.update_time IS '更新时间';


--
-- Name: COLUMN t_user.deleted; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.deleted IS '是否删除 0：正常 1：删除';


--
-- Name: COLUMN t_user.avatar_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.avatar_key IS 'Server-owned avatar asset key; never accepted from a client';


--
-- Name: COLUMN t_user.preferences; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_user.preferences IS 'Validated personal theme and default page size';


--
-- Name: t_user_avatar_asset; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_user_avatar_asset (
    object_key character varying(256) NOT NULL,
    user_id character varying(20) NOT NULL,
    public_url character varying(512) NOT NULL,
    create_time timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: TABLE t_user_avatar_asset; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_user_avatar_asset IS 'Owned avatar asset registry for bounded orphan cleanup';


--
-- Name: t_biz_change_log t_biz_change_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_biz_change_log
    ADD CONSTRAINT t_biz_change_log_pkey PRIMARY KEY (id);


--
-- Name: t_chat_task t_chat_task_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT t_chat_task_pkey PRIMARY KEY (id);


--
-- Name: t_conversation t_conversation_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_conversation
    ADD CONSTRAINT t_conversation_pkey PRIMARY KEY (id);


--
-- Name: t_conversation_summary t_conversation_summary_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_conversation_summary
    ADD CONSTRAINT t_conversation_summary_pkey PRIMARY KEY (id);


--
-- Name: t_ingestion_pipeline_node t_ingestion_pipeline_node_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_pipeline_node
    ADD CONSTRAINT t_ingestion_pipeline_node_pkey PRIMARY KEY (id);


--
-- Name: t_ingestion_pipeline t_ingestion_pipeline_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_pipeline
    ADD CONSTRAINT t_ingestion_pipeline_pkey PRIMARY KEY (id);


--
-- Name: t_ingestion_task_node t_ingestion_task_node_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_task_node
    ADD CONSTRAINT t_ingestion_task_node_pkey PRIMARY KEY (id);


--
-- Name: t_ingestion_task t_ingestion_task_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_task
    ADD CONSTRAINT t_ingestion_task_pkey PRIMARY KEY (id);


--
-- Name: t_intent_node t_intent_node_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_intent_node
    ADD CONSTRAINT t_intent_node_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_base t_knowledge_base_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_base
    ADD CONSTRAINT t_knowledge_base_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_chunk t_knowledge_chunk_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_chunk
    ADD CONSTRAINT t_knowledge_chunk_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_document_chunk_log t_knowledge_document_chunk_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_document_chunk_log
    ADD CONSTRAINT t_knowledge_document_chunk_log_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_document t_knowledge_document_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_document
    ADD CONSTRAINT t_knowledge_document_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_document_schedule_exec t_knowledge_document_schedule_exec_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_document_schedule_exec
    ADD CONSTRAINT t_knowledge_document_schedule_exec_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_document_schedule t_knowledge_document_schedule_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_document_schedule
    ADD CONSTRAINT t_knowledge_document_schedule_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_file_cleanup t_knowledge_file_cleanup_file_url_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_file_cleanup
    ADD CONSTRAINT t_knowledge_file_cleanup_file_url_key UNIQUE (file_url);


--
-- Name: t_knowledge_file_cleanup t_knowledge_file_cleanup_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_file_cleanup
    ADD CONSTRAINT t_knowledge_file_cleanup_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_vector t_knowledge_vector_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_vector
    ADD CONSTRAINT t_knowledge_vector_pkey PRIMARY KEY (id);


--
-- Name: t_message_feedback t_message_feedback_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_message_feedback
    ADD CONSTRAINT t_message_feedback_pkey PRIMARY KEY (id);


--
-- Name: t_message t_message_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_message
    ADD CONSTRAINT t_message_pkey PRIMARY KEY (id);


--
-- Name: t_query_term_mapping t_query_term_mapping_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_query_term_mapping
    ADD CONSTRAINT t_query_term_mapping_pkey PRIMARY KEY (id);


--
-- Name: t_rag_trace_node t_rag_trace_node_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_rag_trace_node
    ADD CONSTRAINT t_rag_trace_node_pkey PRIMARY KEY (id);


--
-- Name: t_rag_trace_run t_rag_trace_run_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_rag_trace_run
    ADD CONSTRAINT t_rag_trace_run_pkey PRIMARY KEY (id);


--
-- Name: t_sample_question t_sample_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_sample_question
    ADD CONSTRAINT t_sample_question_pkey PRIMARY KEY (id);


--
-- Name: t_user_avatar_asset t_user_avatar_asset_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_user_avatar_asset
    ADD CONSTRAINT t_user_avatar_asset_pkey PRIMARY KEY (object_key);


--
-- Name: t_user t_user_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_user
    ADD CONSTRAINT t_user_pkey PRIMARY KEY (id);


--
-- Name: t_chat_task uk_chat_task_answer; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT uk_chat_task_answer UNIQUE (assistant_message_id);


--
-- Name: t_chat_task uk_chat_task_request; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT uk_chat_task_request UNIQUE (user_id, request_id);


--
-- Name: t_knowledge_base uk_collection_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_base
    ADD CONSTRAINT uk_collection_name UNIQUE (collection_name);


--
-- Name: t_conversation uk_conversation_user; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_conversation
    ADD CONSTRAINT uk_conversation_user UNIQUE (conversation_id, user_id);


--
-- Name: t_knowledge_document_schedule uk_doc_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_document_schedule
    ADD CONSTRAINT uk_doc_id UNIQUE (doc_id);


--
-- Name: t_ingestion_pipeline uk_ingestion_pipeline_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_pipeline
    ADD CONSTRAINT uk_ingestion_pipeline_name UNIQUE (name, deleted);


--
-- Name: t_ingestion_pipeline_node uk_ingestion_pipeline_node; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_ingestion_pipeline_node
    ADD CONSTRAINT uk_ingestion_pipeline_node UNIQUE (pipeline_id, node_id, deleted);


--
-- Name: t_message_feedback uk_msg_user; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_message_feedback
    ADD CONSTRAINT uk_msg_user UNIQUE (message_id, user_id);


--
-- Name: t_rag_trace_run uk_run_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_rag_trace_run
    ADD CONSTRAINT uk_run_id UNIQUE (trace_id);


--
-- Name: t_rag_trace_node uk_run_node; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_rag_trace_node
    ADD CONSTRAINT uk_run_node UNIQUE (trace_id, node_id);


--
-- Name: t_user uk_user_username; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_user
    ADD CONSTRAINT uk_user_username UNIQUE (username);


--
-- Name: idx_avatar_asset_retention; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_avatar_asset_retention ON public.t_user_avatar_asset USING btree (create_time);


--
-- Name: idx_biz_change_log_biz; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_biz_change_log_biz ON public.t_biz_change_log USING btree (biz_type, biz_id);


--
-- Name: idx_biz_change_log_operator; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_biz_change_log_operator ON public.t_biz_change_log USING btree (operator_id);


--
-- Name: idx_biz_change_log_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_biz_change_log_time ON public.t_biz_change_log USING btree (create_time);


--
-- Name: idx_chat_task_conversation; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_task_conversation ON public.t_chat_task USING btree (conversation_id, user_id, create_time);


--
-- Name: idx_chat_task_deadline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_task_deadline ON public.t_chat_task USING btree (deadline_at) WHERE ((status)::text = 'RUNNING'::text);


--
-- Name: idx_chunk_task_deadline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chunk_task_deadline ON public.t_knowledge_document_chunk_log USING btree (deadline) WHERE ((status)::text = ANY ((ARRAY['pending'::character varying, 'running'::character varying])::text[]));


--
-- Name: idx_conv_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_conv_user ON public.t_conversation_summary USING btree (conversation_id, user_id);


--
-- Name: idx_conversation_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_conversation_id ON public.t_message_feedback USING btree (conversation_id);


--
-- Name: idx_conversation_summary; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_conversation_summary ON public.t_message USING btree (conversation_id, user_id, create_time);


--
-- Name: idx_conversation_user_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_conversation_user_time ON public.t_message USING btree (conversation_id, user_id, create_time);


--
-- Name: idx_doc_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_doc_id ON public.t_knowledge_chunk USING btree (doc_id);


--
-- Name: idx_doc_id_exec; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_doc_id_exec ON public.t_knowledge_document_schedule_exec USING btree (doc_id);


--
-- Name: idx_doc_id_log; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_doc_id_log ON public.t_knowledge_document_chunk_log USING btree (doc_id);


--
-- Name: idx_domain; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_domain ON public.t_query_term_mapping USING btree (domain);


--
-- Name: idx_ingestion_pipeline_node_pipeline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_pipeline_node_pipeline ON public.t_ingestion_pipeline_node USING btree (pipeline_id);


--
-- Name: idx_ingestion_task_node_pipeline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_task_node_pipeline ON public.t_ingestion_task_node USING btree (pipeline_id);


--
-- Name: idx_ingestion_task_node_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_task_node_status ON public.t_ingestion_task_node USING btree (status);


--
-- Name: idx_ingestion_task_node_task; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_task_node_task ON public.t_ingestion_task_node USING btree (task_id);


--
-- Name: idx_ingestion_task_pipeline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_task_pipeline ON public.t_ingestion_task USING btree (pipeline_id);


--
-- Name: idx_ingestion_task_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ingestion_task_status ON public.t_ingestion_task USING btree (status);


--
-- Name: idx_intent_parent; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_intent_parent ON public.t_intent_node USING btree (parent_code) WHERE (deleted = 0);


--
-- Name: idx_kb_file_cleanup_due; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_file_cleanup_due ON public.t_knowledge_file_cleanup USING btree (next_attempt_time);


--
-- Name: idx_kb_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_id ON public.t_knowledge_document USING btree (kb_id);


--
-- Name: idx_kb_init_due; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_init_due ON public.t_knowledge_base USING btree (next_init_time) WHERE ((deleted = 0) AND ((init_status)::text = ANY ((ARRAY['initializing'::character varying, 'failed'::character varying])::text[])));


--
-- Name: idx_kb_name; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_name ON public.t_knowledge_base USING btree (name);


--
-- Name: idx_kb_refresh_deadline; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_refresh_deadline ON public.t_knowledge_document_schedule_exec USING btree (deadline) WHERE ((status)::text = 'running'::text);


--
-- Name: idx_kv_collection_name; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kv_collection_name ON public.t_knowledge_vector USING btree (collection_name);


--
-- Name: idx_kv_embedding; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kv_embedding ON public.t_knowledge_vector USING hnsw (embedding public.vector_cosine_ops);


--
-- Name: idx_kv_metadata; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kv_metadata ON public.t_knowledge_vector USING gin (metadata);


--
-- Name: idx_lock_until; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_lock_until ON public.t_knowledge_document_schedule USING btree (lock_until);


--
-- Name: idx_management_audit_biz; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_management_audit_biz ON public.t_biz_change_log USING btree (biz_type, biz_id);


--
-- Name: idx_management_audit_operator; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_management_audit_operator ON public.t_biz_change_log USING btree (operator_id);


--
-- Name: idx_management_audit_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_management_audit_time ON public.t_biz_change_log USING btree (create_time);


--
-- Name: idx_management_sample_deleted; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_management_sample_deleted ON public.t_sample_question USING btree (deleted);


--
-- Name: idx_next_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_next_run ON public.t_knowledge_document_schedule USING btree (next_run_time);


--
-- Name: idx_sample_question_deleted; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sample_question_deleted ON public.t_sample_question USING btree (deleted);


--
-- Name: idx_schedule_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_schedule_time ON public.t_knowledge_document_schedule_exec USING btree (schedule_id, start_time);


--
-- Name: idx_source; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_source ON public.t_query_term_mapping USING btree (source_term);


--
-- Name: idx_task_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_id ON public.t_rag_trace_run USING btree (task_id);


--
-- Name: idx_user_avatar_key; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_avatar_key ON public.t_user USING btree (avatar_key) WHERE ((deleted = 0) AND (avatar_key IS NOT NULL));


--
-- Name: idx_user_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_id ON public.t_message_feedback USING btree (user_id);


--
-- Name: idx_user_id_trace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_id_trace ON public.t_rag_trace_run USING btree (user_id);


--
-- Name: idx_user_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_time ON public.t_conversation USING btree (user_id, last_time);


--
-- Name: uk_chat_task_running; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uk_chat_task_running ON public.t_chat_task USING btree (conversation_id, user_id) WHERE ((status)::text = 'RUNNING'::text);


--
-- Name: uk_conversation_summary_active; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uk_conversation_summary_active ON public.t_conversation_summary USING btree (conversation_id, user_id) WHERE (deleted = 0);


--
-- Name: uk_intent_code_active; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uk_intent_code_active ON public.t_intent_node USING btree (intent_code) WHERE (deleted = 0);


--
-- Name: uk_kb_active_name; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uk_kb_active_name ON public.t_knowledge_base USING btree (btrim(regexp_replace((name)::text, '[[:space:]]+'::text, ' '::text, 'g'::text))) WHERE (deleted = 0);


--
-- Name: t_chat_task fk_chat_task_conversation; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT fk_chat_task_conversation FOREIGN KEY (conversation_id, user_id) REFERENCES public.t_conversation(conversation_id, user_id);


--
-- Name: t_chat_task t_chat_task_assistant_message_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT t_chat_task_assistant_message_id_fkey FOREIGN KEY (assistant_message_id) REFERENCES public.t_message(id);


--
-- Name: t_chat_task t_chat_task_user_message_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chat_task
    ADD CONSTRAINT t_chat_task_user_message_id_fkey FOREIGN KEY (user_message_id) REFERENCES public.t_message(id);


--
-- PostgreSQL database dump complete
--


