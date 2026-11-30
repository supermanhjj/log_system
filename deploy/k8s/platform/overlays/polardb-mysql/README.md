# PolarDB MySQL 5.7 云上形态

在 `overlays/managed` 基础上把关系库切到阿里云 PolarDB MySQL 5.7。

## 使用

1. 在 EDAS/配置中心或用 `kubectl -n ruilog-managed edit configmap ruilog-env` 替换：
   - `MYSQL_HOST`：PolarDB MySQL 内网地址
   - `MYSQL_PORT`：默认 3306
   - `MYSQL_USER` / `MYSQL_DB`
   - `MYSQL_SSLMODE`：`required` / `verify_ca` / `verify_identity`
2. Secret `ruilog-secret` 增加 `MYSQL_PASSWORD`（不要把明文写进 ConfigMap）。
3. 初始化库时用 `deploy/sql/ruilog-schema-mysql.sql`，不要用 `psql`。
4. 应用确认 `DB_DIALECT=mysql`，服务启动会用 `GET_LOCK` 幂等补 schema。

华为云 GaussDB 不要用本 overlay，改用 `DB_DIALECT=gaussdb` + `GAUSSDB_*`。
