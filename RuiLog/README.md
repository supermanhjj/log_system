# 瑞行·日志（RuiLog）Java 版

瑞行·日志（RuiLog）是一套面向企业的**日志采集、存储、检索、分析与告警平台**。采集端接入容器、主机和应用日志，平台提供 PPL 日志检索、仪表盘、告警中心、数据接入管理与智能检索（自然语言转 PPL），并按租户隔离日志空间与配额。

本工程为 Java 版后端（Spring Boot 3.2 / JDK 17）及部署物料；前端为同仓库的 Vue3 工程（`../frontend`），两者分开构建、合并部署。当前版本 **0.2.3**。

## 产品能力

| 模块 | 说明 |
|---|---|
| 运行总览 | 平台/租户维度的指标卡、趋势图与最近告警 |
| 日志检索 | PPL 单框检索（管道式语法）、直方图、日志详情与上下文、保存视图、告警关联回填 |
| 仪表盘 | 看板列表与拖拽式编辑器，配置存关系库，图表按维度对 Elasticsearch 实时聚合 |
| 告警中心 | 告警模板与规则 CRUD、启停、事件实时判定、维护与关闭流转、通知 |
| 数据接入 | 数据源管理、采集器与主机 Agent 管理、解析管线、接入凭证与安全审计 |
| 智能管理 | 模型接入（商用 API / 本地 OpenAI 兼容服务）、PPL 语法规则库、NL→PPL 生成与校验 |
| 平台管理 | 租户、用户/角色/权限矩阵、系统参数、审计日志、日志空间（索引、文档数、配额、保留期、清理） |

多租户：日志归属由采集端上下文（K8s namespace/label、主机 tag、应用令牌）裁决，判不出归属直接拒收；查询侧按 JWT 强制解析租户，前端传值只作意图。

## 整体架构

```
  浏览器
    │
    ▼
 ruilog-web（nginx + Vue3 静态资源）
    │  /api/<服务>/... 反向代理（运行时解析集群 DNS）
    ▼
 ┌──────────── ruilog-backend（同一镜像，SERVICE_NAME 选择启动项）────────────┐
 │ auth · system · ingest（含内置消费端）· search · dashboard · alarm · ai · agent │
 └──────────────────────────────────────────────────────────────────────────┘
      │                │                     │                  │
      ▼                ▼                     ▼                  ▼
    关系库          Elasticsearch          Redis            消息队列
 GaussDB /         7.x / 8.x            （心跳缓存）        Kafka / RocketMQ / ActiveMQ
 PolarDB MySQL/    （logs-<tenant>）                      （不可用时 ingest 降级直写 ES）
 PolarDB PG / PG
        ▲
        │ CONFIG_SOURCE=nacos 时启动期拉取 ruilog-application
     Nacos 配置中心

采集侧：Fluent Bit DaemonSet / 主机 Agent / 应用 API Key → POST /ingest/collector
        → 归一 + 解析管线 + 租户裁决 → MQ → 内置消费端 → Elasticsearch
        （AGG_ENGINE=ch 时聚合走 ClickHouse，默认走 ES 聚合）
```

## 服务清单

8 个业务服务 + 1 个公共库。所有服务 jar 打在同一个后端镜像里（`/app/services/ruilog-<服务>.jar`），K8s 中按 `SERVICE_NAME` 启动为 8 个 Deployment，统一监听 **8000** 端口。

| 模块 | SERVICE_NAME | 职责 |
|---|---|---|
| `ruilog-auth-service` | auth-service | 登录、JWT 签发与校验、当前用户 |
| `ruilog-system-service` | system-service | 用户、角色与权限矩阵、租户、系统参数、审计日志、日志空间（索引/配额/保留/清理）、平台自监测 |
| `ruilog-ingest-service` | ingest-service | 日志接入 `/ingest/collector`、数据源台账、解析管线、主机台账、安全审计、内置 MQ 消费端 |
| `ruilog-search-service` | search-service | PPL 检索、直方图、上下文、保存视图、检索指标 |
| `ruilog-dashboard-service` | dashboard-service | 运行总览、看板 CRUD、图表按维度实时聚合 |
| `ruilog-alarm-service` | alarm-service | 告警模板与规则、事件判定与状态流转、通知 |
| `ruilog-ai-service` | ai-service | 模型接入、PPL 规则库、能力注册表、NL→PPL |
| `ruilog-agent-service` | agent-service | 采集端注册与心跳、配置与指令下发、升级任务、凭证台账、接入包生成 |
| `ruilog-common` | — | 配置加载（Nacos/环境变量）、数据源与方言适配、JWT/口令、统一异常、JSON 日志、健康检查 |

