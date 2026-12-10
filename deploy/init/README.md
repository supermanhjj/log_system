# 初始化材料（SQL 与 ES 模板）

本目录只交付 SQL，由 DBA 在数据库客户端执行；**不提供 `01-init-db.sh`，也不要求执行任何 shell 包装脚本**。

## 阿里云：PolarDB MySQL 5.7

按顺序执行：

1. `init/polardb/polardb-mysql-compat-check.sql`：兼容性自检，只读和临时表，不改业务表。
2. `init/sql/ruilog-schema-mysql.sql`：建业务表与索引，使用 `CREATE TABLE IF NOT EXISTS`。

## 华为云：GaussDB（PostgreSQL 兼容模式）

按顺序执行：

1. `init/gaussdb/gaussdb-compat-check.sql`：兼容性自检，重点验证 `ON CONFLICT`、`jsonb`、`RETURNING`、`ILIKE`。
2. `init/sql/ruilog-schema-pgcompat.sql`：建业务表与索引。

## 执行要求

- 先建库、建账号并授权，再由该账号连库执行 SQL。
- 自检 SQL 有报错时先停，不要继续建表。
- 建表 SQL 首次部署执行；升级按实际差异处理，不盲目重复全量执行。
- 密码由客户端交互输入，不写进 SQL 文件。
- 检索初始化使用 `init/search/elasticsearch/logs-template.json`，由 `scripts/02-apply-template.sh` 安装；只支持 Elasticsearch 7.x/8.x，不再提供 OpenSearch 模板或 ISM 策略。
