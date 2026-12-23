-- RuiLog 数据库初始化 SQL（PG 兼容：PostgreSQL 12+ / PolarDB-PG / GaussDB-PG 兼容模式）
-- 版本：0.2.2    导出时间：2026-12-14    来源：8 个服务在空库上完整初始化后的结构
-- 用法：先建库与账号，再用该账号连库执行本脚本；脚本只建结构，不含业务数据。
-- 目标 schema：脚本按 search_path 建对象。要用业务 schema（GaussDB 现场常因 public 无建表权限）时，
--             先 CREATE SCHEMA <schema> AUTHORIZATION <user>; 再在本文件开头把
--             SET search_path TO public; 改成 SET search_path TO <schema>;
-- 重复执行：对象已存在会报错，属正常现象，可只执行缺失部分；平台启动也会自动补建缺失表。

--
-- PostgreSQL database dump
--


-- Dumped from database version 16.16
-- Dumped by pg_dump version 16.16

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SET search_path TO public;
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;


SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: agent_commands; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE agent_commands (
    id integer NOT NULL,
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    hostname text NOT NULL,
    type text NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    task_id integer,
    detail text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    delivered_at timestamp with time zone,
    acked_at timestamp with time zone
);


--
-- Name: agent_commands_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE agent_commands_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agent_commands_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE agent_commands_id_seq OWNED BY agent_commands.id;


--
-- Name: agent_upgrade_tasks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE agent_upgrade_tasks (
    id integer NOT NULL,
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    target_version text NOT NULL,
    concurrency integer DEFAULT 1 NOT NULL,
    created_by text DEFAULT 'system'::text,
    status text DEFAULT 'running'::text NOT NULL,
    note text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone
);


--
-- Name: agent_upgrade_tasks_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE agent_upgrade_tasks_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agent_upgrade_tasks_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE agent_upgrade_tasks_id_seq OWNED BY agent_upgrade_tasks.id;


