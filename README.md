# log_system

**RuiLog 日志分析平台**（Vibe_Coding 工作区；产品品牌 RuiLog，2026-11-18 定名）。初始化于 2026-11-11，最近更新 2026-12-10。

> 当前形态：**Vue3 前端 + 9 个 FastAPI 微服务（含 GaussDB 认证代理）+ Nacos 配置中心 + 华为云 CCE / 本地 K8s 部署**，关系库为 GaussDB / PolarDB MySQL / PostgreSQL，检索走 Elasticsearch 8，消息侧 ActiveMQ / Kafka / RocketMQ 可切。
>
> ⚠️ 目录里的 `docker-compose`、`prototype`、UI 设计稿与旧设计令牌、`flink-jobs`、kustomize/EDAS 清单一类内容已归档到 **`老版内容/`**，那是历史形态，不代表现状；本 README 的「目录结构」「镜像构建」只描述当前有效路径。
>
> 项目定位：对标日志易 / 云智慧 DOLA 的**商用日志分析平台**，本地 Docker 只是开发验证环境；技术方案按「上云、接真实各类系统」的标准设计，不以「本地能演示」为上限。

## 当前进展

| 模块 | 入口 | 现状 |
|---|---|---|
| 登录 | `/login` | 账号/密码/租户真实校验 PG（bcrypt），签发 JWT；失败区分「密码错 401」与「账号停用/租户不匹配 403」；记住账号；改密后强制重新登录 |
| 运行总览 | `/overview` | 4 指标卡 + 4 图 + 最近告警表，全部取自 Elasticsearch 真实聚合；30s 缓存 / 60s 刷新；**存储容量概览**四卡按角色口径（管理员看平台总容量，租户看本租户配额）；检索耗时 P95 达标线由系统参数驱动 |
| 日志分析 | `/search` | PPL 单框检索（`|` 管道经 PPL→DSL 转译，走 ES `_search`）、直方图、详情与上下文、告警关联回填；检索页已接入「智能检索」弹窗（自然语言转 PPL、复制、填入检索框执行） |
| 仪表盘 | `/dashboards`、`/dashboards/:id` | 看板列表（筛选/新建/批量删除）+ 详情 + **拖拽式编辑器**：从组件库拖入图表、画布内重排与调宽、配置展示维度；配置存 PG，图表数据按维度对 Elasticsearch 实时聚合（8 类图表 / 9 类维度） |
| 告警中心 | `/alarms/events`、`/alarms/rules` | 规则 CRUD/启停落 PG、请求时同步判定、状态覆盖、关联 PPL 跳检索页 |
| 数据接入 | `/data-sources`、`/agents` | 数据源自动发现与真实连通性探测、字段元数据来自真实 mapping、Agent 心跳与指令队列 |
| 智能管理 | `/ai/management` | 独立 `ai-service`：模型接入两页签（商用 API / 本地自定义）、PPL 语法规则库、AI 能力注册表，以及 **NL→PPL 生成端点与「智能检索预览」**（中文问句 → 规则库 → 已选模型 → PPL） |
| 平台管理 · 用户角色 | `/settings/users` | 独立 `system-service`：用户管理（CRUD/启停/重置密码/批量/导出）、角色权限矩阵（改完实时生效）；顶栏显示真实登录用户与角色并支持修改密码，菜单按权限过滤 |
| 平台管理 · 系统设置 | `/settings/system` | 系统参数（操作审计 / 单次检索上限 / **检索耗时目标** / 会话超时 / 默认时区）+ 审计日志（筛选/分页/导出）；检索耗时目标真实驱动运行总览 P95 达标判定 |
| 平台管理 · 日志空间 | `/settings/storage` | 容量概览（含趋势）、存储配置（**平台总容量为配置值**，不再查物理卷）、索引管理（真实体积/文档数/状态/清理，索引由采集自动建）、租户配额（之和受总容量约束）；已用来自 Elasticsearch `_cat/indices` 真实取数；**容量四卡口径按角色切换**（平台管理员看平台总容量、租户看本租户配额），三项闭合 |
| **平台管理 · 租户管理** | `/settings/tenants` | 租户 CRUD（编码不可改、保留字禁用）+ 配额 + 启停 + 删除保护（有用户/有日志/当前登录租户均拒绝）；新建自动建 `logs-<code>` 索引、删除连带 drop |

