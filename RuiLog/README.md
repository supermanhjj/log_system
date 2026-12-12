# RuiLog（瑞行·日志 Java 版）

与 Python 版（`../services`）功能对齐的 Java 重构工程。**源码只在宿主机，编译与运行全部在容器内完成**，与 Python 版的交付逻辑一致：Dockerfile 内部构建 → 打镜像 → 本地 k8s / 现场 k8s 用同一套清单。

## 技术栈

| 项 | 选型 | 说明 |
|---|---|---|
| 运行时 | JDK 17 (Temurin) | 现场/测试环境以 Java 为主，运维成熟 |
| 框架 | Spring Boot 3.2.5 | Web / Validation / Actuator |
| 构建 | Maven 3.9 + 阿里云镜像 | 构建阶段在 `maven:3.9-eclipse-temurin-17` 容器内 |
| 数据库 | GaussDB（gsjdbc4） / PolarDB MySQL（mysql-connector-j） | **驱动原生支持认证码 10/12，不再需要 `ruilog-gaussdb-proxy`**；同一镜像按 `DB_DIALECT` 切方言 |
| ORM | MyBatis-Plus | 复杂 SQL 用 XML，简单 CRUD 用 Wrapper |
| 前端 | 沿用现有 Vue（`../frontend`） | API 契约冻结，前端代码零改动 |

## 交付形态（与 Python 版一致）

- **只有一个后端镜像**：`ruilog-java/backend:<tag>`，内含全部服务 jar（`/app/services/ruilog-<服务>.jar`）。
- k8s 里各服务是不同的 Deployment/Service，用 `SERVICE_NAME` 选择启动项，**不是每个服务一个镜像**。
- **前端仍是一个镜像**，上线经 nginx 反向代理，前端代码零改动。
- 代码侧仍是**每个服务一个 Maven 模块**，互不合并；只是构建产物打进同一个镜像。

## 与 Python 版的关键差异

1. **代理下线**：Python 版的 `gaussdb_proxy` 是为了让 psycopg2 能过 GaussDB 私有认证而写的中间层，也是本次现场故障的根源。Java 侧用官方 `gsjdbc4.jar` 直连，认证由驱动完成，代理、TLS 双跳、PBKDF2 偏移解析全部消失。
2. **服务拓扑不变**：仍是 8 个服务，端口统一 8000，Service 名称、路径、返回结构保持不变。
3. **部署清单同构**：沿用 `deploy/manifests` 的结构，只替换镜像与去掉代理段。

## 目录

```
RuiLog/
├── pom.xml                     # 父 POM（版本、依赖管理）
├── settings.xml                # 容器内 Maven 镜像配置
├── gsjdbc4.jar                 # 华为 GaussDB JDBC 驱动
├── ruilog-common/              # 统一异常、分页、JWT、口令、数据源
├── ruilog-auth-service/        # 登录 / JWT / 当前用户
├── ruilog-system-service/      # 系统管理
├── Dockerfile.backend          # 单后端镜像（多服务，SERVICE_NAME 选择）
├── docker-entrypoint.sh        # 入口：选服务 + 选驱动
├── deploy/                     # 交付形态：三套清单、网关模板、渲染与打包脚本
│   ├── manifests/              # 华为云 CCE / 阿里云 ACK / 通用模板
│   ├── release/                # 清单生成器、文档生成器、nginx 模板、web Dockerfile
│   ├── scripts/                # 渲染 / 导入镜像 / 索引初始化 / 验收
│   └── deploy.env.example      # 通用模板参数
└── docs/                       # 迁移计划、部署手册、功能说明书
```

## 本地构建与运行（不在宿主机装 JDK/Maven）

```bash
# 构建单后端镜像（容器内编译全部模块）
cd RuiLog
docker build -f Dockerfile.backend -t ruilog-java/backend:0.2.0 .

# 同一个镜像，SERVICE_NAME 决定跑哪个服务
docker run -d -p 18011:8000 -e SERVICE_NAME=auth-service ruilog-java/backend:0.2.0
curl -s localhost:18011/health

docker run -d -p 18012:8000 -e SERVICE_NAME=system-service ruilog-java/backend:0.2.0
curl -s localhost:18012/health
```

镜像标签按交付版本走：`0.2.0-amd64` / `0.2.0-arm64`（与 Python 版一样按架构出两个 tag），
本机可直接跑的那个用 `0.2.0`。

跑进本地 k8s 时，与 Python 版一样需要先把镜像导入 `desktop-control-plane` 的 containerd：

```bash
docker save ruilog-java/backend:0.2.0 \
  | docker exec -i desktop-control-plane ctr -n k8s.io images import -
```

## 交付（P5）

