-- 华为云 GaussDB 兼容性自检（针对日志平台的真实 SQL 用法）
--
-- 背景：平台代码里有 41 处 ON CONFLICT、23 处 RETURNING、41 处 jsonb、17 处 ILIKE，
-- 其中 5 处是「ON CONFLICT ... RETURNING」组合。GaussDB 只有在 **PG 兼容模式**
-- 下才支持 INSERT ... ON CONFLICT，且官方公告列了若干限制。所以接库前必须跑这份脚本。
--
-- 用法：
--   PGPASSWORD=<pwd> psql -h <gaussdb-host> -p 8000 -U <user> -d <db> \
--     -v ON_ERROR_STOP=0 -f gaussdb-compat-check.sql
--
-- 注意：GaussDB 端口通常不是 5432（常见 8000/8001），以实例控制台为准。
-- 全程临时表，不写业务数据。

\echo '=== 0. 兼容模式（关键：必须是 PG 或 A? 只有 PG 才支持 ON CONFLICT）==='
select datname, datcompatibility from pg_database where datname = current_database();

\echo '=== 1. jsonb 读写 ==='
create temp table _g_json (id int primary key, payload jsonb);
insert into _g_json values (1, '{"app":"ruilog","n":3}');
select payload->>'app' as app, (payload->>'n')::int as n from _g_json where id = 1;

\echo '=== 2. ON CONFLICT DO UPDATE ==='
insert into _g_json values (1, '{"app":"ruilog","n":4}')
  on conflict (id) do update set payload = excluded.payload;
select (payload->>'n')::int as n_after from _g_json where id = 1;

\echo '=== 3. ON CONFLICT DO NOTHING ==='
insert into _g_json values (1, '{"app":"x"}') on conflict (id) do nothing;
select count(*) as still_one from _g_json;

\echo '=== 4. ON CONFLICT + RETURNING（平台有 5 处这么写，最容易失败的一项）==='
insert into _g_json values (2, '{"app":"ret"}')
  on conflict (id) do update set payload = excluded.payload
  returning id, payload->>'app' as app;

\echo '=== 5. CTE + INSERT ON CONFLICT（pipeline_store 里有这种写法）==='
with src as (select 3 as id, '{"app":"cte"}'::jsonb as payload)
insert into _g_json select id, payload from src
  on conflict (id) do update set payload = excluded.payload
  returning id;

\echo '=== 6. ILIKE ==='
select 'RuiLogPlatform' ilike '%platform%' as ilike_ok;

\echo '=== 7. 单语句多行同键（集中式 GaussDB 明确不支持，平台未使用，确认即可）==='
insert into _g_json values (9, '{"a":1}'), (9, '{"a":2}')
  on conflict (id) do update set payload = excluded.payload;

\echo '=== 8. 序列 ==='
create temp table _g_seq (id serial primary key, v text);
insert into _g_seq (v) values ('a'), ('b');
select max(id) as max_id from _g_seq;

\echo '=== 9. 事务 + advisory lock（并发写保护用）==='
begin;
select pg_advisory_xact_lock(42);
commit;

\echo '=== 自检结束：1-6、8、9 全部成功才可直接切换；第 4 项失败需改那 5 处 SQL ==='
