# MQ Topic 初始化

本版 **`INGEST_STORAGE_MODE=kafka`**：采集器 → ingest-service → MQ 缓冲，
由 ingest-service 内置消费端回写云 ES（`AGG_ENGINE=ch` 且已部署 ClickHouse 时同步写 ClickHouse）。
MQ 是主链路必需组件，**部署前必须先创建 Topic**；否则接入网关第一次写入会失败。

## 阿里云 RocketMQ

- Topic：`ruilog-logs-raw`（RocketMQ 不允许点号，代码会把 `ruilog.logs.raw` 自动归一化成这个）
- 写队列 ≥ 4，读队列 ≥ 4
- 消费组：`ruilog-ingest`（集群消费、从最新位点开始）
- 死信 Topic：`ruilog-logs-dlq`
- 认证：
  - 实例**未开 ACL**：`ROCKETMQ_ACCESS_KEY/SECRET_KEY` 留空，客户端不签名；
  - 实例**开启 ACL**：填 AccessKey / SecretKey（STS 场景再加 `ROCKETMQ_SECURITY_TOKEN`），
    客户端自动按 ACL 1.0 规则签名。两种现场共用同一份清单，不需要换镜像。
- 5.3.1 及以下版本同时兼容 ACL 1.0；5.3.3 起只保留 ACL 2.0，部署前确认 Broker 版本。

## 华为云 ActiveMQ（可选，与 Kafka 二选一）

- 协议：STOMP 1.2，端口 `61613`（不是 OpenWire 61616）
- Destination：`/queue/ruilog.logs.raw`（默认 Queue，`ACTIVEMQ_DEST_TYPE=queue`）
- 持久化：`ACTIVEMQ_PERSISTENT=true`，broker 落 KahaDB 后才回执
- 消费语义：`ack=client`，ES 批量写成功后才 ACK；失败重投，`event_id` 作为 ES `_id` 保证幂等
- 前置条件：ActiveMQ Classic 默认自带 `stomp://0.0.0.0:61613`；Artemis 或只开放 61616 的现场，
  必须在 broker 配置里显式增加 STOMP acceptor，否则客户端连不上
- 认证：`ACTIVEMQ_USER/PASSWORD` 放 Secret，不要写进 ConfigMap

## 阿里云/华为云 Kafka（DMS / MQS）

- Topic：`ruilog.logs.raw`、`ruilog.logs.dlq`
- 分区 ≥ 3，副本 ≥ 2（单节点测试可 1）
- 消费组：`ruilog-ingest`
- 云上一般不允许自动建 Topic，必须在控制台先建
- 开了 SASL 时，`deploy.env` 里要填 `KAFKA_SECURITY_PROTOCOL`、`KAFKA_SASL_MECHANISM`、
  `KAFKA_SASL_PASSWORD`，SASL_SSL 还要把 CA 挂进容器（`KAFKA_SSL_CA_LOCATION`）

## 写入与消费开关

| 变量 | 取值 | 说明 |
|---|---|---|
| `INGEST_STORAGE_MODE` | `kafka`（默认） | 只写 MQ，由内置消费端回写 ES/CH |
| `MQ_CONSUMER_ENABLED` | `1` | 启用内置消费端；有 Flink 现场设为 `0` |
| `MQ_CONSUMER_START` | `latest` / `earliest` | 首次启动位点；生产用 latest，迁移历史数据用 earliest |
| `MQ_CONSUMER_GROUP` | `ruilog-ingest` | 消费组，需在 MQ 控制台授权 |

接入网关 `/health` 的 `mqConsumer` 段会返回 `consumed / written / failed / lastError / queues`，
验收时要求 `failed=0` 且计数持续增长。
