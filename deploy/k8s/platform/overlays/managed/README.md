# 云托管形态部署（apps-only）说明

本目录是**集群内不跑任何有状态组件**的部署形态，对应现场批注里
「数据库/缓存/ES/MQ 必须用云组件、日志不能落节点盘、不要 master 权限」的全部要求。

## 与 base 的差别

| 项目 | base（旧离线包） | overlays/managed（本形态） |
|---|---|---|
| 数据库 | 集群内 postgres StatefulSet + PVC | **阿里云 PolarDB MySQL 5.7**（外部地址 + SSL；华为云为 GaussDB PG 兼容模式） |
| 缓存 | 集群内 redis + PVC | 云 Redis（需兼容 4.0/5.0） |
| 日志存储 | 集群内 OpenSearch + 8Gi PVC | 云 ES / 华为云 CSS（外部地址） |
| 消息队列 | 集群内 Kafka + PVC | 阿里云 RocketMQ / 华为云 Kafka(DMS)，`MQ_TYPE` 切换 |
| 聚合 | 集群内 ClickHouse + 1.5Ti PVC | 不部署；`AGG_ENGINE=os` 回退到 ES 聚合；接云 Flink 后再切 `ch` |
| 持久化 | 5 个 PVC | **0 个 PVC**，Pod 全无状态 |
| 部署方式 | kubectl apply | 渲染后由 EDAS / ServiceStage / 云控制台导入 |

## 渲染

```sh
kubectl kustomize 默认有文件加载限制，base 里有跨目录引用的脚本/模板，
必须用支持 --load-restrictor 的 kustomize：

kustomize build --load-restrictor LoadRestrictionsNone overlays/managed > rendered/ruilog-managed.yaml
```

交付给现场时**直接给 `rendered/ruilog-managed.yaml`**，现场不需要装 kustomize。

## 换云平台时要改的只有 5 处

1. `images`：换成云镜像仓库地址 + tag（如 `registry.cn-hangzhou.aliyuncs.com/xxx/ruilog-backend:0.9.0`）。
2. `DB_DIALECT=mysql` + `MYSQL_HOST/PORT/USER/DB/SSLMODE`：PolarDB MySQL 5.7 内网地址，`MYSQL_SSLMODE` 用 required/verify_ca/verify_identity；密码走 Secret 的 `MYSQL_PASSWORD`。华为云 GaussDB 则用 `DB_DIALECT=gaussdb` + `GAUSSDB_*`。
   > 本地 Docker Desktop 仍用 `POLARDB_HOST=host.docker.internal` 指向 PG 替身，不要设 `DB_DIALECT=mysql`；云上 EDAS/配置中心覆盖为 MySQL。
3. `REDIS_HOST/PORT`：云 Redis 实例地址；密码走 Secret，不写进 ConfigMap。
4. `SEARCH_ENGINE` + `SEARCH_URL`：
   - 阿里云 ES / 自建 ES 7 → `elasticsearch`（PPL 走 `app/ppl_es.py` 转 DSL）
   - 华为云 CSS / OpenSearch → `opensearch`（原生 `/_plugins/_ppl`）
5. `MQ_TYPE` + 地址：
   - 阿里云 RocketMQ → `rocketmq` + `ROCKETMQ_NAMESRV`
   - 华为云 Kafka(DMS) → `kafka` + `KAFKA_BROKER`

> **RocketMQ 云上也要部署，不能只留配置位**：在阿里云 RocketMQ 控制台创建实例（与应用同 VPC），
> 建 Topic `ruilog-logs-raw`（4 读 4 写）、消费组 `ruilog-ingest`，把实例内网 NameServer 地址填到
> `ROCKETMQ_NAMESRV`。应用侧固定 `MQ_TYPE=rocketmq`、`INGEST_STORAGE_MODE=kafka`、
> `MQ_CONSUMER_ENABLED=1`，由内置消费端把消息回写 ES/CH。不要填 `host.docker.internal` 或公网地址。
>
> 如果现场要求 RocketMQ 也部署在 K8s 内，使用 `overlays/cloud/rocketmq.yaml`（已随 cloud overlay
> 渲染），并把 `ROCKETMQ_NAMESRV` 改为 `rocketmq-namesrv:9876`；该清单是单 Broker 验收形态，
> 生产建议用云托管 RocketMQ 多副本。

## 已知的引擎差异（已在代码里处理）

| 能力 | OpenSearch | Elasticsearch 7 | 处理方式 |
|---|---|---|---|
| PPL 查询 | `/_plugins/_ppl` | 无插件 | `SEARCH_ENGINE=elasticsearch` 时用 `ppl_es.py` 转 DSL |
| 生命周期 | ISM 策略 | ILM 策略 | `system-service/storage.py` 按引擎分支 |
| 索引模板 | `flat_object` 映射 | 需 `flattened` | `deploy/shared/elasticsearch/index-templates/logs-template.json` |
| 默认模板冲突 | 无 | ES 自带 `logs`(data_stream) 抢 `logs-*-*` | 自建模板 priority=205 覆盖 |

## 本地验证（Docker Desktop）

```sh
# 1. 集群外起云组件替身
docker compose -f deploy/local-managed/docker-compose.infra.yml --profile rocketmq up -d

# 2. 起应用层
kustomize build --load-restrictor LoadRestrictionsNone overlays/managed | kubectl apply -f -

# 3. 建 MQ topic（RocketMQ 不允许 '.'，话题名用 ruilog-logs-raw）
docker exec ruilog-rmqnamesrv sh -c 'cd /home/rocketmq/rocketmq-5.3.1/bin && ./mqadmin updateTopic -n 127.0.0.1:9876 -c DefaultCluster -t ruilog-logs-raw -r 4 -w 4'
```

验证通过项（2026-11-26）：9 个 Pod Running、0 PVC、0 StatefulSet；
admin 登录成功（外部 PG + 外部 Redis）；采集上报 1 条 → 写入外部 ES7；
`/pql` 走 ES 分支返回 `engine: elasticsearch` 且命中该条日志。

RocketMQ 闭环追加验证（2026-11-27，本地 MySQL 栈）：
`MQ_TYPE=rocketmq`、`INGEST_STORAGE_MODE=kafka`、`MQ_CONSUMER_ENABLED=1` 启动后，
`POST /ingest/collector` 返回 `written.kafka=1`，内置消费端 `consumed/written` 同步增长，
同一 `event_id` 在 ES 可检索到；拓扑显示 `RocketMQ（正常） → 内置消费端（正常） → Elasticsearch`。