架构：Vue3 + Element Plus + ECharts → nginx（`/api/*` 反代，运行期 DNS 解析）→ FastAPI 微服务（8 个 + GaussDB 认证代理）→ Elasticsearch 8（日志明细）/ 关系库（华为云 GaussDB、阿里云 PolarDB MySQL 5.7、本地 PostgreSQL）/ Redis（心跳缓存）/ MQ（Kafka、RocketMQ、ActiveMQ 三选一）。
采集侧为**两层平面**：K8s 里以 DaemonSet 采集器和主机 Agent 采集容器/主机日志，应用侧用 API Key 直报，统一 HTTP `POST /ingest/collector` → 服务端归一 + 解析管线 + 租户裁决 → `logs-<tenant>`；**判不出归属直接拒收并返回原因，不落 `logs-unknown`**。写入侧经 MQ 缓冲，由 ingest-service 内置消费端回写 ES（`AGG_ENGINE=ch` 时同步写 ClickHouse 聚合，未部署则走 ES 聚合），MQ 不可用时降级直写 ES。**不含 Flink，也不含 OpenSearch。** 当前形态详见 [docs/current-architecture.md](docs/current-architecture.md)，本地验证环境见 [docs/local-k8s-docker-desktop.md](docs/local-k8s-docker-desktop.md)。

**多租户模型**：租户是「日志从哪来」的部署元数据，由采集端注入来源信息（容器日志用 K8s namespace/label、系统日志用实例 tag→CMDB、App 直报用 Token），服务端 `derive_tenant()` 统一裁决，**不从日志正文探测，不静默归 default**。查询侧所有业务端点按 JWT 声明强制解析租户，前端传值仅作意图。

## 文档索引（`docs/`）

| 文档 | 内容 |
|---|---|
| [current-architecture.md](docs/current-architecture.md) | **当前架构一页纸**：组件、服务与端口、数据流、三种云上形态 + 本地形态、GaussDB 配置口径、交付物位置 |
| [local-k8s-docker-desktop.md](docs/local-k8s-docker-desktop.md) | 本地 Docker Desktop K8s 部署联调：依赖容器、建库、镜像导入、渲染 apply、访问验证、迭代与常见坑 |
| [module-overview.md](docs/module-overview.md) | 运行总览：建设思路、已落地能力、接口与待办 |
| [module-log-search.md](docs/module-log-search.md) | 日志分析：PPL 检索链路、安全闸门缺口、AI 生成端点接入现状 |
| [module-dashboard.md](docs/module-dashboard.md) | 仪表盘：列表/详情/拖拽编辑器、配置存储与维度聚合口径、可配置维度字典 |
| [module-alarm-center.md](docs/module-alarm-center.md) | 告警中心：设计与实现的判定引擎偏差、事件状态、关联日志 |
| [module-data-ingestion.md](docs/module-data-ingestion.md) | 数据接入：配置面/数据面分离、字段字典、采集与管控链路 |
| [module-platform-admin.md](docs/module-platform-admin.md) | 平台管理：登录、双服务职责边界、RBAC 六表与权限矩阵、接口、验证与待办 |
| [module-log-storage.md](docs/module-log-storage.md) | 日志空间管理：容量口径、趋势来源、索引状态判据、清理语义、权限与验证 |
| [service-auth.md](docs/service-auth.md) | 登录与鉴权模块（auth-service）：开发内容、登录链路、JWT 与权限下发、失败语义、踩坑与边界 |
| [service-system.md](docs/service-system.md) | 用户、角色与日志空间（system-service）：九表与种子、用户管理、权限矩阵、日志空间真实取数、保护性约束、审计 |

