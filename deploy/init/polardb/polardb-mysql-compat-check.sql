-- PolarDB MySQL 5.7 兼容自检（只读 + 临时表，不改业务表）
SELECT VERSION() AS version;
SELECT @@sql_mode AS sql_mode;
SELECT @@character_set_database AS charset, @@collation_database AS collation;

-- JSON 函数与 JSON_CONTAINS（tenant_allow @> [...] 的替代）
SELECT JSON_VALID('["i6000","log-system"]') AS json_valid,
       JSON_CONTAINS('["i6000","log-system"]', '["i6000"]') AS json_contains_ok;

-- DATETIME(3) 毫秒精度
CREATE TEMPORARY TABLE _ruilog_compat_dt (id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                                          ts DATETIME(3) NOT NULL);
INSERT INTO _ruilog_compat_dt (ts) VALUES ('2026-11-27 10:00:00.123');
SELECT ts, MICROSECOND(ts) AS micros FROM _ruilog_compat_dt;
DROP TEMPORARY TABLE _ruilog_compat_dt;

-- GET_LOCK 用于 schema 并发初始化
SELECT GET_LOCK('ruilog_schema_mysql', 5) AS got_lock,
       RELEASE_LOCK('ruilog_schema_mysql') AS released;
