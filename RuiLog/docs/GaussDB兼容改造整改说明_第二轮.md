# GaussDB 兼容改造 · 第二轮复审整改说明

对应文档：`RuiLog/docs/GaussDB兼容改造复审与验收清单.md`（4 P0 + 6 P1）。
本轮只改代码与文档，**未重新打包、未构建镜像**；版本号仍按既定 0.2.2。

## 测试结果（真库 PostgreSQL 16 + 强制两步法）

命令：

```bash
docker run --rm -e RUILOG_IT_JDBC="jdbc:postgresql://host.docker.internal:5432/logdb?currentSchema=ruilog_it" \
  -v "$PWD":/src -v "$HOME/.m2":/root/.m2 -w /src maven:3.9-eclipse-temurin-17 mvn -B -o test
```

执行 115 / 通过 115 / 失败 0 / 跳过 0：

| 模块 | 用例数 |
|---|---|
| ruilog-common | 49 |
| ruilog-system-service | 13 |
| ruilog-ingest-service | 25 |
| ruilog-search-service | 5 |
| ruilog-alarm-service | 10 |
| ruilog-ai-service | 9 |
| ruilog-agent-service | 4 |

测试后 `pg_namespace` 中 `ruilog%` 剩余 0 个，无残留 schema/表。

## P0

**P0-01 六处 INSERT…SELECT…ON CONFLICT**

- `PipelineStore.upsertPipeline`：先 `SELECT id FROM log_parsers WHERE code=?` 取 parser_id，再走 `VALUES` 形式 UPSERT；解析器不存在仍抛 `IllegalArgumentException`（原语义保留）。
- `PipelineStore.seedDefaults` 三条种子流水线：抽出 `seedPipeline()`，同样先解析 parser_id 再 `INSERT … VALUES … ON CONFLICT DO NOTHING`；解析器缺失时抛 `IllegalStateException`（属初始化失败，不再静默）。
- `PipelineStore` 里 `mapping->>'@timestamp'` 的定点迁移改为 Java 侧读-判-写（`migrateTimestampMapping`），TEXT 列也能跑。
- `AlarmBootstrap.rekeyEventStates`：先 SELECT 源行，再按 VALUES 写目标行。
- `NotificationService` 通知 fanout：先查目标租户下的启用用户，再逐条 `INSERT … VALUES … ON CONFLICT (user_id,event_id,occurrence) DO NOTHING`。
- `IngestSchema.init()` 拆成 `createTables()`（硬前置，失败抛错并 `BootstrapState.markFailed`）与 `seedData()`（逐步 `step()` 包裹，失败只 warn）；`ingest_security_audit` 建表前移到种子之前；`ReadyController` 读 `BootstrapState`，failed 直接 503。
- 新增守卫测试 `UpsertWhitelistTest.noInsertSelectUpsert`：`src/main` 里再出现 `INSERT…SELECT…ON CONFLICT` 直接失败。

**P0-02 返回语义**

- `RuiLogJdbcTemplate` 查询路径改为「先 `upsertRows` 再整形」，零行抛 `EmptyResultDataAccessException`，多行抛 `IncorrectResultSizeDataAccessException`。
- `IngestDb.insertReturningId` 不再把异常转 null，改为抛 `IllegalStateException`；`IngestController.createSource` 增加 `id == null` 兜底 500，不再 201 谎报成功。
- 修复 `UpsertStatement.insertStatement()` 只造空参数数组的问题，新增 `insertStatement(Object[] all[, boolean])`，按 VALUES 顺序取参。

**P0-03 两步法事务与约束判定**

- `withTransaction`：无外层事务时自开自提交，有外层用 `DataSourceUtils.getConnection` + 保存点，异常统一回滚。
- `recoverFromConflict`：非唯一冲突直接抛；回滚保存点后调 `UniqueConstraintIndex.matches`；`FALSE` 抛原异常；`null` 且有冲突目标抛「拒绝静默成功」；`DO NOTHING` 返回 null，调用方按 0 计数（已修空值拆箱）。
- `UniqueConstraintIndex` 全部改为 Connection 版：同连接、按 `schema.table` 缓存、`pg_namespace` 过滤、23505/1062 判定。

