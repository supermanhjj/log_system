# ServiceStage 部署参数（华为云）

与 EDAS 一一对应，差别在平台细节。现场反馈「华为云不给 master、建 Secret 没权限」
在这套参数下都不再是阻塞项：部署走 ServiceStage 控制台，Secret 由平台管理员预置。

## 一、基础参数

| 参数 | 取值 | 说明 |
|---|---|---|
| 集群 | CCE 集群 | 普通开发者角色即可 |
| 命名空间 | `ruilog-managed` | 与渲染清单一致 |
| 工作负载 | 无状态（Deployment） | 0 PVC，全部无状态 |
| 导入方式 | YAML 导入 | `manifests/ruilog-managed.yaml` |
| 镜像仓库 | SWR | `push-images.sh` 推 SWR，节点只 pull |
| 拉取凭证 | `ruilog-registry` | 由管理员在 SWR/CCE 侧预置 |

## 二、华为云组件映射

| 平台组件 | 现场选型 | 配置 |
|---|---|---|
| 数据库 | GaussDB（**建库必须选 PG 兼容模式**） | `DB_FLAVOR=gaussdb`、`GAUSSDB_HOST/PORT/USER/DB/SSLMODE` |
| 缓存 | DCS Redis 5.0 | `REDIS_HOST/PORT`，密码走 Secret |
| 日志存储 | CSS（云搜索服务，**创建时选 Elasticsearch 7.10.2 引擎**） | `SEARCH_ENGINE=elasticsearch`、`SEARCH_URL` |
| 消息队列 | DMS Kafka / MQS（Kafka 协议） | `MQ_TYPE=kafka`、`KAFKA_BROKER` + SASL 认证参数 |
| 对象存储 | OBS | 归档桶，后续接冷数据归档用 |
| 负载均衡 | ELB | 后端指向「K8s 节点 IP:30080」，监听 80/443，健康检查 `/health` |

> 注意：CSS 同时提供 Elasticsearch（7.6.2/7.10.2）和 OpenSearch（1.3.6/2.x/3.x）两种引擎，
> 创建集群时**选 Elasticsearch 7.10.2**，就能和阿里云用同一套检索配置（`SEARCH_ENGINE=elasticsearch`）。
> 只有现场只给 OpenSearch 时才切 `opensearch`：PPL 走原生 `/_plugins/_ppl`，索引模板改用
> `deploy/shared/opensearch/index-templates/`，生命周期走 ISM。

## 二点六、检索与聚合分工（ES + ClickHouse）

检索和聚合是两条链路，不要挤在一个库里：

| 用途 | 组件 | 说明 |
|---|---|---|
| 明细检索 / 上下文 / 关键词 | ES 7.10.2 | 存全量明细，`SEARCH_ENGINE=elasticsearch` |
| 聚合统计 / 看板 / 趋势 | ClickHouse | 存同一份明细的窄表，`AGG_ENGINE=ch` |
| 写入 | ingest-service 双写 | ES 一条、CH 一条，`written` 里分别回报，一边失败不影响另一边 |

ClickHouse 侧需要的配置：`CLICKHOUSE_HOST/PORT/DB/USER`，密码走 Secret 的 `CLICKHOUSE_PASSWORD`，
建表脚本 `deploy/shared/clickhouse/init/01-schema.sql`（建 `ruilog.logs` 与分钟物化视图）。
CST 时区：CH 里 `ts` 存 `DateTime64(3, 'Asia/Shanghai')`，跨时区查询不做换算。

> 华为云没有托管 ClickHouse：要么在 ECS 上自建单机/主备（推荐 3 节点起步，配 Prometheus 监控），
> 要么在 CCE 里跑官方 `clickhouse/clickhouse-server` 镜像。现场若明确不允许自建额外数据库，
> 把 `AGG_ENGINE` 切回 `os`，聚合回落到 ES 的 `date_histogram`/`composite`，功能不缺失，
> 但大时间跨度看板会比 CH 慢一个量级。

## 二点五、MQS（Kafka 协议）认证参数

现场给的 MQS/DMS Kafka 一般开了 SASL，必须补这组变量，否则连不上：

| 环境变量 | 典型取值 | 说明 |
|---|---|---|
| `KAFKA_SECURITY_PROTOCOL` | `SASL_SSL` 或 `SASL_PLAINTEXT` | 云上默认 SASL_SSL |
| `KAFKA_SASL_MECHANISM` | `SCRAM-SHA-512` 或 `PLAIN` | 与实例控制台一致 |
| `KAFKA_SASL_USERNAME` | 实例里创建的用户 | 放配置中心/Secret |
| `KAFKA_SASL_PASSWORD` | — | 只放 Secret |
| `KAFKA_SSL_CA_LOCATION` | `/etc/ssl/mqs-ca.pem` | SASL_SSL 时需要，挂 ConfigMap/Secret |
| `KAFKA_SSL_ENDPOINT_IDENTIFICATION_ALGORITHM` | 空（默认不校验域名）或 `https` | 有正式 CA 再开 |

Topic 必须提前在控制台建：`ruilog.logs.raw`、`ruilog.logs.dlq`，分区 ≥ 3。
云上一般不允许自动建 Topic，代码里也不会自动创建。

## 三、与阿里云的差异清单

1. 数据库：阿里云是 PolarDB MySQL 5.7（`DB_DIALECT=mysql` + `MYSQL_*`）；华为云是 GaussDB（`DB_DIALECT=gaussdb`，建库必须 PG 兼容模式），先跑 `deploy/cloud/gaussdb/gaussdb-compat-check.sql`。两套 schema 不能混用：MySQL 用 `deploy/sql/ruilog-schema-mysql.sql`，GaussDB 用 `deploy/sql/ruilog-schema-pgcompat.sql`。
2. 检索引擎：两端统一 Elasticsearch 7.10.2（CSS 创建集群时选 ES 引擎），`SEARCH_ENGINE=elasticsearch` 不变。
   若现场 CSS 只给 OpenSearch 引擎，再切 `SEARCH_ENGINE=opensearch`（代码保留双引擎，无需改镜像）。
3. MQ：RocketMQ → DMS Kafka/MQS，`MQ_TYPE=kafka` + SASL 参数；topic 名保留 `ruilog.logs.raw`（Kafka 允许点号）。
4. 保留策略：ES 的 ILM → OpenSearch 的 ISM，代码按引擎自动选择，无需改配置。
5. 对象存储：OSS → OBS，SDK 侧 endpoint/ak/sk 三件套替换（见对象存储接入说明）。

## 四、初始化顺序

与 EDAS 相同：建库建表 → 建索引模板（CSS 用 `init/search/opensearch`）→ 建 topic → 导入 yml。
