# 华为云 ServiceStage / CCE 交付速查（V1.2）

本文件是 **ConfigMap/Secret 回退方式** 的速查。华为云测试环境若使用 Nacos，请按 `docs/瑞行·日志_华为云CCE_Nacos部署手册_V1.4.docx` 执行；两套配置源不要混用。

完整步骤见 `docs/瑞行·日志_华为云ServiceStage部署手册_V1.3.docx`，本文件只列现场最容易填错的参数。

## 一、云资源对应关系

| 能力 | 华为云组件 | 必填配置 |
|---|---|---|
| 数据库 | GaussDB（**建库必须选 PG 兼容模式**） | `DB_DIALECT=gaussdb`、`DB_FLAVOR=gaussdb`、`GAUSSDB_HOST/PORT/USER/DB/SSLMODE` |
| 缓存 | DCS Redis 5.0 | `REDIS_HOST/PORT`，密码走 Secret |
| 日志存储 | CSS（Elasticsearch 7.10.2 或 8.x 引擎） | `SEARCH_URL`、`SEARCH_USER`、`SEARCH_INSECURE` |
| 消息队列 | DMS Kafka / MQS，或 ActiveMQ | `MQ_TYPE=kafka` 或 `MQ_TYPE=activemq` |
| 负载均衡 | ELB | 80 → web 80，健康检查 `/health` |

CSS 创建时只选 **Elasticsearch 引擎**（7.10.2 或 8.x 均可）。本版已彻底移除 OpenSearch，
`SEARCH_ENGINE` 固定为 `elasticsearch`，后端按集群版本自动适配 7/8 的查询与写入协议。

## 二、MQ 二选一

### Kafka / MQS

```properties
MQ_TYPE=kafka
INGEST_STORAGE_MODE=kafka
SOURCE_HEALTH_INTERVAL_SEC=300
MQ_CONSUMER_ENABLED=1
KAFKA_BROKER=<broker>:9092
KAFKA_SECURITY_PROTOCOL=SASL_SSL
KAFKA_SASL_MECHANISM=SCRAM-SHA-512
KAFKA_SSL_CA_LOCATION=/etc/ssl/mqs-ca.pem
KAFKA_SASL_PASSWORD=<secret>
```

Topic 必须提前建：`ruilog.logs.raw`、`ruilog.logs.dlq`，分区 ≥ 3。

### ActiveMQ

```properties
MQ_TYPE=activemq
INGEST_STORAGE_MODE=kafka
SOURCE_HEALTH_INTERVAL_SEC=300
MQ_CONSUMER_ENABLED=1
ACTIVEMQ_HOST=<broker内网地址>
ACTIVEMQ_PORT=61613
ACTIVEMQ_USER=admin
ACTIVEMQ_PASSWORD=<secret>
ACTIVEMQ_QUEUE=ruilog.logs.raw
ACTIVEMQ_DEST_TYPE=queue
ACTIVEMQ_SSL=0
```

前置条件：broker 必须开放 **STOMP 1.2 的 61613**。ActiveMQ Classic 默认带
`stomp://0.0.0.0:61613`；Artemis 或只开了 OpenWire 61616 的现场，要在 broker 侧显式增加
STOMP acceptor，否则客户端连不上。ActiveMQ 走持久化 Queue + `ack=client`，ES 写成功后才 ACK。

## 三、检索参数

```properties
SEARCH_ENGINE=elasticsearch
SEARCH_URL=https://<css内网地址>:9200
SEARCH_USER=admin
SEARCH_PASSWORD=<secret>
SEARCH_INSECURE=true      # 自签证书/内网 HTTP 才置 true；有可信 CA 时留空
```

索引模板与 ILM 初始化：

```sh
SEARCH_URL=... SEARCH_USER=... SEARCH_PASSWORD=... SEARCH_INSECURE=true \
  sh scripts/02-apply-template.sh
```

脚本会建 `logs-daily-template`（priority 205）和 `ruilog-detail-retention`（默认 90 天）。
保留期在“存储配置”页修改后会重写 ILM 策略并绑定存量索引，过期是整索引删除。

## 四、ClickHouse / Flink 可选

- `AGG_ENGINE=os`、`CLICKHOUSE_*` 留空：拓扑显示灰色 `ClickHouse（未部署）`，与 Flink 一样置顶；
- 存储配置页的“聚合保留期”在 CH 未接入时置灰、不可保存；
- `FLINK_JOBMANAGER` 留空：拓扑显示灰色 `Flink（未部署）`，由内置消费端回写 ES；
- 接云 Flink 时必须 `MQ_CONSUMER_ENABLED=0`，否则内置消费端和 Flink 双消费、重复写。

## 五、与阿里云的差异

1. 数据库：PolarDB MySQL 5.7 → GaussDB PG 兼容模式，先跑 `init/gaussdb/gaussdb-compat-check.sql`，再跑 `init/sql/ruilog-schema-pgcompat.sql`。
2. 检索：两端都用 Elasticsearch，仅版本可能不同（7.10.2 / 8.x），连接参数不变。
3. MQ：RocketMQ → Kafka 或 ActiveMQ，`MQ_TYPE` 切换，topic/queue 名统一 `ruilog.logs.raw`。
4. 保留策略：两端都走 ILM，不再有 ISM。

## 六、初始化顺序

渲染清单（`scripts/00-render-platform.sh`）→ 建库建表 → 索引模板与 ILM（`scripts/02-apply-template.sh`）
→ 建 Kafka Topic / ActiveMQ Queue → 导入镜像与清单 → 登录验证。
