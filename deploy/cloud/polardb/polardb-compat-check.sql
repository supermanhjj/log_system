-- [仅 PG 兼容] 阿里云 PolarDB MySQL 5.7 不要执行本文件，改用 polardb-mysql-compat-check.sql
-- PolarDB（PostgreSQL 兼容版）SQL 兼容性自检
--
-- 目的：日志平台代码里有 41 处 ON CONFLICT、41 处 jsonb、23 处 RETURNING、
-- 17 处 ILIKE。换到云上 PolarDB 之前，先用这份脚本在目标实例上跑一遍，
-- 全部返回 expected 才算通过；任何一项失败，就说明该实例的兼容模式不对
-- （例如误连到 GaussDB/openGauss 或 PolarDB MySQL 版）。
--
-- 用法：
--   PGPASSWORD=<pwd> psql -h <polardb-host> -p 5432 -U <user> -d <db> -v ON_ERROR_STOP=1 -f polardb-compat-check.sql
--
-- 全部使用临时表，不写业务库、不留痕。

\echo '=== 1. 版本与实例类型 ==='
select version();
show server_version;
\echo '（期望：PostgreSQL 兼容，PolarDB for PostgreSQL 会显示 PolarDB 字样）'

\echo '=== 2. jsonb 读写与取值 ==='
create temp table _chk_json (id int primary key, payload jsonb);
insert into _chk_json values (1, '{"app":"ruilog","n":3}');
select payload->>'app' as app, (payload->>'n')::int as n from _chk_json where id = 1;
\echo '（期望：app=ruilog, n=3）'

\echo '=== 3. ON CONFLICT DO UPDATE（代码里 41 处依赖）==='
insert into _chk_json values (1, '{"app":"ruilog","n":4}')
  on conflict (id) do update set payload = excluded.payload;
select (payload->>'n')::int as n_after_upsert from _chk_json where id = 1;
\echo '（期望：n_after_upsert=4）'

\echo '=== 4. ON CONFLICT DO NOTHING ==='
insert into _chk_json values (1, '{"app":"x"}') on conflict (id) do nothing;
select count(*) as rows_still_one from _chk_json;
\echo '（期望：rows_still_one=1）'

\echo '=== 5. RETURNING（代码里 23 处依赖）==='
insert into _chk_json values (2, '{"app":"ret"}') returning id, payload->>'app' as app;
\echo '（期望：返回 id=2, app=ret）'

\echo '=== 6. ILIKE（代码里 17 处依赖）==='
select 'RuiLogPlatform' ilike '%platform%' as ilike_ok;
\echo '（期望：ilike_ok=t）'

\echo '=== 7. 事务与 advisory lock ==='
begin;
select pg_advisory_xact_lock(42);
select 1 as lock_ok;
commit;

\echo '=== 8. 序列与主键自增 ==='
create temp table _chk_seq (id serial primary key, v text);
insert into _chk_seq (v) values ('a'), ('b');
select max(id) as max_id from _chk_seq;
\echo '（期望：max_id=2）'

\echo '=== 自检结束：以上每项都符合期望，才允许切 PolarDB ==='
