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
| 部署方式 | YAML 导入 | 用 `manifests/ruilog-managed.yaml` |
| 镜像仓库 | ACR 企业版 | `push-images.sh` 已推送多架构镜像 |
| imagePullSecrets | 平台预置/免密时可无 | 只有私有仓库且未预置时，才填实际 Secret 名；PULL_SECRET 留空则渲染时移除 |
| 单元规格 | 1C2G 起 | 8 个后端各 0.5C/384Mi 上限已写在清单里 |

## 二、环境变量（EDAS 应用配置里逐项填，或用配置中心引用）

```
DB_DIALECT=mysql
DB_FLAVOR=polardb-mysql
MYSQL_HOST / MYSQL_PORT=3306 / MYSQL_USER / MYSQL_DB / MYSQL_SSLMODE
REDIS_HOST / REDIS_PORT
SEARCH_ENGINE=elasticsearch
SEARCH_URL=https://<es-host>:9200
MQ_TYPE=rocketmq
ROCKETMQ_NAMESRV=<namesrv>:9876
INGEST_STORAGE_MODE=kafka
SOURCE_HEALTH_INTERVAL_SEC=300
MQ_CONSUMER_ENABLED=1
MQ_CONSUMER_GROUP=ruilog-ingest
ROCKETMQ_ACCESS_KEY=
ROCKETMQ_SECRET_KEY=
AGG_ENGINE=os
```

密钥类（`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`SEARCH_PASSWORD`、`JWT_SECRET`、开启 ACL 时的 `ROCKETMQ_SECRET_KEY`）
在 EDAS「应用配置 → 密钥管理」里引用 KMS，不写成明文环境变量。

## 三、需要人工确认的 3 件事

1. **网络**：应用所在 VPC 与 PolarDB MySQL、Redis、ES、RocketMQ 同 VPC 或已打通；
   集群外访问一律走私网，公网入口只留 SLB。
2. **SLB**：EDAS 应用挂 SLB 时，健康检查路径填 `/health`，端口 80 → 容器 80（web）。
3. **初始化顺序**：DBA 先执行 `init/polardb/polardb-mysql-compat-check.sql`，再执行 `init/sql/ruilog-schema-mysql.sql` 建表；随后 `02-apply-template.sh` 建索引模板，最后导入 yml。顺序反了应用启动会因为索引模板缺失走动态 mapping。

## 四、回滚

EDAS 支持按版本回滚：每次发布保留上一版镜像 tag，回滚只切 tag，不动数据层。