健康探针：`/health` 固定 200 用作 liveness；`/health/ready` 在数据库初始化或 ES 未就绪时返回 503，用作 readiness。

## 技术栈

| 项 | 选型 |
|---|---|
| 运行时 | JDK 17（Temurin JRE 17） |
| 框架 | Spring Boot 3.2.5（Web / Validation / Actuator） |
| 持久层 | MyBatis-Plus + 公共库内的 JDBC 方言适配层（`RuiLogJdbcTemplate`） |
| 数据库 | GaussDB（gsjdbc4，端口 8000）、PolarDB MySQL 5.7/8.0、PolarDB PostgreSQL 版、原生 PostgreSQL |
| 检索 | Elasticsearch 7.x / 8.x（平台自带 HTTP 客户端） |
| 缓存 | Redis |
| 消息 | Kafka / RocketMQ / ActiveMQ（`MQ_TYPE` 切换） |
| 配置中心 | Nacos（启动时加载，不做热更新） |
| 前端 | Vue 3 + Element Plus + ECharts（`../frontend`） |
| 构建 | Maven 3.9（容器内 `maven:3.9-eclipse-temurin-17`，阿里云仓库） |
| 镜像 | 后端 `eclipse-temurin:17-jre`，前端 `nginx:1.27-alpine` |

## 数据库适配

同一个镜像适配多种关系库，靠两个环境变量切换驱动与 SQL 方言。**这两个变量必须配在启动清单的 ConfigMap 环境变量里**：驱动在 JVM 启动前加载，放进 Nacos 来不及。

| `DB_FLAVOR` / `DB_DIALECT` | 使用的驱动 | 说明 |
|---|---|---|
| `gaussdb` / `gaussdb` | gsjdbc4 | 华为云 GaussDB 直连，无认证代理 |
| `polardb` / `postgres` | pgjdbc | PolarDB PostgreSQL 版、原生 PostgreSQL |
| `polardb` / `mysql` | mysql-connector-j | PolarDB MySQL 5.7/8.0 |

- 业务 SQL 统一按 PostgreSQL 语法编写；`DB_DIALECT=mysql` 时执行前自动改写（`::jsonb`、`ILIKE`、`JSON_CONTAINS`、`ON DUPLICATE KEY UPDATE`、`RETURNING` 两步法等），首次启动时用 `GET_LOCK` 串行建表（32 张表，脚本在 `ruilog-common/src/main/resources/db/ruilog_schema_mysql.sql`）。
- GaussDB 上平台不假设内核支持 `ON CONFLICT`、`RETURNING`、`jsonb`、`CREATE INDEX IF NOT EXISTS`：启动时在同一物理连接上用临时表逐项探测，按结果选择执行路径（`GAUSSDB_UPSERT_MODE` / `RETURNING_MODE` / `JSON_MODE` / `INDEX_MODE`，默认 `auto`）。
- Schema：`GAUSSDB_SCHEMA` / `DB_SCHEMA` / `POLARDB_SCHEMA` 任一配置即写入连接 URL，启动时校验 `current_schema()` 一致，不一致直接启动失败。
- 驱动按方言外挂在镜像 `/app/ext/{gaussdb,postgres,mysql}`，入口脚本启动日志会打印 `[ruilog] service=… flavor=… dialect=… driver=… jar=…`。
- 建表脚本：交付包 `init/sql/` 下提供 GaussDB/PG 版与 MySQL 版（均为 32 张表）；MySQL 版也可由平台首启自动执行。

