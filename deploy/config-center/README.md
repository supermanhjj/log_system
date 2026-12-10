# 配置中心落地说明（EDAS / ServiceStage / CSE）

> 本文适用于 ConfigMap + Secret 方式。华为云 CCE/阿里云 ACK 的 Nacos 方式不使用 ACM/CSE，组件密码统一放 `nacos/ruilog-application-huawei.yaml` 或 `nacos/ruilog-application-aliyun.yaml` 的 `common`，两套不要混用。

配置中心不是「可选优化」，是这次整改的硬要求：应用要以**无状态**方式跑在云上，
环境差异（DB/Redis/ES/MQ 地址）必须由配置中心注入，不能烤进镜像或靠现场改 yml。

## 键值约定

| 配置中心键 | 对应环境变量 | 说明 |
|---|---|---|
| `ruilog.db.dialect` | `DB_DIALECT` | 阿里云 `mysql`；华为云 `gaussdb` |
| `ruilog.mysql.host` | `MYSQL_HOST` | 阿里云 PolarDB MySQL 5.7 内网地址 |
| `ruilog.mysql.port` | `MYSQL_PORT` | 默认 3306 |
| `ruilog.mysql.sslmode` | `MYSQL_SSLMODE` | `required` / `verify-ca` |
| `ruilog.gaussdb.host` | `GAUSSDB_HOST` | 华为云 GaussDB 内网地址 |
| `ruilog.gaussdb.port` | `GAUSSDB_PORT` | 默认 8000 |
| `ruilog.gaussdb.sslmode` | `GAUSSDB_SSLMODE` | 云上 `require` / `verify-full` |
| `ruilog.redis.host` | `REDIS_HOST` | 云 Redis 地址 |
| `ruilog.search.engine` | `SEARCH_ENGINE` | `elasticsearch`（仅 ES7/8） |
| `ruilog.search.url` | `SEARCH_URL` | 云 ES / CSS 地址 |
| `ruilog.mq.type` | `MQ_TYPE` | `rocketmq`（阿里云）/ `kafka` 或 `activemq`（华为云） |
| `ruilog.mq.rocketmq.namesrv` | `ROCKETMQ_NAMESRV` | RocketMQ 接入点 |
| `ruilog.mq.kafka.broker` | `KAFKA_BROKER` | DMS 接入点 |
| `ruilog.pipeline.storage_mode` | `INGEST_STORAGE_MODE` | `kafka`（默认）/ `dual` / `direct` |
| `ruilog.pipeline.agg_engine` | `AGG_ENGINE` | `os` / `ch` |
| `ruilog.pipeline.source_health_interval` | `SOURCE_HEALTH_INTERVAL_SEC` | 数据源状态巡检间隔（秒），默认 `300` |

命名规则：配置中心键用点号分层，环境变量用大写下划线，二者一一对应，
由启动脚本在容器内 `export`。这样同一份代码在本地 compose、测试 K8s、云上
EDAS/ServiceStage 都能用，不用改代码。

## 密钥

ConfigMap/Secret 方式下，数据库密码、Redis 密码、ES 账号、JWT_SECRET、镜像仓库密码**不进 ACM/CSE 明文**，放 KMS 托管的 Secret（K8s Secret 或云 Secret Manager），由部署参数引用。Nacos 方式按 Nacos 模板将组件密码放 `common`；启动 YAML 只保留 Nacos 连接账号。
现场对「创建 Secret 没权限」的反馈，整改方式是：
- 镜像拉取凭证通常由平台随 ACK/ACR、CCE/SWR 一起预置或免密打通，不需要业务侧维护；
- 只有私有仓库且平台未预置时，才用 `scripts/03-pull-secret.sh` 或管理员补建，并在 `deploy.env` 填 `PULL_SECRET` 实际名字；
- `PULL_SECRET` 留空时，渲染脚本会移除 `imagePullSecrets`，避免引用不存在的 Secret。