**P0-04 能力探针**

- `DbCapabilities.probe` 重写：一条连接、一个事务、每条探针前设保存点、结束统一 rollback；建临时表失败 → 全部 UNKNOWN，绝不判 UNSUPPORTED。
- `classify` 去掉 `42P01` 的"不支持"归类（改为 UNKNOWN），并区分权限/连接/事务类 SQLState。
- 删除 `MERGE` 能力项（未实现，不再对外声明）；新增 `returningUsable()`、`indexIfNotExistsUsable()`；`describe()` 输出的是实际执行路径。
- 新增 `DbCapabilitiesProbeTest`（3 例，代理连接）：无 TEMP 权限、语法不支持、42P01 三种场景。

## P1

- **P1-05** `episodeStart` 改为 Java 侧读-判-写（SELECT → INSERT DO NOTHING → 复读 → UPDATE），彻底去掉带独立阈值占位符的 CASE UPDATE；`UpsertStatement` 的 SET 裸占位符支持保留并有专门用例。
- **P1-06** `execute()` 新增 `executeIndexDdl`：`INDEX_MODE=auto` 时按能力走；不支持 `IF NOT EXISTS` 时先比对 `pg_get_indexdef`（列 + 唯一性）再建不带 IF NOT EXISTS 的语句，同名但定义不同不会被当成"已建好"。`MERGE` 已移除。
- **P1-07** `PipelineStore`（log_parsers/log_pipelines/log_collectors）、`IngestSchema`（data_sources/ingest_settings）、`SystemSchema.ddl()`（audit_log.detail、system_params.options）统一走 `JsonCodec`；`SystemSchema.DDL` 常量改为 `ddl()` 方法，避免类加载时写死 JSONB；新增 `JsonColumns.verify` 只核对不修改，类型不一致记 WARN。
- **P1-08** `RuiLogDataSourceConfig.verifySchema` 仅在显式配置 schema 时强校验，读不到 `current_schema()` 直接失败；新增 `checkDriverConsistency`（URL 协议 vs DB_FLAVOR/DB_DIALECT、驱动类是否在镜像内），日志脱敏。`docker-entrypoint.sh` 双空不再回落 PG，必须 `DB_LOCAL_DEV=1` 才允许。离线脚本：`deploy/init/gaussdb/gaussdb-compat-check.sql` 按新的最低前提重写（schema 权限/TEMP/JSON/RETURNING/保存点/索引/advisory lock），`deploy/init/sql/ruilog-schema-pgcompat.sql` 去掉写死的 `public.` 前缀，改由文件头 `SET search_path` 控制。
- **P1-09** `ruilog-ack-nacos-startup.yaml` 的 ingest-service 补 `INGEST_ROLE=ingest`。
- **P1-10** `RuiLogJdbcTemplate.update()` 把 DDL 统一路由到 `executeDdl`（`IngestDb.exec` 不再绕开）；`executeDdl` 只对 GaussDB 走 advisory lock + 额外连接，原生 PG 保持原路径；TEMP 探测只在能力自检里做一次。

## 测试补充

- `BusinessSqlPgTest`（5 例，真库、强制两步法）：首次新增数据源返回主键、二次保存走更新且主键不变、8 线程并发新增同一数据源只留一行、告警批次间隔内稳定/超间隔新批次、默认流水线初始化幂等。
- `DbCapabilitiesProbeTest`（3 例）：无 TEMP 权限、语法不支持、对象不可见。
- `UpsertWhitelistTest`（2 例）：基线登记 + INSERT…SELECT 守卫；基线已按本轮 SQL 变化重新生成（41 条）。
- `TwoStepUpsertPgTest`（6 例）：新增 JSON 降级用例断言放宽为 `"k":\s*2`（json 不做空白归一化）。

## 已知取舍

- JSON 降级到 `JSON` 时，`?::jsonb` 改写为 `?::json`（pgjdbc 传 String 不转型会被当 varchar 拒掉）；TEXT 模式仍去掉转型。
- 已建表列类型与 `GAUSSDB_JSON_MODE` 不一致时只告警，不自动改列（运维动作）。
- `MERGE` 不实现，后续如现场确需再说。