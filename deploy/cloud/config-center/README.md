# 配置中心落地说明

配置中心不是「可选优化」，是这次整改的硬要求：应用要以**无状态**方式跑在云上，
环境差异（DB/Redis/ES/MQ 地址）必须由配置中心注入，不能烤进镜像或靠现场改 yml。

## 键值约定

| 配置中心键 | 对应环境变量 | 说明 |
|---|---|---|
| `ruilog.db.dialect` | `DB_DIALECT` | 阿里云 `mysql`；华为云 `gaussdb`（PG 兼容） |
| `ruilog.db.mysql.host` | `MYSQL_HOST` | PolarDB MySQL 5.7 内网地址 |
| `ruilog.db.mysql.port` | `MYSQL_PORT` | 默认 3306 |
| `ruilog.db.mysql.user` | `MYSQL_USER` | PolarDB MySQL 账号 |
| `ruilog.db.mysql.database` | `MYSQL_DB` | 业务库名 |
| `ruilog.db.mysql.sslmode` | `MYSQL_SSLMODE` | `required` / `verify_ca` / `verify_identity` |
| `ruilog.db.gaussdb.host` | `GAUSSDB_HOST` | GaussDB（PG 兼容模式）地址 |
| `ruilog.redis.host` | `REDIS_HOST` | 云 Redis 地址 |
| `ruilog.search.engine` | `SEARCH_ENGINE` | `elasticsearch` / `opensearch` |
| `ruilog.search.url` | `SEARCH_URL` | 云 ES / CSS 地址 |
| `ruilog.mq.type` | `MQ_TYPE` | `rocketmq` / `kafka` |
| `ruilog.mq.rocketmq.namesrv` | `ROCKETMQ_NAMESRV` | RocketMQ 接入点 |
| `ruilog.mq.rocketmq.topic` | `ROCKETMQ_TOPIC` | 默认 `ruilog-logs-raw`（RocketMQ 不允许点号） |
| `ruilog.mq.kafka.broker` | `KAFKA_BROKER` | DMS 接入点 |
| `ruilog.pipeline.storage_mode` | `INGEST_STORAGE_MODE` | `direct` / `kafka` / `dual` |
| `ruilog.pipeline.mq_consumer_enabled` | `MQ_CONSUMER_ENABLED` | 1 = 内置消费端回写 |
| `ruilog.pipeline.mq_consumer_start` | `MQ_CONSUMER_START` | `latest` / `earliest` |
| `ruilog.pipeline.agg_engine` | `AGG_ENGINE` | `os` / `ch` |

命名规则：配置中心键用点号分层，环境变量用大写下划线，二者一一对应，
由启动脚本在容器内 `export`。这样同一份代码在本地 compose、测试 K8s、云上
EDAS/ServiceStage 都能用，不用改代码。

## 密钥

数据库密码、Redis 密码、ES 账号、JWT_SECRET、镜像仓库密码**不进配置中心明文**，
放 KMS 托管的 Secret（K8s Secret 或云 Secret Manager），由部署参数引用。
现场对「创建 Secret 没权限」的反馈，整改方式是：
- 测试环境：交付 `scripts/03-pull-secret.sh`，用命名空间级权限创建；
- 生产环境：由平台管理员预先创建好 Secret，交付包里只写 Secret 名称。
