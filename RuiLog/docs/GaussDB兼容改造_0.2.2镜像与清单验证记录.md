# 0.2.2 镜像与清单验证记录（2026-12-14）

## 结论

- 镜像按新命名产出：后端 `ruilog-backend`、前端 `ruilog-web`，tag `0.2.2-amd64` / `0.2.2-arm64`。
- 本地 k8s（docker-desktop）实跑通过：auth / system / ingest / web 四个组件 1/1 Running，`/health/ready` 全绿，登录、新增数据源、网关反代均正常。
- 本轮未重新打交付包（按你的口径）。

## 镜像

| 镜像 | tag | 大小 | 说明 |
|---|---|---|---|
| `ruilog-backend` | `0.2.2-amd64` | 536MB | 交付用；内含 services 8 jar + postgres/gsjdbc4/mysql 三套驱动 |
| `ruilog-backend` | `0.2.2-arm64` | 559MB | 本地 k8s 验证用（节点是 arm64，避免跨架构模拟） |
| `ruilog-web` | `0.2.2-amd64` | 51.5MB | 交付用，nginx:1.27-alpine + `frontend/dist` |
| `ruilog-web` | `0.2.2-arm64` | 53MB | 本地验证用 |

## 清单与配置改动

| 文件 | 改动 |
|---|---|
| `deploy/manifests/ruilog-huawei-nacos-startup.yaml`、`ruilog-ack-nacos-startup.yaml` | 镜像名 `<IMAGE_PREFIX>/backend` → `/ruilog-backend`、`/frontend` → `/ruilog-web`；头部说明同步 |
| `deploy/manifests/ruilog-managed.template.yaml` | 同上（`__IMAGE_PREFIX__` 风格）；ConfigMap 新增 `GAUSSDB_SCHEMA`、`DB_SCHEMA`、四个 `GAUSSDB_*_MODE`、`DB_CAPABILITY_PROBE` |
| `deploy/manifests/README.md` | 必改项写 `<IMAGE_PREFIX>` 为仓库命名空间、tag 改 `0.2.2`；探针口径改为 readiness `/health/ready` + liveness `/health` |
| `deploy/nacos/ruilog-application-huawei.yaml`、`-aliyun.yaml` | 补 `DB_CAPABILITY_PROBE: "auto"` 与注释 |
| `瑞行·日志_现场修复包/java/ruilog-application.yaml` | 头部版本 0.2.2；新增 `GAUSSDB_SCHEMA: "test1"`、四个 `*_MODE`、`DB_CAPABILITY_PROBE`，其余现场值未动 |
| `瑞行·日志_现场修复包/java/ruilog-huawei-nacos-startup.yaml` | 10 处镜像 tag `0.2.1-amd64` → `0.2.2-amd64` |
| `瑞行·日志_现场修复包/java/README_java现场说明.md` | 标题改 0.2.2；新增"本批更新"表（6 个键 + 两处行为变化）；镜像 tag/push 命令改新名 |
| `瑞行·日志_现场修复包/java/SHA256SUMS` | 按新内容重算 |

Nacos 模式清单（华为/阿里）不放业务键，schema 与开关仍在 Nacos 的 `ruilog-application.yaml` 里；只有 env 模式模板需要写进 ConfigMap —— 这是两种模式的既有分工，本轮没改。

## 顺带修的两处代码问题

1. **schema 只对 `DB_FLAVOR=gaussdb` 生效**：`currentSchema` 原来只在 gaussdb 分支拼进 URL，PolarDB PG 配了 `DB_SCHEMA` 会启动即失败（`current_schema=public 与配置不一致`）。已改为"只要显式配了 schema 就带上 currentSchema"，不分 flavor；新增 `JdbcUrlSchemaTest` 4 例（gaussdb 生效、polardb 生效、不配不塞、优先级 `<FLAVOR>_SCHEMA > DB_SCHEMA > GAUSSDB_SCHEMA`）。
2. **版本号写死**：`AuthController` / `AiController` 的根路径返回 `0.2.0` / `0.1.0`，改为 `RUILOG_VERSION`（缺省 `0.2.2`）。

## 测试

`mvn -B -o test`（容器内，带 `RUILOG_IT_JDBC` 真库）：**130 执行 / 130 通过 / 0 失败 / 0 跳过**，比上一轮 126 多 4 例（`JdbcUrlSchemaTest`）。

## k8s 实跑（namespace `ruilog-verify`，已删除）

环境：`CONFIG_SOURCE=env`，`DB_FLAVOR=polardb`、`DB_DIALECT=postgres`，库为本地 `ruilog-db`（PG 16），`DB_SCHEMA=ruilog_verify`，`SEARCH_URL` 留空（跳过 ES 检查），`MQ_CONSUMER_ENABLED=0`。

| 检查项 | 结果 |
|---|---|
| 4 个 Pod 就绪 | auth / system / ingest / web 全部 1/1 Running |
| `/health/ready` | `status=ok`，`schema=ruilog_verify`，`upsertPath=NATIVE`，`jsonMode=jsonb`，`costMs=15.1` |
| 能力快照 | `on_conflict/returning/index_if_not_exists/jsonb/json` 均 SUPPORTED，`on_duplicate_key` UNSUPPORTED（PG 口径正确） |
| schema 生效 | 全部 18 张表建在 `ruilog_verify`，`public` 无新增 |
| 管理员登录 | `POST /login` → `ok:true`，返回 JWT |
| 新增数据源 | `POST /sources` → **201**，且 `ruilog_verify.data_sources` 有对应行（验证写-回查不再是"201 但没落库"） |
| 网关 | `/` → 200（index.html），`/api/auth/tenants` → 200（initContainer 渲染 nginx 配置后反代正常） |

## 限制与遗留

- 本地没有 GaussDB 内核；`gsjdbc4` 连 PG 16 在认证阶段就失败（`Connect failed after trying sslMode`），所以 **GaussDB 驱动链路只能在现场库验证**，本地是用 PG 驱动跑通基线 + 单测覆盖两档语义。
- 本地未起 ES/Redis/MQ：system-service 的 ILM、租户索引任务持续告警，属预期；`/health/ready` 在 `SEARCH_URL` 为空时跳过 ES 检查。
- 反向用例：把库端口指到 5433，Pod 直接 CrashLoop（Hikari fail-fast + 启动期 schema 校验），不是 0/1 挂着。现场排障看到 CrashLoop 要看容器日志而不是等就绪超时。
- `deploy/release/render-manifests.py` 与仓库里的三份清单已漂移（重跑会删掉 ingest-consumer 拆分、`INGEST_ROLE`、Nacos 清单里的 `DB_FLAVOR/DB_DIALECT`、`/health/ready` 探针），本轮全部手改，未重生成。
- 现场修复包 `GAUSSDB_SCHEMA` 暂填 `test1`，需现场 DBA 确认；库里 `public` 无建表权限，这个值必须是真的 schema 名，否则启动即失败并给出 `current_schema=... 与配置 ... 不一致` 的报错。