```bash
# 1) 双架构后端镜像（arm64 在 M 系列本机构建，amd64 走 buildx 交叉构建）
docker buildx build --platform linux/arm64 --load -t ruilog-java/backend:0.2.0-arm64 -f Dockerfile.backend .
docker buildx build --platform linux/amd64 --load -t ruilog-java/backend:0.2.0-amd64 -f Dockerfile.backend .

# 2) 前端镜像（构建上下文是仓库根，需要 frontend/dist）
cd ..
docker buildx build --platform linux/arm64 --load \
  -f RuiLog/deploy/release/dockerfiles/web.Dockerfile -t ruilog-java/frontend:0.2.0-arm64 .
docker buildx build --platform linux/amd64 --load \
  -f RuiLog/deploy/release/dockerfiles/web.Dockerfile -t ruilog-java/frontend:0.2.0-amd64 .

# 3) 三套清单与文档都由脚本生成，改一处重新生成
python3 RuiLog/deploy/release/render-manifests.py
python3 RuiLog/deploy/release/build-docs.py

# 4) 本地 k8s 验证（独立命名空间，不影响 Python 版的 ruilog-managed）
kubectl create ns ruilog-java
docker save ruilog-java/backend:0.2.0-arm64 ruilog-java/frontend:0.2.0-arm64 \
  | docker exec -i desktop-control-plane ctr -n k8s.io images import -
#    用 deploy.env 渲染后把 namespace 换成 ruilog-java 再 apply
sh deploy/scripts/00-render-platform.sh /tmp/rl-java.env
sed 's/namespace: ruilog-managed/namespace: ruilog-java/' deploy/manifests/ruilog-managed.yaml | kubectl apply -f -
```

交付包在仓库根：`瑞行·日志_云上部署交付包_0.2.0_V1.0/`（含双架构镜像、三套清单、初始化 SQL、采集端、文档）。

## 迁移进度

| 服务 | 端点数 | 状态 |
|---|---|---|
| auth-service | 7 | ✅ 已完成，本地登录/鉴权链路验证通过 |
| system-service | 37 | ✅ 已完成，36 个端点本地实测通过（健康/用户/租户/角色/参数/审计/存储/自监测），ES 相关端点依赖缺失时按 503 如实降级 |
| ingest-service | 18 + 12 | ✅ 已完成，本地实测通过（写入→ES、自动发现、解析管线预览/重放、数据源 CRUD、主机台账、安全审计） |
| search-service | 9 | ✅ 已完成，本地实测通过（列表检索/直方图/PPL 统计与租户维度改写/上下文/保存视图/租户越权拦截/检索指标写 ES） |
| dashboard-service | 10 | ✅ 已完成，本地实测通过（运行总览 30s 缓存/P95 目标即时生效/写入趋势与来源健康度/看板 CRUD 与租户 404 隔离/配置驱动聚合 8 类图表 + 明细表/单图降级） |
| alarm-service | 20 | ✅ 已完成，本地实测通过（模板 15 条种子与幂等补齐/模板拉取规则/规则 CRUD 与启停/事件实时判定与 15s 缓存/关闭与维护状态流转/平台自监测事件合并/关联检索 PQL 按真实 mapping 生成） |
| ai-service | 20 | ✅ 已完成，本地实测通过（平台级模型接入 CRUD 与真实探测/密钥脱敏回填/PPL 语法规则 6 分类 CRUD 与导入导出/字段同步/能力注册表/NL→PPL 真实模型生成 + 四道校验闸门） |
| agent-service | 16 | ✅ 已完成，本地实测通过（心跳自动注册与 Redis 降级/列表筛选分页与 all 租户/详情日志统计与采样/整体替换式更新/指令下发与 ack/升级任务与取消/凭证台账与撤销/接入包 host 与 container 两变体与 Python 产物逐字节一致） |

详见 `docs/迁移计划.md`。

### 驱动策略（重要）

GaussDB 驱动 `gsjdbc4`、标准 PostgreSQL 驱动、MySQL 驱动 **都不进 fat jar**，运行时按方言外挂：

- `DB_DIALECT=gaussdb` → `/app/ext/gaussdb`（gsjdbc4，支持认证码 10/12）
- `DB_DIALECT=postgres`（PolarDB PG / 本地 PG） → `/app/ext/postgres`（标准 pgjdbc）
- `DB_DIALECT=mysql`（PolarDB MySQL 5.7/8.0） → `/app/ext/mysql`（mysql-connector-j）

这样同一镜像既能连 GaussDB / PolarDB PG，也能连 PolarDB MySQL；镜像启动日志会打印 `[ruilog] driver=...`。

### SQL 双方言（一套代码）

业务 SQL 只写一套 PostgreSQL 语法，`ruilog-common` 的 `RuiLogJdbcTemplate` 在执行前按方言改写：
`::jsonb` 去类型、`ILIKE`→`LIKE`、`col @> ?::jsonb`→`JSON_CONTAINS(col,?)`、`ON CONFLICT`→`ON DUPLICATE KEY UPDATE`、
`RETURNING` 拆成「先写后查」、`key/match/value/action` 保留字列名加反引号；MySQL 首启用 `GET_LOCK` 串行执行内置
`db/ruilog_schema_mysql.sql`（29 张表）。PG 路径不改写、行为与之前完全一致。

注意（踩过的坑）：父 POM 里配 `excludeGroupIds` **不生效**——spring-boot repackage 会把 `provided` 作用域的依赖一并打进 `BOOT-INF/lib`。只在父 POM 排除时，本地连 PostgreSQL 仍会报 `Protocol error. Session setup failed.`（gsjdbc4 抢先接管 `jdbc:postgresql://`，把 SCRAM 当 GaussDB 私有认证解析）。
最终做法：**各服务 pom 不声明 gsjdbc4 依赖**，代码只用 JDBC 标准 API（不 `instanceof PGobject`），镜像里两份驱动都放 `/app/ext` 按需挂载。