## 配置

配置来源由 `CONFIG_SOURCE` 决定：

| 模式 | 用法 |
|---|---|
| `CONFIG_SOURCE=nacos` | 云上形态。ConfigMap `ruilog-nacos` 只放 Nacos 连接信息（`NACOS_SERVER_ADDR` / `NACOS_NAMESPACE` / `NACOS_TENANT` / `NACOS_GROUP` / `NACOS_USERNAME` / `NACOS_PASSWORD` / `NACOS_AUTH_ENABLED`），业务配置放 Nacos，Data ID 固定 `ruilog-application`（YAML）。模板：`deploy/nacos/ruilog-application-huawei.yaml`、`ruilog-application-aliyun.yaml` |
| 环境变量 / ConfigMap（默认） | EDAS / ServiceStage / 本地 K8s。由 `deploy/deploy.env`（从 `deploy.env.example` 复制）经 `deploy/scripts/00-render-platform.sh` 渲染进 ConfigMap |

常用配置键：数据库（`DB_FLAVOR`、`DB_DIALECT`、`GAUSSDB_*`、`POLARDB_*`、`POLARDB_MYSQL_*`、`*_SCHEMA`）、检索（`SEARCH_URL`、`SEARCH_USER`、`SEARCH_PASSWORD`、`SEARCH_INSECURE`、`SEARCH_SHARDS`、`SEARCH_REPLICAS`）、缓存（`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`）、消息（`MQ_TYPE` 及对应的 `KAFKA_*` / `ROCKETMQ_*` / `ACTIVEMQ_*`）、聚合（`AGG_ENGINE=es|ch`、`CLICKHOUSE_HTTP_URL` 等）、安全（`JWT_SECRET`、`AUTH_SEED_ADMIN_PASSWORD`）、`RUILOG_VERSION`。

Nacos 配置在**启动时**读取，修改后需 `kubectl rollout restart deploy/<服务>` 生效。

## 目录结构

```
RuiLog/
├── pom.xml                         父 POM（模块与依赖版本）
├── settings.xml                    容器内 Maven 镜像配置（阿里云）
├── gsjdbc4.jar                     GaussDB JDBC 驱动
├── ruilog-common/                  公共库
├── ruilog-auth-service/            auth-service
├── ruilog-system-service/          system-service
├── ruilog-ingest-service/          ingest-service
├── ruilog-search-service/          search-service
├── ruilog-dashboard-service/       dashboard-service
├── ruilog-alarm-service/           alarm-service
├── ruilog-ai-service/              ai-service
├── ruilog-agent-service/           agent-service
├── Dockerfile.backend              单后端镜像（8 个服务 jar + 三种驱动）
├── docker-entrypoint.sh            入口：SERVICE_NAME 选服务，DB_FLAVOR/DB_DIALECT 选驱动
├── deploy/
│   ├── deploy.env.example          通用模板参数
│   ├── manifests/                  三套启动清单 + 说明
│   ├── nacos/                      华为云 / 阿里云 Nacos 配置模板
│   ├── release/
│   │   ├── dockerfiles/web.Dockerfile   前端镜像
│   │   ├── config/                 nginx 网关模板与渲染脚本
│   │   └── render-manifests.py / build-docs.py
│   └── scripts/                    渲染、索引模板、拉取凭证、验收、导入镜像、回归
└── docs/                           产品功能说明书、各云部署手册、GaussDB 适配记录
```

## 镜像与构建

| 镜像 | 内容 | 说明 |
|---|---|---|
| `ruilog-backend:<版本>-<arch>` | 8 个服务 jar + 3 种驱动 + nginx 模板与渲染脚本 | 所有后端 Deployment 共用；web 的 initContainer 也用它渲染 nginx 配置 |
| `ruilog-web:<版本>-<arch>` | nginx:1.27 + `frontend/dist` | 前端静态资源与 `/api/*` 反代 |
| `ruilog-fluent-bit:<版本>-<arch>` | Fluent Bit 采集器镜像 | 由交付包 `collector/` 物料使用 |

