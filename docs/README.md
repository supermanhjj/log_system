# 文档索引

`docs/` 只放**当前形态**的文档。记录旧架构（OpenSearch 双引擎、Flink 流处理、Compose / kustomize 部署）的文档已整体移到 `老版内容/`，避免和现状混淆。

## 架构与部署

| 文档 | 内容 |
|---|---|
| [current-architecture.md](current-architecture.md) | 当前架构一页纸：组件、服务与端口、数据流、三种部署形态、配置口径、交付物位置 |
| [local-k8s-docker-desktop.md](local-k8s-docker-desktop.md) | 本地 Docker Desktop K8s 部署与联调：依赖容器、建库、镜像导入、渲染 apply、访问验证、迭代与坑 |
| [log-contract.md](log-contract.md) | 平台自身日志契约：字段、级别、事件命名，面向人工排查与大模型分析 |

云上四本手册（EDAS、ACK+Nacos、ServiceStage、CCE+Nacos）与产品功能说明书在交付包 `docs/` 里，是 Word 版。

## 模块与开发记录

以下均为 11 月的功能快照，**功能口径仍有效，存储层表述以 ES 8 为准**（文中的 OpenSearch 字样是当时的实现，已全部切换）：

| 文档 | 内容 |
|---|---|
| [module-overview.md](module-overview.md) | 运行总览 |
| [module-log-search.md](module-log-search.md) | 日志分析：PPL 检索链路、安全闸门、智能检索 |
| [module-dashboard.md](module-dashboard.md) | 仪表盘：列表/详情/拖拽编辑器、维度聚合口径 |
| [module-alarm-center.md](module-alarm-center.md) | 告警中心：判定引擎、事件状态、关联日志 |
| [module-data-ingestion.md](module-data-ingestion.md) | 数据接入：配置面/数据面分离、字段字典、采集链路 |
| [module-log-storage.md](module-log-storage.md) | 日志空间：容量口径、趋势来源、索引状态、清理语义 |
| [module-platform-admin.md](module-platform-admin.md) | 平台管理：登录、RBAC 六表与权限矩阵 |
| [module-self-monitor.md](module-self-monitor.md) | 自监测总览 |
| [service-auth.md](service-auth.md) | 登录与鉴权（auth-service） |
| [service-system.md](service-system.md) | 用户、角色与日志空间（system-service） |

## 已归档（不要在这里找）

`老版内容/12-旧架构设计文档/`：`current-architecture-2026-11-20.md`（11 月快照）、`tech-stack-selection.md`、`ingestion-pipeline-design.md`、`log-ingestion-model.md`、`service-inventory.md`。

`老版内容/06-早期设计文档/`：`code-search.md`、`code-data.md`、`container-deployment.md`、旧部署手册。

`screenshots/` 是 2026-12-09 的系统实况截图，供功能说明书与验收对照。
