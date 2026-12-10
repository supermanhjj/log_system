# 当前架构（2026-12-10）

一页说明「现在跑的是什么」，历史形态见 `老版内容/`。细节文档见 [docs/README.md](README.md)。

## 一、组成

| 层 | 组件 | 说明 |
|---|---|---|
| 前端 | `ruilog-web`（Vue3 + Element Plus，nginx） | 控制台；`/api/*` 反代后端、`/ingest` 与 `/heartbeat` 透传接入网关 |
| 后端 | 8 个 FastAPI 服务 + 1 个认证代理 | 见下表 |
| 存储 | GaussDB（PG 兼容）/ PolarDB MySQL 5.7 | 平台元数据：租户、用户、数据源、告警、看板、自监测事件 |
| 检索 | Elasticsearch 7.x / 8.x | 日志明细，索引 `logs-<tenant>-YYYY.MM.DD`，ILM 策略 `ruilog-detail-retention` |
| 缓存 | Redis 4.0 / 5.0 | Agent 心跳缓存（7 天 TTL），Redis 故障降级读 PG `last_seen` |
| 消息 | Kafka / RocketMQ / ActiveMQ（三选一） | 采集写入缓冲；接入层只写 MQ，内置消费端回写 ES |
| 聚合 | ClickHouse（可选） | `AGG_ENGINE=ch` 时消费端同步写；未部署则 `AGG_ENGINE=os` |
| 配置 | Nacos 或 ConfigMap + Secret | 一个环境只用一套，不混用 |

本版**不含 OpenSearch，也不含 Flink**：检索统一走 ES，流式聚合由 ingest-service 内置消费端承担。

## 二、服务与端口

| 服务 | 端口 | 职责 |
|---|---|---|
| `auth-service` | 8000 | 登录、JWT 签发校验、权限下发 |
| `system-service` | 8000 | 用户/角色/日志空间、数据源登记、自监测事件落库、索引模板创建 |
| `search-service` | 8000 | PPL 检索、直方图、上下文、智能检索（NL→PPL） |
| `dashboard-service` | 8000 | 看板列表/详情/组件数据 |
| `alarm-service` | 8000 | 告警规则、事件状态、关联日志 |
| `agent-service` | 8000 | 采集器与主机 Agent 管理、心跳、下发 |
| `ai-service` | 8000 | 模型接入（商用 API / Ollama 兼容）、PPL 语法规则 |
| `ingest-service` | 8000 | 接入网关 `POST /ingest`、`/ingest/collector`、租户裁决、解析管线、MQ 消费回写、代理日志接入 |
| `web` | 80 | 前端静态页 + 反向代理 |
| `ruilog-gaussdb-proxy` | 36543（ClusterIP） | GaussDB 私有认证（认证码 10/11/12/13）握手代理，仅 GaussDB 现场部署 |

内部一律 ClusterIP 8000；Nacos 启动清单额外暴露 NodePort 30080（web）、30091-30098（8 个后端）。

## 三、数据流

```
容器日志（DaemonSet 采集器）┐
主机日志（host-agent）      ├→ POST /ingest/collector ─→ 归一化 + 解析管线 + 租户裁决
应用直报（API Key）         ┘                                   │
                                                               ├→ MQ（kafka/rocketmq/activemq，主链路）
                                                               │        └→ 内置消费端 → ES 8（+ ClickHouse 可选）
                                                               └→ MQ 不可用：打中文日志并降级直写 ES
```

判不出租户的日志直接拒收并返回原因，不落 `logs-unknown`；平台自身日志按六类业务事件（Agent 心跳、MQ 消费、告警出/消、检索、智能服务、服务启动）单独收敛。

## 四、三种部署形态

| 形态 | 清单 | 配置源 | 工作负载数 |
|---|---|---|---|
| 华为云 CCE + Nacos | `deploy/manifests/ruilog-huawei-nacos-startup.yaml` | Nacos Data ID `ruilog-application` | 10 Deployment / 10 Service / 1 ConfigMap / 1 Secret（含代理 TLS） |
| 阿里云 ACK + Nacos | `deploy/manifests/ruilog-ack-nacos-startup.yaml` | 同上（`ruilog-application-aliyun.yaml`） | 9 Deployment / 9 Service / 1 ConfigMap |
| EDAS / ServiceStage（ConfigMap） | `deploy/manifests/ruilog-managed.template.yaml` → `00-render-platform.sh` 渲染 | ConfigMap `ruilog-env` + Secret `ruilog-secret` | GaussDB 10 / PolarDB 9（脚本按 `DB_DIALECT` 自动剔除代理） |
| 本地 Docker Desktop | 同 ConfigMap 模板 + `deploy.env.local` | ConfigMap `ruilog-env` | 9 Deployment / 9 Service，依赖组件在宿主机 docker |

本地这条见 [local-k8s-docker-desktop.md](local-k8s-docker-desktop.md)。

## 五、配置口径（GaussDB）

业务只连代理：`GAUSSDB_HOST=ruilog-gaussdb-proxy`、`GAUSSDB_PORT=36543`；真实库地址只写在 `GAUSSDB_PROXY_UPSTREAM_HOST/PORT/SSLMODE`，仅代理读取。把真实地址填回 `GAUSSDB_HOST` 会绕过代理，直接报私有认证握手失败。

## 六、交付物

- 整体交付包：仓库根目录 `瑞行·日志_云上部署交付包_<版本>_V1.6/`（镜像、四本手册、清单、初始化、采集器），不入库。
- 部署物料源：`deploy/`，与交付包同名目录一致；改这里再打包。
- 镜像：`ruilog-backend`、`ruilog-web`、`ruilog-fluent-bit`，双架构 `0.9.3-amd64/arm64`。