当前版本为 `0.2.3`，架构后缀 `-amd64` / `-arm64`。

```bash
# 后端镜像（在 RuiLog/ 下执行）
docker buildx build --platform linux/amd64 --load -f Dockerfile.backend -t ruilog-backend:0.2.3-amd64 .
docker buildx build --platform linux/arm64 --load -f Dockerfile.backend -t ruilog-backend:0.2.3-arm64 .

# 前端镜像（先在仓库根构建 frontend/dist；构建上下文是仓库根）
npm --prefix frontend run build
docker buildx build --platform linux/amd64 --load -f RuiLog/deploy/release/dockerfiles/web.Dockerfile -t ruilog-web:0.2.3-amd64 .
docker buildx build --platform linux/arm64 --load -f RuiLog/deploy/release/dockerfiles/web.Dockerfile -t ruilog-web:0.2.3-arm64 .
```

本地单服务调试（同一镜像，`SERVICE_NAME` 选择启动项）：

```bash
docker run -d -p 18011:8000 \
  -e SERVICE_NAME=auth-service \
  -e DB_FLAVOR=polardb -e DB_DIALECT=postgres \
  -e POLARDB_HOST=host.docker.internal -e POLARDB_PORT=5432 -e POLARDB_USER=loguser -e POLARDB_DB=logdb -e POLARDB_PASSWORD=logpass \
  ruilog-backend:0.2.3-arm64
curl -s localhost:18011/health
```

本地 K8s 验证（Docker Desktop 的 `desktop-control-plane` 节点）需要先把镜像导入节点 containerd：

```bash
docker save ruilog-backend:0.2.3-arm64 ruilog-web:0.2.3-arm64 \
  | docker exec -i desktop-control-plane ctr -n k8s.io images import -
kubectl -n ruilog-java apply -f <清单>   # 本地验证使用独立命名空间
```

## 部署

支持三种云上形态和一种通用形态。集群内不部署数据库、ES、Redis、消息队列，全部使用云上组件。

| 形态 | 启动清单 | 配置 | 典型组合 |
|---|---|---|---|
| 华为云 CCE | `deploy/manifests/ruilog-huawei-nacos-startup.yaml` | Nacos | GaussDB + CSS ES 8 + DCS Redis + ActiveMQ / Kafka |
| 阿里云 ACK | `deploy/manifests/ruilog-ack-nacos-startup.yaml` | Nacos | PolarDB MySQL + 阿里云 ES + 云 Redis + RocketMQ |
| 华为云 ServiceStage / 阿里云 EDAS | `deploy/manifests/ruilog-managed.template.yaml`（渲染后） | ConfigMap + Secret | 按现场组件 |
| 通用 K8s / 本地 | 同上 | ConfigMap + Secret | 本地 PostgreSQL + ES + Redis + RocketMQ / ActiveMQ |

部署顺序（以 CCE / ACK 的 Nacos 形态为例，在交付包目录内执行）：

1. **准备依赖组件**：建库与 schema（`init/sql/` 建表 SQL，32 张表）；初始化 Elasticsearch 索引模板与 ILM（`SEARCH_URL=… sh scripts/02-apply-template.sh`，只允许 `logs-*` 自动建索引）；Redis、消息队列、Nacos 就绪。
2. **命名空间与拉取凭证**：`kubectl create ns ruilog-managed`；私有仓库用 `scripts/03-pull-secret.sh` 生成 imagePullSecret。
3. **发布配置**：把 `nacos/ruilog-application-<云>.yaml` 里的 `<…>` 换成现场值后发布到 Nacos（Data ID `ruilog-application`，格式 YAML）。
4. **放置镜像**：从 SWR / ACR 拉取，或离线导入（`scripts/05-load-images.sh`）。
5. **应用清单**：替换清单里的 `<IMAGE_PREFIX>`、`<TAG>`、`<NACOS_*>` 后 `kubectl apply -f …`，等待 8 个业务服务 + web 的 Pod 进入 `1/1 Ready`。
6. **验收与回归**：`scripts/04-verify.sh`（Web、接入网关、采集器 key、ES 索引）、`scripts/06-regression.sh`（登录、数据源台账、告警、智能检索、采集闭环、平台自监测 6 条主链路）。

