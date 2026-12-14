-- 华为云 GaussDB 上线前自检（对齐 0.2.2 的兼容策略）
--
-- 0.2.2 起平台不再依赖 ON CONFLICT / MERGE：GaussDB 上没有这两项时自动走
-- 「事务 + 保存点 + UPDATE→INSERT 两步法」。所以本脚本要确认的是**最低前提**：
--   · 能在目标 schema 建表（public 常常没权限，业务 schema 才是正常的）
--   · 能建临时表、能建索引、能用 RETURNING
--   · JSON 列可用（JSONB 优先，没有则 JSON，最差 TEXT，平台会自动降级）
--
-- 用法（端口以实例控制台为准，常见 8000/8001）：
--   PGPASSWORD=<pwd> psql -h <host> -p <port> -U <user> -d ruilog \
--     -f gaussdb-compat-check.sql
-- 全程临时表/事务回滚，不写业务数据。

\set ON_ERROR_STOP off

\echo '=== 0. 库与兼容模式（记录用，PG 兼容模式最佳）==='
select current_database() as db, current_user as usr, current_schema() as schema;
select datname, datcompatibility from pg_database where datname = current_database();

\echo '=== 1. 当前 schema 是否可建表（硬前提，失败请改用业务 schema 或申请权限）==='
create table _g_perm_probe (id int);
drop table _g_perm_probe;

\echo '=== 2. 临时表与 JSONB（平台能力自检会用；无 TEMP 权限会走更保守路径）==='
create temp table _g_json (id int primary key, payload jsonb);
insert into _g_json values (1, '{"app":"ruilog","n":3}');
select payload ->> 'app' as app, (payload ->> 'n')::int as n from _g_json where id = 1;

\echo '=== 3. JSONB 不存在时的降级（平台自动选 json / text）==='
create temp table _g_json_fallback (id int primary key, payload json);
insert into _g_json_fallback values (1, '{"app":"ruilog"}');
select payload ->> 'app' as app from _g_json_fallback where id = 1;

\echo '=== 4. RETURNING（新增数据源路径依赖；不支持时平台改为写后回查）==='
insert into _g_json values (2, '{"app":"ret"}') returning id;

\echo '=== 5. 事务 + 保存点（两步法 UPSERT 的核心，必须支持）==='
begin;
savepoint sp1;
insert into _g_json values (3, '{"app":"sp"}');
rollback to savepoint sp1;
commit;

\echo '=== 6. CREATE INDEX IF NOT EXISTS（不支持时平台先比对 pg_get_indexdef 再建）==='
create index if not exists _g_idx_probe on _g_json (id);

\echo '=== 7. ILIKE 与序列 ==='
select 'RuiLogPlatform' ilike '%platform%' as ilike_ok;
create temp table _g_seq (id serial primary key, v text);
insert into _g_seq (v) values ('a'), ('b');
select max(id) as max_id from _g_seq;

\echo '=== 8. advisory lock（可选，缺失时仅退化为进程内互斥）==='
begin;
select pg_advisory_xact_lock(42);
commit;

\echo '=== 9. ON CONFLICT 是否存在（仅记录；不支持不影响上线）==='
insert into _g_json values (1, '{"app":"ruilog","n":4}')
  on conflict (id) do update set payload = excluded.payload;

\echo '=== 自检结束：1/2/5 必须成功；3/4/6/8 失败会自动降级；9 失败属预期 ==='
\echo '=== 10. 离线初始化 SQL 的 JSON 列选择（记录用）==='
-- 若第 2 段 jsonb 失败、第 3 段 json 成功：初始化脚本要先做替换再执行
--   sed -E 's/\bjsonb\b/json/g' init/sql/ruilog-schema-pgcompat.sql > init/sql/ruilog-schema-json.sql
-- 两段都失败：不要用离线脚本建表，交给平台 GAUSSDB_JSON_MODE=text 自行初始化。
select 'jsonb' as prefer, exists(select 1 from pg_type where typname = 'jsonb') as available
union all
select 'json' as prefer, exists(select 1 from pg_type where typname = 'json') as available;
