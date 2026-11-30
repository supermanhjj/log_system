# EDAS 部署参数（阿里云）

对应批注「kubectl apply 拉起服务不可用」：测试/生产都由 EDAS 承接部署，交付物是
**参数模板 + 已渲染 yml**，现场在控制台点选即可，不需要 master 权限、不需要 kubectl。

## 零、检索与聚合分工（ES + ClickHouse）

检索和聚合是两条链路，不要挤在一个库里：

| 用途 | 组件 | 说明 |
|---|---|---|
| 明细检索 / 上下文 / 关键词 | ES 7.10.2 | 存全量明细，`SEARCH_ENGINE=elasticsearch` |
| 聚合统计 / 看板 / 趋势 | ClickHouse | 存同一份明细的窄表，`AGG_ENGINE=ch` |
| 写入 | ingest-service 双写 | ES 一条、CH 一条，`written` 里分别回报，一边失败不影响另一边 |

ClickHouse 侧需要的配置：`CLICKHOUSE_HOST/PORT/DB/USER`，密码走 Secret 的 `CLICKHOUSE_PASSWORD`，
建表脚本 `deploy/shared/clickhouse/init/01-schema.sql`（建 `ruilog.logs` 与分钟物化视图）。
CST 时区：CH 里 `ts` 存 `DateTime64(3, 'Asia/Shanghai')`，跨时区查询不做换算。

> 阿里云可直接用云数据库 ClickHouse（按量/包年），无需自建；规格按写入量估：
> 单日 1 亿条、保留 30 天，选择 8C32G × 2 副本起步，磁盘用 ESSD。


## 一、基础参数

| 参数 | 取值 | 说明 |
|---|---|---|
| 集群类型 | 容器服务 K8s（ACK） | EDAS 也支持导入自有 K8s 集群 |
| 命名空间 | `ruilog-managed` | 与渲染清单一致 |
| 应用名 | `ruilog-platform` | 一个应用含 8 个服务 + web |
| 部署方式 | YAML 导入 | 用 `manifests/ruilog-managed-mysql.yaml`（PolarDB MySQL 5.7） |
| 镜像仓库 | ACR 企业版 | `push-images.sh` 已推送多架构镜像 |
| imagePullSecrets | `ruilog-registry` | 由 `scripts/03-pull-secret.sh` 或管理员创建 |
| 单元规格 | 1C2G 起 | 8 个后端各 0.5C/384Mi 上限已写在清单里 |

## 二、环境变量（EDAS 应用配置里逐项填，或用配置中心引用）

```
DB_DIALECT=mysql
MYSQL_HOST / MYSQL_PORT / MYSQL_USER / MYSQL_DB / MYSQL_SSLMODE
REDIS_HOST / REDIS_PORT
SEARCH_ENGINE=elasticsearch
SEARCH_URL=https://<es-host>:9200
MQ_TYPE=rocketmq
ROCKETMQ_NAMESRV=<namesrv>:9876
ROCKETMQ_TOPIC=ruilog-logs-raw
INGEST_STORAGE_MODE=kafka
MQ_CONSUMER_ENABLED=1
MQ_CONSUMER_START=latest
AGG_ENGINE=os
```

密钥类（`MYSQL_PASSWORD`（PolarDB MySQL 5.7）、`REDIS_PASSWORD`、`OPENSEARCH_PASSWORD`、`JWT_SECRET`）
在 EDAS「应用配置 → 密钥管理」里引用 KMS，不写成明文环境变量。

## 二·一、云上 RocketMQ 实例（必须实际创建，不能只填配置位）

1. 在**与应用同一 VPC** 的阿里云 RocketMQ 控制台创建 5.x 实例，记录内网 NameServer 地址
   （填成 `host:9876`，不要带 `http://`；代码按 host:port 解析）；不要使用公网地址。
2. 创建 Topic `ruilog-logs-raw`（4 读 / 4 写），消费组 `ruilog-ingest`；不要用点号 Topic。
3. 在 RocketMQ 实例白名单/安全组放行 EDAS 应用 Pod 网段到 9876，以及 Broker 的 10909/10911。
4. 应用环境固定：
   `MQ_TYPE=rocketmq`、`INGEST_STORAGE_MODE=kafka`、`MQ_CONSUMER_ENABLED=1`、
   `ROCKETMQ_NAMESRV=<内网地址>:9876`、`ROCKETMQ_TOPIC=ruilog-logs-raw`。
5. 验收：`POST /ingest/collector` 返回 `written.kafka>=1`；`GET ingest-service /health`
   的 `mqConsumer` 显示 `consumed/written` 增长；ES 能按 `event_id` 查到同一条日志；
   自监测拓扑出现 `RocketMQ（正常）→ 内置消费端（正常）→ Elasticsearch`。

> 如果客户要求 MQ 也部署在 K8s 内（不走云托管实例），使用
> `deploy/k8s/platform/overlays/cloud/kustomization.yaml` 已包含的
> `rocketmq.yaml`（NameServer + 单 Broker + 50Gi PVC），把 `ROCKETMQ_NAMESRV`
> 改成 `rocketmq-namesrv:9876` 即可；生产多副本仍应使用云托管 RocketMQ。

## 三、需要人工确认的 3 件事

1. **网络**：应用所在 VPC 与 PolarDB、Redis、ES、RocketMQ 同 VPC 或已打通；
   集群外访问一律走私网，公网入口只留 SLB。
2. **SLB**：保留容器化 nginx 作为统一入口，`web` Service 在云上 overlay 已改为
   `NodePort 30080`。SLB 后端服务器组指向「K8s 节点 IP:30080」，监听 80/443，
   健康检查路径填 `/health`。
   - 推荐用 HTTP/HTTPS 监听，SLB 只做四层转发到 web，不在 SLB 上拆 `/api/*`；
     `/api/<svc>` 的前缀剥离仍由 nginx 负责，避免 `/api/pipelines` 这类特殊路径被拆错。
   - 如果用 TCP 监听，同样转发到 `节点IP:30080`，但健康检查只能用 TCP 端口探测。
   - 节点安全组需放行 SLB 后端到节点 `30080` 的入方向；公网只暴露 SLB 的 80/443。
3. **初始化顺序**：先 `01-init-db.sh` 建表（MySQL 5.7 必须用 `deploy/sql/ruilog-schema-mysql.sql`），
   再 `02-apply-template.sh` 建索引模板，最后导入 yml；顺序反了应用启动会因为索引模板缺失走动态 mapping。
   PolarDB MySQL 5.7 连接串示例：
   ```sh
   DB_DIALECT=mysql MYSQL_HOST=<内网地址> MYSQL_PORT=3306 \
   MYSQL_USER=ruilog MYSQL_DB=ruilog MYSQL_PASSWORD=<Secret> \
   MYSQL_SSLMODE=required \
   sh scripts/01-init-db.sh
   ```
   不建议用 `psql` 连接 PolarDB MySQL；`mysql` 客户端需支持 `--ssl-mode`。

## 四、回滚

EDAS 支持按版本回滚：每次发布保留上一版镜像 tag，回滚只切 tag，不动数据层。