模板模式（EDAS / ServiceStage / 本地）的差异只在第 3~5 步：`cp deploy.env.example deploy.env` 填值后执行 `deploy/scripts/00-render-platform.sh ../deploy.env` 生成 `manifests/ruilog-managed.yaml`，再 `kubectl apply`。

清单约定：8 个业务 Deployment 共用同一后端镜像、`SERVICE_NAME` 区分；`ruilog-nacos` ConfigMap 只放 Nacos 连接信息；readiness 走 `/health/ready`、liveness 走 `/health`；滚动策略 `maxUnavailable: 0 / maxSurge: 1`，`preStop` 15s。

采集器（`collector/` 的 Fluent Bit DaemonSet、`host-agent/` 主机 Agent）与 `init/` 初始化物料、`docs/` 手册随交付包一起发布。

## 测试

```bash
# 单元测试：容器内执行，不需要宿主机 JDK/Maven
docker run --rm --platform linux/arm64 \
  -v "$PWD":/src -v ruilog-m2:/root/.m2 -w /src \
  maven:3.9-eclipse-temurin-17 mvn -B test
```

当前 33 个测试类、136 个用例，覆盖 8 个服务与公共库（含 GaussDB 能力探测、UPSERT 回退、唯一约束冲突恢复等数据库适配用例）。需要真实 PostgreSQL 的集成用例通过 `RUILOG_IT_JDBC` 指定连接后执行。

部署后回归：`deploy/scripts/06-regression.sh`（需已部署并可访问 Web 与采集入口）。

## 文档

| 文件（`docs/`） | 内容 |
|---|---|
| 瑞行·日志_产品功能说明书_V1.0.docx | 产品功能与页面说明 |
| 瑞行·日志_华为云CCE_Nacos部署手册_V1.0.docx | CCE + GaussDB + Nacos 部署 |
| 瑞行·日志_阿里云ACK_Nacos部署手册_V1.0.docx | ACK + PolarDB MySQL + Nacos 部署 |
| 瑞行·日志_华为云ServiceStage部署手册_V1.0.docx | ServiceStage 部署 |
| 瑞行·日志_阿里云EDAS部署手册_V1.0.docx | EDAS 部署 |
| GaussDB兼容改造整改说明_第二/三轮.md、复审与验收清单、复核/验证记录 | GaussDB 适配设计、问题与验证记录 |
| Java多云部署与日志链路整改清单.md | 多云部署与日志链路整改项 |

## 版本

| 版本 | 要点 |
|---|---|
| 0.2.3 | GaussDB 启动修复：方言下不再实测 `ON CONFLICT` / `ON DUPLICATE KEY`（直接判不支持）；能力探针捕获驱动抛出的 RuntimeException；种子数据唯一键冲突按索引归属表判定后可安全跳过 |
| 0.2.2 | GaussDB 能力自动适配（UPSERT / RETURNING / JSONB / INDEX 四类开关）、写路径事务化、Schema 显式配置、32 表初始化脚本对齐、镜像命名对齐 `ruilog-backend` / `ruilog-web` |
| 0.2.1 | Java 版首个完整交付（8 个服务、三套清单与双架构镜像） |
| 0.2.0 | 骨架与基础域、主链路服务跑通 |

---

**备注：与 Python 版的关系**

本工程按同一 API 契约、同一前端（`../frontend`，零改动）重构，接口路径、返回结构与部署清单结构与 Python 版（`../services`）保持一致，前端可任选一版后端运行。主要差异：Java 版用 gsjdbc4 原生直连 GaussDB，不再需要独立的认证代理；一个后端镜像承载 8 个服务（`SERVICE_NAME` 区分）；配置中心仍为 Nacos，但仅在启动时加载。迁移过程与逐服务对账记录见 `docs/迁移计划.md`。