早期实现分析（`code-search.md` / `code-data.md`）与容器化部署说明已归档到 `老版内容/06-早期设计文档/`；11 月的架构快照、技术栈选型、接入管线设计、日志模型、服务清单已归档到 `老版内容/12-旧架构设计文档/`（都描述 OpenSearch + Flink 形态，不代表现状）。`docs/` 的完整索引见 [docs/README.md](docs/README.md)。

## 目录结构（当前有效路径）

```
.
├── services/            # 9 个 FastAPI 服务源码 + 共享模块（gaussdb_proxy.py 即认证代理）
├── frontend/            # Vue3 前端源码（构建产物 frontend/dist 不入库）
├── deploy/              # 部署物料，与交付包同名目录一一对应（改这里 → 重新打包）
│   ├── manifests/       # 三套启动清单：ConfigMap 模板、阿里云/华为云 Nacos 启动 YAML
│   ├── nacos/           # 阿里云 / 华为云单 Data ID 配置模板（华为云含 GaussDB 代理口径）
│   ├── init/            # 建库建表 SQL、ES 索引模板、GaussDB/PolarDB 自检、MQ Topic 说明
│   ├── collector/       # 容器采集器 DaemonSet 模板 + 渲染脚本（不依赖 Helm）
│   ├── host-agent/      # 集群外主机采集器（x86_64 包安装、aarch64 容器方式）
│   ├── scripts/         # 现场脚本：渲染、导入、拉取凭证、验收、离线镜像导入
│   ├── cloud/           # EDAS / ServiceStage 参数速查（部署形态对照）
│   ├── config-center/   # ACM / CSE 配置中心键值清单
│   ├── deploy.env.example.aliyun|huawei  # ConfigMap 参数模板
│   └── release/
│       ├── dockerfiles/ # backend / web 镜像定义 + 容器入口脚本
│       ├── config/      # 网关配置模板 nginx-k8s.conf（backend 镜像构建时 COPY）
│       └── manifests/   # 集群内 TLS 证书等随仓库走的清单物料
├── docs/                # 当前架构与模块文档（索引见 docs/README.md，旧架构文档在 老版内容/12-旧架构设计文档/）
├── scripts/             # 单测入口、全链路自检、测试数据清理
├── tools/               # 日志生成器、Kafka/回填等运维工具
├── 瑞行·日志_云上部署交付包_0.9.3_V1.6/   # 整体交付包（镜像/手册/清单/初始化），不入库
└── 老版内容/             # 历史形态归档（Compose、kustomize/离线包、EDAS、原型、设计稿与令牌、Flink、旧打包脚本），不入库
```

## 交付包

整体交付包直接放在仓库根目录，按版本命名（当前 `瑞行·日志_云上部署交付包_0.9.3_V1.6/`，不入库）。包内除 `docs/`（Word 手册）和 `images/`（镜像 tar）外，其余目录与 `deploy/` 同名目录内容一致：先改 `deploy/`，再同步打包，避免仓库和现场清单两套真相。

## 镜像构建与本地运行

```bash
# 构建后端镜像（amd64 / arm64 分别打，tag 与现场清单一致）
docker buildx build --platform linux/amd64 -f deploy/release/dockerfiles/backend.Dockerfile \
  -t ruilog-backend:0.9.3-amd64 --load .
docker buildx build --platform linux/arm64 -f deploy/release/dockerfiles/backend.Dockerfile \
  -t ruilog-backend:0.9.3-arm64 --load .

# 前端镜像（先 npm --prefix frontend run build）
docker buildx build --platform linux/amd64 -f deploy/release/dockerfiles/web.Dockerfile \
  -t ruilog-web:0.9.3-amd64 --load .
docker buildx build --platform linux/arm64 -f deploy/release/dockerfiles/web.Dockerfile \
  -t ruilog-web:0.9.3-arm64 --load .

# 导入本地 K8s 节点后滚动升级（docker-desktop 集群）
docker save ruilog-backend:0.9.3-arm64 | \
  docker exec -i desktop-control-plane ctr -n k8s.io images import -
kubectl -n ruilog-managed rollout restart deploy/ingest-service
```