--
-- Name: agents; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE agents (
    id integer NOT NULL,
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    hostname text NOT NULL,
    ip text,
    observed_ip text,
    version text,
    region text,
    os text,
    status_override text,
    heartbeat_timeout_sec integer,
    host_values jsonb DEFAULT '[]'::jsonb NOT NULL,
    source_keys jsonb DEFAULT '[]'::jsonb NOT NULL,
    field_map jsonb DEFAULT '{}'::jsonb NOT NULL,
    config jsonb DEFAULT '{}'::jsonb NOT NULL,
    tags jsonb DEFAULT '[]'::jsonb NOT NULL,
    extra jsonb DEFAULT '{}'::jsonb NOT NULL,
    note text,
    heartbeat_count bigint DEFAULT 0 NOT NULL,
    first_seen timestamp with time zone DEFAULT now() NOT NULL,
    last_seen timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: agents_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE agents_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: agents_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE agents_id_seq OWNED BY agents.id;


--
-- Name: ai_capabilities; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE ai_capabilities (
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    cap_key text NOT NULL,
    name text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    status text DEFAULT 'planned'::text NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    config jsonb DEFAULT '{}'::jsonb NOT NULL,
    note text DEFAULT ''::text NOT NULL,
    sort_order integer DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: ai_grammar_rules; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE ai_grammar_rules (
    id integer NOT NULL,
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    category text NOT NULL,
    rule_key text NOT NULL,
    rule_value text DEFAULT ''::text NOT NULL,
    priority integer DEFAULT 0 NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    note text DEFAULT ''::text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: ai_grammar_rules_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE ai_grammar_rules_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: ai_grammar_rules_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE ai_grammar_rules_id_seq OWNED BY ai_grammar_rules.id;


--
-- Name: ai_model_providers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE ai_model_providers (
    id integer NOT NULL,
    tenant_id text DEFAULT 'i6000'::text NOT NULL,
    name text NOT NULL,
    kind text NOT NULL,
    provider text DEFAULT 'custom'::text NOT NULL,
    base_url text DEFAULT ''::text NOT NULL,
    model_name text DEFAULT ''::text NOT NULL,
    api_key text DEFAULT ''::text NOT NULL,
    cli_path text DEFAULT ''::text NOT NULL,
    cli_args text DEFAULT ''::text NOT NULL,
    work_dir text DEFAULT ''::text NOT NULL,
    timeout integer DEFAULT 30 NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    is_default boolean DEFAULT false NOT NULL,
    note text DEFAULT ''::text NOT NULL,
    extra jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: ai_model_providers_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE ai_model_providers_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: ai_model_providers_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE ai_model_providers_id_seq OWNED BY ai_model_providers.id;


--
-- Name: alarm_event_episodes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE alarm_event_episodes (
    tenant character varying(191) NOT NULL,
    event_id character varying(191) NOT NULL,
    episode_start bigint NOT NULL,
    last_seen bigint NOT NULL
);


--
-- Name: alarm_event_states; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE alarm_event_states (
    tenant text DEFAULT 'default'::text NOT NULL,
    event_id text NOT NULL,
    status text DEFAULT '告警中'::text NOT NULL,
    handler text,
    reason text,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: alarm_notify_state; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE alarm_notify_state (
    tenant text NOT NULL,
    event_id text NOT NULL,
    last_notified_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: alarm_rule_templates; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE alarm_rule_templates (
    id integer NOT NULL,
    name text NOT NULL,
    category text DEFAULT '通用'::text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    match_source text,
    match_log_class text,
    match_source_type text,
    match_level text,
    match_status_gte integer,
    keyword text,
    window_minutes integer DEFAULT 5 NOT NULL,
    threshold integer DEFAULT 1 NOT NULL,
    level text DEFAULT '警告'::text NOT NULL,
    notify text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    owner text DEFAULT 'system'::text NOT NULL,
    sort_order integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: alarm_rule_templates_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE alarm_rule_templates_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: alarm_rule_templates_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE alarm_rule_templates_id_seq OWNED BY alarm_rule_templates.id;


--
-- Name: alarm_rules; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE alarm_rules (
    id integer NOT NULL,
    tenant text DEFAULT 'default'::text NOT NULL,
    name text NOT NULL,
    match_source text,
    match_log_class text,
    match_source_type text,
    match_level text,
    match_status_gte integer,
    keyword text,
    window_minutes integer DEFAULT 5 NOT NULL,
    threshold integer DEFAULT 1 NOT NULL,
    level text DEFAULT '警告'::text NOT NULL,
    notify text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    owner text DEFAULT 'system'::text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: alarm_rules_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE alarm_rules_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: alarm_rules_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE alarm_rules_id_seq OWNED BY alarm_rules.id;


--
-- Name: audit_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE audit_log (
    id bigint NOT NULL,
    tenant_id integer,
    user_id integer,
    user_name text DEFAULT ''::text NOT NULL,
    account text DEFAULT ''::text NOT NULL,
    action text NOT NULL,
    target text DEFAULT ''::text NOT NULL,
    detail jsonb DEFAULT '{}'::jsonb NOT NULL,
    ip text DEFAULT ''::text NOT NULL,
    result text DEFAULT 'success'::text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: audit_log_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE audit_log_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: audit_log_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE audit_log_id_seq OWNED BY audit_log.id;


--
-- Name: dashboards; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE dashboards (
    id integer NOT NULL,
    tenant text DEFAULT 'default'::text NOT NULL,
    name text NOT NULL,
    owner text DEFAULT '系统'::text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    status text DEFAULT 'running'::text NOT NULL,
    default_range text DEFAULT '近 24 小时'::text NOT NULL,
    widgets jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: dashboards_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE dashboards_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: dashboards_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE dashboards_id_seq OWNED BY dashboards.id;


--
-- Name: data_sources; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE data_sources (
    id integer NOT NULL,
    tenant text DEFAULT 'default'::text NOT NULL,
    source_key text NOT NULL,
    display_name text,
    ingest_type text DEFAULT 'Agent'::text NOT NULL,
    endpoint text,
    region text,
    encoding text DEFAULT 'UTF-8'::text,
    parser_rule text,
    sample_rate integer DEFAULT 100,
    target_index text,
    field_map jsonb DEFAULT '{}'::jsonb NOT NULL,
    tags jsonb DEFAULT '[]'::jsonb NOT NULL,
    extra jsonb DEFAULT '{}'::jsonb NOT NULL,
    status_override text,
    silence_warn_min integer,
    silence_offline_min integer,
    owner text DEFAULT 'system'::text,
    note text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: data_sources_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE data_sources_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: data_sources_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE data_sources_id_seq OWNED BY data_sources.id;


--
-- Name: hosts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE hosts (
    host text NOT NULL,
    tenant text NOT NULL,
    env text DEFAULT 'prod'::text NOT NULL,
    role text,
    note text,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: ingest_security_audit; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE ingest_security_audit (
    id integer NOT NULL,
    ts timestamp with time zone DEFAULT now() NOT NULL,
    collector_code text DEFAULT ''::text NOT NULL,
    action text NOT NULL,
    injected text DEFAULT ''::text NOT NULL,
    inferred text DEFAULT ''::text NOT NULL,
    final_tenant text DEFAULT ''::text NOT NULL,
    host text DEFAULT ''::text NOT NULL,
    src_file text DEFAULT ''::text NOT NULL,
    sample text DEFAULT ''::text NOT NULL
);


--
-- Name: ingest_security_audit_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE ingest_security_audit_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: ingest_security_audit_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE ingest_security_audit_id_seq OWNED BY ingest_security_audit.id;


--
-- Name: ingest_settings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE ingest_settings (
    key text NOT NULL,
    value jsonb DEFAULT '{}'::jsonb NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: log_collectors; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE log_collectors (
    id integer NOT NULL,
    code text NOT NULL,
    name text DEFAULT ''::text NOT NULL,
    tenant_allow jsonb DEFAULT '[]'::jsonb NOT NULL,
    key_hash text DEFAULT ''::text NOT NULL,
    last_seen timestamp with time zone,
    retire_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: log_collectors_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE log_collectors_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: log_collectors_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE log_collectors_id_seq OWNED BY log_collectors.id;


--
-- Name: log_parsers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE log_parsers (
    id integer NOT NULL,
    code text NOT NULL,
    name text NOT NULL,
    ptype text NOT NULL,
    definition jsonb DEFAULT '{}'::jsonb NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: log_parsers_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE log_parsers_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: log_parsers_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE log_parsers_id_seq OWNED BY log_parsers.id;


--
-- Name: log_pipelines; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE log_pipelines (
    id integer NOT NULL,
    code text NOT NULL,
    name text NOT NULL,
    priority integer DEFAULT 100 NOT NULL,
    match jsonb DEFAULT '{}'::jsonb NOT NULL,
    parser_id integer,
    mapping jsonb DEFAULT '{}'::jsonb NOT NULL,
    tenant_code text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: log_pipelines_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE log_pipelines_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: log_pipelines_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE log_pipelines_id_seq OWNED BY log_pipelines.id;


--
-- Name: namespace_tenant; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE namespace_tenant (
    namespace text NOT NULL,
    tenant text NOT NULL,
    note text DEFAULT ''::text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: notifications; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE notifications (
    id integer NOT NULL,
    tenant text NOT NULL,
    user_id bigint NOT NULL,
    event_id text NOT NULL,
    rule_name text DEFAULT ''::text NOT NULL,
    level text DEFAULT '警告'::text NOT NULL,
    title text DEFAULT ''::text NOT NULL,
    body text DEFAULT ''::text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    read_at timestamp with time zone,
    occurrence bigint DEFAULT 0 NOT NULL
);


--
-- Name: notifications_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE notifications_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: notifications_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE notifications_id_seq OWNED BY notifications.id;


--
-- Name: permissions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE permissions (
    id integer NOT NULL,
    role_key text NOT NULL,
    resource text NOT NULL,
    action text NOT NULL
);


--
-- Name: permissions_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE permissions_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: permissions_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE permissions_id_seq OWNED BY permissions.id;


--
-- Name: platform_health_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE platform_health_events (
    event_id character varying(128) NOT NULL,
    name text NOT NULL,
    level character varying(16) NOT NULL,
    source character varying(128) NOT NULL,
    component character varying(64) NOT NULL,
    group_name character varying(32) DEFAULT ''::character varying NOT NULL,
    health_status character varying(16) NOT NULL,
    detail text,
    status character varying(16) NOT NULL,
    first_seen timestamp without time zone NOT NULL,
    last_seen timestamp without time zone NOT NULL,
    recovered_at timestamp without time zone,
    updated_at timestamp without time zone NOT NULL
);


--
-- Name: roles; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE roles (
    key text NOT NULL,
    name text NOT NULL,
    scope_desc text DEFAULT ''::text NOT NULL,
    is_builtin boolean DEFAULT true NOT NULL,
    sort_order integer DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: saved_views; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE saved_views (
    id integer NOT NULL,
    tenant_id text NOT NULL,
    owner text NOT NULL,
    name text NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now(),
    updated_at timestamp with time zone DEFAULT now()
);


--
-- Name: saved_views_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE saved_views_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: saved_views_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE saved_views_id_seq OWNED BY saved_views.id;


--
-- Name: storage_config; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE storage_config (
    id smallint DEFAULT 1 NOT NULL,
    retain_days integer DEFAULT 30 NOT NULL,
    roll_threshold integer DEFAULT 80 NOT NULL,
    hot_cold_strategy text DEFAULT 'hot7d'::text NOT NULL,
    quota_gb integer DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    aggregate_retain_days integer DEFAULT 90 NOT NULL,
    CONSTRAINT storage_config_id_check CHECK ((id = 1))
);


--
-- Name: storage_snapshots; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE storage_snapshots (
    snap_date date NOT NULL,
    scope text DEFAULT 'all'::text NOT NULL,
    used_bytes bigint DEFAULT 0 NOT NULL,
    doc_count bigint DEFAULT 0 NOT NULL,
    index_count integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: system_params; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE system_params (
    pkey text NOT NULL,
    pvalue text DEFAULT ''::text NOT NULL,
    ptype text DEFAULT 'string'::text NOT NULL,
    label text DEFAULT ''::text NOT NULL,
    note text DEFAULT ''::text NOT NULL,
    options jsonb DEFAULT '[]'::jsonb NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: tenant_quotas; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE tenant_quotas (
    tenant_code text NOT NULL,
    quota_gb integer DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: tenants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE tenants (
    id integer NOT NULL,
    code text NOT NULL,
    name text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: tenants_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE tenants_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: tenants_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE tenants_id_seq OWNED BY tenants.id;


--
-- Name: users; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE users (
    id integer NOT NULL,
    tenant_id integer NOT NULL,
    account text NOT NULL,
    name text NOT NULL,
    password_hash text NOT NULL,
    role_key text NOT NULL,
    phone text DEFAULT ''::text NOT NULL,
    email text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    last_login_at timestamp with time zone,
    last_login_ip text DEFAULT ''::text NOT NULL,
    is_builtin boolean DEFAULT false NOT NULL,
    token_version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: users_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE users_id_seq
    AS integer
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: users_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE users_id_seq OWNED BY users.id;


--
-- Name: agent_commands id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY agent_commands ALTER COLUMN id SET DEFAULT nextval('agent_commands_id_seq'::regclass);


--
-- Name: agent_upgrade_tasks id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY agent_upgrade_tasks ALTER COLUMN id SET DEFAULT nextval('agent_upgrade_tasks_id_seq'::regclass);


--
-- Name: agents id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY agents ALTER COLUMN id SET DEFAULT nextval('agents_id_seq'::regclass);


--
-- Name: ai_grammar_rules id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY ai_grammar_rules ALTER COLUMN id SET DEFAULT nextval('ai_grammar_rules_id_seq'::regclass);


--
-- Name: ai_model_providers id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY ai_model_providers ALTER COLUMN id SET DEFAULT nextval('ai_model_providers_id_seq'::regclass);


--
-- Name: alarm_rule_templates id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_rule_templates ALTER COLUMN id SET DEFAULT nextval('alarm_rule_templates_id_seq'::regclass);


--
-- Name: alarm_rules id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_rules ALTER COLUMN id SET DEFAULT nextval('alarm_rules_id_seq'::regclass);


--
-- Name: audit_log id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY audit_log ALTER COLUMN id SET DEFAULT nextval('audit_log_id_seq'::regclass);


--
-- Name: dashboards id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY dashboards ALTER COLUMN id SET DEFAULT nextval('dashboards_id_seq'::regclass);


--
-- Name: data_sources id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY data_sources ALTER COLUMN id SET DEFAULT nextval('data_sources_id_seq'::regclass);


--
-- Name: ingest_security_audit id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY ingest_security_audit ALTER COLUMN id SET DEFAULT nextval('ingest_security_audit_id_seq'::regclass);


--
-- Name: log_collectors id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_collectors ALTER COLUMN id SET DEFAULT nextval('log_collectors_id_seq'::regclass);


--
-- Name: log_parsers id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_parsers ALTER COLUMN id SET DEFAULT nextval('log_parsers_id_seq'::regclass);


--
-- Name: log_pipelines id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_pipelines ALTER COLUMN id SET DEFAULT nextval('log_pipelines_id_seq'::regclass);


--
-- Name: notifications id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY notifications ALTER COLUMN id SET DEFAULT nextval('notifications_id_seq'::regclass);


--
-- Name: permissions id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY permissions ALTER COLUMN id SET DEFAULT nextval('permissions_id_seq'::regclass);


--
-- Name: saved_views id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY saved_views ALTER COLUMN id SET DEFAULT nextval('saved_views_id_seq'::regclass);


--
-- Name: tenants id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY tenants ALTER COLUMN id SET DEFAULT nextval('tenants_id_seq'::regclass);


--
-- Name: users id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY users ALTER COLUMN id SET DEFAULT nextval('users_id_seq'::regclass);


--
-- Name: agent_commands agent_commands_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY agent_commands
    ADD CONSTRAINT agent_commands_pkey PRIMARY KEY (id);


--
-- Name: agent_upgrade_tasks agent_upgrade_tasks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY agent_upgrade_tasks
    ADD CONSTRAINT agent_upgrade_tasks_pkey PRIMARY KEY (id);


--
-- Name: agents agents_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY agents
    ADD CONSTRAINT agents_pkey PRIMARY KEY (id);


--
-- Name: ai_grammar_rules ai_grammar_rules_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY ai_grammar_rules
    ADD CONSTRAINT ai_grammar_rules_pkey PRIMARY KEY (id);


--
-- Name: ai_model_providers ai_model_providers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY ai_model_providers
    ADD CONSTRAINT ai_model_providers_pkey PRIMARY KEY (id);


--
-- Name: alarm_event_episodes alarm_event_episodes_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_event_episodes
    ADD CONSTRAINT alarm_event_episodes_pkey PRIMARY KEY (tenant, event_id);


--
-- Name: alarm_event_states alarm_event_states_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_event_states
    ADD CONSTRAINT alarm_event_states_pkey PRIMARY KEY (tenant, event_id);


--
-- Name: alarm_notify_state alarm_notify_state_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_notify_state
    ADD CONSTRAINT alarm_notify_state_pkey PRIMARY KEY (tenant, event_id);


--
-- Name: alarm_rule_templates alarm_rule_templates_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_rule_templates
    ADD CONSTRAINT alarm_rule_templates_pkey PRIMARY KEY (id);


--
-- Name: alarm_rules alarm_rules_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY alarm_rules
    ADD CONSTRAINT alarm_rules_pkey PRIMARY KEY (id);


--
-- Name: audit_log audit_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY audit_log
    ADD CONSTRAINT audit_log_pkey PRIMARY KEY (id);


--
-- Name: dashboards dashboards_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY dashboards
    ADD CONSTRAINT dashboards_pkey PRIMARY KEY (id);


--
-- Name: data_sources data_sources_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY data_sources
    ADD CONSTRAINT data_sources_pkey PRIMARY KEY (id);


--
-- Name: data_sources data_sources_tenant_source_key_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY data_sources
    ADD CONSTRAINT data_sources_tenant_source_key_key UNIQUE (tenant, source_key);


--
-- Name: hosts hosts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY hosts
    ADD CONSTRAINT hosts_pkey PRIMARY KEY (host);


--
-- Name: ingest_security_audit ingest_security_audit_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY ingest_security_audit
    ADD CONSTRAINT ingest_security_audit_pkey PRIMARY KEY (id);


--
-- Name: ingest_settings ingest_settings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY ingest_settings
    ADD CONSTRAINT ingest_settings_pkey PRIMARY KEY (key);


--
-- Name: log_collectors log_collectors_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_collectors
    ADD CONSTRAINT log_collectors_code_key UNIQUE (code);


--
-- Name: log_collectors log_collectors_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_collectors
    ADD CONSTRAINT log_collectors_pkey PRIMARY KEY (id);


--
-- Name: log_parsers log_parsers_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_parsers
    ADD CONSTRAINT log_parsers_code_key UNIQUE (code);


--
-- Name: log_parsers log_parsers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_parsers
    ADD CONSTRAINT log_parsers_pkey PRIMARY KEY (id);


--
-- Name: log_pipelines log_pipelines_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_pipelines
    ADD CONSTRAINT log_pipelines_code_key UNIQUE (code);


--
-- Name: log_pipelines log_pipelines_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_pipelines
    ADD CONSTRAINT log_pipelines_pkey PRIMARY KEY (id);


--
-- Name: namespace_tenant namespace_tenant_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY namespace_tenant
    ADD CONSTRAINT namespace_tenant_pkey PRIMARY KEY (namespace);


--
-- Name: notifications notifications_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY notifications
    ADD CONSTRAINT notifications_pkey PRIMARY KEY (id);


--
-- Name: permissions permissions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY permissions
    ADD CONSTRAINT permissions_pkey PRIMARY KEY (id);


--
-- Name: permissions permissions_role_key_resource_action_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY permissions
    ADD CONSTRAINT permissions_role_key_resource_action_key UNIQUE (role_key, resource, action);


--
-- Name: platform_health_events platform_health_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY platform_health_events
    ADD CONSTRAINT platform_health_events_pkey PRIMARY KEY (event_id);


--
-- Name: roles roles_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY roles
    ADD CONSTRAINT roles_pkey PRIMARY KEY (key);


--
-- Name: saved_views saved_views_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY saved_views
    ADD CONSTRAINT saved_views_pkey PRIMARY KEY (id);


--
-- Name: saved_views saved_views_tenant_id_owner_name_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY saved_views
    ADD CONSTRAINT saved_views_tenant_id_owner_name_key UNIQUE (tenant_id, owner, name);


--
-- Name: storage_config storage_config_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY storage_config
    ADD CONSTRAINT storage_config_pkey PRIMARY KEY (id);


--
-- Name: storage_snapshots storage_snapshots_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY storage_snapshots
    ADD CONSTRAINT storage_snapshots_pkey PRIMARY KEY (snap_date, scope);


--
-- Name: system_params system_params_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY system_params
    ADD CONSTRAINT system_params_pkey PRIMARY KEY (pkey);


--
-- Name: tenant_quotas tenant_quotas_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY tenant_quotas
    ADD CONSTRAINT tenant_quotas_pkey PRIMARY KEY (tenant_code);


--
-- Name: tenants tenants_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY tenants
    ADD CONSTRAINT tenants_code_key UNIQUE (code);


--
-- Name: tenants tenants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY tenants
    ADD CONSTRAINT tenants_pkey PRIMARY KEY (id);


--
-- Name: users users_account_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY users
    ADD CONSTRAINT users_account_key UNIQUE (account);


--
-- Name: users users_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);


--
-- Name: idx_agent_commands_tenant_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_commands_tenant_status ON agent_commands USING btree (tenant_id, hostname, status);


--
-- Name: idx_agent_upgrade_tasks_tenant; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_upgrade_tasks_tenant ON agent_upgrade_tasks USING btree (tenant_id, id DESC);


--
-- Name: idx_alarm_rules_tenant; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_alarm_rules_tenant ON alarm_rules USING btree (tenant);


--
-- Name: idx_audit_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_created ON audit_log USING btree (created_at DESC);


--
-- Name: idx_dashboards_tenant; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dashboards_tenant ON dashboards USING btree (tenant);


--
-- Name: idx_notifications_user_read; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_notifications_user_read ON notifications USING btree (user_id, read_at);


--
-- Name: idx_users_tenant; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_users_tenant ON users USING btree (tenant_id);


--
-- Name: uq_agents_tenant_hostname; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agents_tenant_hostname ON agents USING btree (tenant_id, hostname);


--
-- Name: uq_ai_capabilities_tenant_key; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_ai_capabilities_tenant_key ON ai_capabilities USING btree (tenant_id, cap_key);


--
-- Name: uq_ai_grammar_tenant_cat_key; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_ai_grammar_tenant_cat_key ON ai_grammar_rules USING btree (tenant_id, category, rule_key);


--
-- Name: uq_ai_providers_tenant_name; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_ai_providers_tenant_name ON ai_model_providers USING btree (tenant_id, name);


--
-- Name: uq_alarm_rule_templates_name; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_alarm_rule_templates_name ON alarm_rule_templates USING btree (name);


--
-- Name: uq_notifications_user_event_occ; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_notifications_user_event_occ ON notifications USING btree (user_id, event_id, occurrence);


--
-- Name: log_pipelines log_pipelines_parser_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY log_pipelines
    ADD CONSTRAINT log_pipelines_parser_id_fkey FOREIGN KEY (parser_id) REFERENCES log_parsers(id) ON DELETE SET NULL;


--
-- Name: permissions permissions_role_key_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY permissions
    ADD CONSTRAINT permissions_role_key_fkey FOREIGN KEY (role_key) REFERENCES roles(key) ON DELETE CASCADE;


--
-- Name: tenant_quotas tenant_quotas_tenant_code_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY tenant_quotas
    ADD CONSTRAINT tenant_quotas_tenant_code_fkey FOREIGN KEY (tenant_code) REFERENCES tenants(code) ON DELETE CASCADE;


--
-- Name: users users_role_key_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY users
    ADD CONSTRAINT users_role_key_fkey FOREIGN KEY (role_key) REFERENCES roles(key);


--
-- Name: users users_tenant_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY users
    ADD CONSTRAINT users_tenant_id_fkey FOREIGN KEY (tenant_id) REFERENCES tenants(id);


--
-- Name: collector_configs / collector_apps; Type: TABLE; Schema: public; Owner: -
-- 容器采集端配置：一个(租户, 命名空间)一条配置，应用清单挂在 collector_apps 下。
--

CREATE TABLE collector_configs (
    id serial PRIMARY KEY,
    tenant_id text DEFAULT '' NOT NULL,
    namespace text NOT NULL,
    name text NOT NULL,
    cluster_id text DEFAULT 'default' NOT NULL,
    image_repo text DEFAULT 'ruilog-fluent-bit' NOT NULL,
    image_version text DEFAULT '0.2.2' NOT NULL,
    image_arch text DEFAULT 'amd64' NOT NULL,
    credential_code text DEFAULT '' NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE UNIQUE INDEX uq_collector_configs_tenant_ns ON collector_configs USING btree (tenant_id, namespace);

CREATE TABLE collector_apps (
    id serial PRIMARY KEY,
    collector_id integer NOT NULL,
    container_name text NOT NULL,
    app_name text NOT NULL,
    multiline text DEFAULT 'ruilog-managed' NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE UNIQUE INDEX uq_collector_apps_container ON collector_apps USING btree (collector_id, container_name);



--
-- Name: log_export_tasks; Type: TABLE; Schema: public; Owner: -
-- 日志异步导出任务：状态落库，文件由 search-service 本地临时目录保存并按过期时间清理。
--

CREATE TABLE IF NOT EXISTS log_export_tasks (
    task_id varchar(64) PRIMARY KEY,
    tenant_id varchar(191) NOT NULL,
    owner varchar(191) NOT NULL,
    status varchar(32) NOT NULL,
    request_payload text NOT NULL,
    total bigint DEFAULT -1 NOT NULL,
    processed bigint DEFAULT 0 NOT NULL,
    file_name varchar(255) DEFAULT '' NOT NULL,
    file_path varchar(1024) DEFAULT '' NOT NULL,
    file_size bigint DEFAULT 0 NOT NULL,
    error_message varchar(1024) DEFAULT '' NOT NULL,
    note varchar(512) DEFAULT '' NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    expires_at timestamp with time zone
);

CREATE INDEX IF NOT EXISTS idx_log_export_tasks_owner ON log_export_tasks USING btree (owner, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_log_export_tasks_status ON log_export_tasks USING btree (status);

--
-- PostgreSQL database dump complete
--