环境变量：K8s 部署的唯一来源是 `deploy/deploy.env.local`（由 `deploy.env.example.local` 复制后改），`00-render-platform.sh` 渲染进 ConfigMap；本机直接起单个服务调试时自行 `export`。仓库根不再保留 `.env` / `.env.example`（旧 Compose 开发栈版本已归档到 `老版内容/13-旧开发环境变量/`），避免出现第三套配置口径。

部署清单在 `deploy/manifests/`（ConfigMap 模板 + 阿里云/华为云 Nacos 启动 YAML），与交付包同名目录保持一致；镜像与手册只在交付包里。

## 单元测试与回归

```bash
PYTHON_BIN=<python> sh scripts/run-unit-tests.sh   # 按 shared-db + 7 个服务目录分别跑
bash scripts/validate-chain.sh                     # 全链路自检（需服务已起）
```

## 已知边界

- **登录、RBAC 与多租户隔离已落地**：`search` / `dashboard` / `alarm` / `ingest` 四服务各自引入 `authz.py`，全部业务端点校验 Bearer 并按 JWT 强制解析租户；看板与告警规则已补 `tenant` 列做租户级隔离。剩余 `/agents`、`/ai` 的主机与模型配置尚未租户化（详见 `module-platform-admin.md` 第 9 节）。
- 种子账号仅保留 `admin`（`admin / Admin@123`，生产部署前用 `AUTH_SEED_ADMIN_PASSWORD` 覆盖并改掉）；其他账号由管理员在「用户管理」中创建，不再预置演示账号。
- `/pql` 仅关键字黑名单，缺索引/函数白名单；时间范围已随请求注入（`source` 段后作为独立 `where`）。
- AI 自然语言转 PPL 的**生成端点、配置页预览与检索页「智能检索 · ChatPPL」弹窗均已可用**；时间范围在 `source` 段后作为独立 `where` 注入，与关键字检索口径一致。
- 智能检索的**租户维度随检索范围变化**：单租户范围租户是检索上下文（出现即剥除）；「全部租户」范围可用虚拟字段 `tenant`（如 `stats count() by tenant, level`、`where tenant = '总部生产'`），由检索网关翻译为物理字段并在结果中显示租户中文名。详见 `docs/module-log-search.md` 第 9 章。
- 模型接入只支持**商用 API** 与**本地自定义**（Ollama / oMLX，走 OpenAI 兼容 HTTP）；WorkBuddy / CodeBuddy CLI 接入方式已于 2026-11-17 下线，容器不再挂载宿主 CLI。
- 采集链路：Fluent Bit / 主机 Agent → `POST /ingest/collector` → 服务端归一 + 解析管线 + 租户裁决 → ES 8（MQ 可用 ActiveMQ / Kafka / RocketMQ，失败自动降级直写 ES）。Flink 已不在当前形态内，归档在 `老版内容/07-流计算Flink/`。`logs-template` 索引模板已由 `system-service` 的 `ensure_tenant_index()` 显式建 mapping，新建租户自动就绪。
- 日志空间管理的**总容量/租户配额是配置值**，日志已用与索引数据来自 Elasticsearch 真实取数；物理卷读数仅供参考。总容量未配置时如实显示「未配置」，不回落成 Docker 虚拟磁盘大小。容量趋势在每日快照攒满 2 个点前为「按真实日志量推算」，页面已标注来源。清理只在手动触发时按保留期执行，**未接定时任务与 ISM 策略**。
- 日志源为 `log-generator` 模拟数据，非生产日志。

> 检索依赖是 Elasticsearch 8（本地 8.5.3，单节点）。Apple Silicon 若拉不到 arm64 镜像，可加 `platform: linux/amd64` 模拟运行。
