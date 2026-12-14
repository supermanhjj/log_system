# GaussDB 兼容改造 —— 第三轮复审整改说明（02417a2 之后）

- 整改基线：`02417a2`（第二轮复审通过项 115 例全绿）
- 本轮范围：Codex 复核文档 `GaussDB兼容改造_02417a2复核.md` 的 3 项 P0 + 7 项 P1 + 6 类补充测试
- 本轮不做：镜像重建、整体交付包重打（等复审结论）

## 一、P0 整改

### P0-1 并发冲突后重试 UPDATE，杜绝静默丢更新

`RuiLogJdbcTemplate.upsertUpdate` 原来在 `recoverFromConflict(..., () -> 0)` 里固定返回 0，DO UPDATE 遇到"UPDATE 未命中 → INSERT 撞键"时会把本次更新吞掉。

现在：

- 冲突恢复后**真的重试 UPDATE**，用 `exec(con, up.updateStatement(args, false))` 执行并取影响行数；
- 影响行数不等于 1 时抛 `SQLException`（"唯一冲突恢复后重试 UPDATE 影响 N 行"），不再当成功；
- `upsertRows` 的重试回调同样改为"重跑 UPDATE…RETURNING，读不到行就抛"；
- `DO NOTHING` 撞冲突仍按语义返回 null，但 `upsertUpdate` 显式把 null 折成 0，避免拆箱 NPE。

影响调用点：AlarmController 告警状态、TenantController 配额、平台健康事件、AlarmBootstrap 规则迁移。

### P0-2 writeThenLookup 补保存点与完整冲突恢复

`writeThenLookup` 原来直接 UPDATE → INSERT（冲突只做判定，不恢复事务）→ 同事务 SELECT 回查，存在两个问题：INSERT 冲突留下 aborted 事务；回查可能把竞争方数据当成本次结果。

现在：

1. UPDATE（无 RETURNING）命中即进入回查；
2. 未命中先 `setSavepoint()` 再 INSERT；
3. INSERT 撞唯一键走统一的 `recoverFromConflict`：回滚保存点 → 判定冲突是否属于目标约束 → 重试 UPDATE 并核对行数（≠1 抛错）；
4. 恢复后在同一条连接、同一事务内按冲突键回查。

`RETURNING` 不可用时的整条链路由这一处兜住，包括首次新增数据源。

### P0-3 alarm 事件状态迁移事务化

`AlarmBootstrap.rekeyEventStates` 改为 `jdbc.inTransaction(...)`：

- 读源行 → 写目标行（UPSERT）→ 删除源行，三步同一事务；
- 目标写入影响行数 ≠ 1 时抛 `IllegalStateException`，整笔回滚，源记录保留，下次启动继续迁移；
- 为此在 `RuiLogJdbcTemplate` 增加 `inTransaction(Supplier<T>)`（`DataSourceTransactionManager` 绑定线程连接，模板调用自动复用）。
- `AlarmBootstrap` 字段类型由 `JdbcTemplate` 改为 `RuiLogJdbcTemplate`（Bean 类型由 `RuiLogDataSourceConfig` 提供，注入不受影响）。

同时补 `withTransaction` 的外层事务语义：无外层事务时自开自提交；**有外层事务时在入口设保存点，失败回滚到入口**，不再把外层事务打成 aborted。

## 二、P1 整改

| 项 | 处理 |
| --- | --- |
| P1-4 JSONB 全链路 | `AgentBootstrap`（agents / agent_commands / log_collectors）、`DashboardsBootstrap`、`AiBootstrap` 的建表 DDL 全部改为 `JsonCodec.ddl(...)` 模板（`{{jsonObj}}` / `{{jsonArr}}`）；`MonitorService` 的 `tenant_allow @> ?::jsonb` 改为取回后在 Java 侧判断，去掉 JSONB 专有运算符；离线 SQL 头注明 jsonb→json 的替换命令，自检脚本新增第 10 段输出内核可用的 JSON 档位 |
| P1-5 三档能力选择 | `DbCapabilities` 新增 `JSON` 探针；`jsonMode()` 按 jsonb → json → text 逐档回落；显式配置非法值时告警并回落到自检；`JsonColumns.verify` 仍只核对不修改，绝不自动改列类型 |
| P1-6 UNKNOWN 降级 RETURNING | `returningUsable()`：GaussDB 上 UNKNOWN 按"不可用"（走回查），原生 PG 仍按可用；新增 `GAUSSDB_RETURNING_MODE=auto|native|lookup`；`returning(sql)` 在 GaussDB + 不可用时也拆 `RETURNING`，普通 INSERT / UPDATE / DELETE 都走"先写后查"；回查列名按方言引用（PG 用双引号，不再用反引号） |
| P1-7 索引同名异义 | `executeIndexDdl` 先比对 `pg_get_indexdef`（表名 + 列 + 唯一性）；**存在同名但定义不同 → 抛 `IllegalStateException` 并打印库里现有定义**；并发撞重复对象时再比对一次，仍不一致同样报错；`update()` 中的建索引语句也改走 `executeIndexDdl`，不再被 `executeDdl` 兜成"已存在" |
| P1-8 告警批次并发 | `episodeStart` 改为"确保行存在（DO NOTHING）→ 单条原子 UPDATE（`CASE WHEN last_seen < 阈值 THEN now ELSE episode_start END` + `last_seen = now`）→ 读回批次起点"，行锁保证多副本串行；批次表不可用时按间隔向下取整生成批次号，多副本取值一致，由 `(user,event,occurrence)` 唯一键兜底去重 |
| P1-9 就绪接入 | `BootstrapState` 新增服务级状态：`markServiceOk` / `markServiceFailed` / `degrade` / `serviceFailed()` / `services()`；`ReadyController` 在任一服务自报硬失败时返回 503，可选步骤失败只把 `status` 标成 `degraded`；`DbInitializer` 拆分必需步骤（建表、租户、角色、管理员、参数、配额）与可选步骤（历史清理、列类型核对）；`IngestSchema` 的 `seedParsers`（默认解析规则 + 流水线）改为 `mustStep`，失败即 `BootstrapState.markFailed("seedData")` 摘流 |
| P1-10 驱动来源与 Nacos 残留 | `checkDriverConsistency` 增加：Nacos/环境显式声明的驱动类必须与 URL 协议推导结果一致，否则启动失败；日志记录实际加载的驱动类与 jar 文件名。华为模板删掉 `merge` 说明，华为/阿里模板均补 `GAUSSDB_RETURNING_MODE` |

## 三、补充测试（新增 11 例）

| 测试 | 覆盖点 |
| --- | --- |
| `ThirdRoundConflictPgTest.concurrentUpsertOnSameKey` | 8 线程 × 10 轮写同一主键：无异常、每次返回 1、最终仅一行 |
| `ThirdRoundConflictPgTest.concurrentInsertWithLookupReturning` | 强制 `RETURNING=lookup` 下两线程并发插同一业务键：不空返回、不重复 |
| `ThirdRoundConflictPgTest.conflictOnOtherUniqueKeyIsRejected` | 撞非目标唯一约束必须报错，且不落库、不改原行 |
| `ThirdRoundConflictPgTest.outerTransactionSurvivesConflict` | 外层事务内冲突失败后事务仍可用，外层提交内容正确落库 |
| `ThirdRoundConflictPgTest.conservativeInitWithoutProbe` | 能力探测关闭（等价无 TEMP 权限）：JSON 降到 json、RETURNING 走回查，建表 + 连续 UPSERT 正常 |
| `ThirdRoundConflictPgTest.sameIndexNameDifferentDefinitionFails` | 同名异义索引必须报错（`INDEX_MODE=fallback` 路径） |
| `BootstrapStateTest`（2 例） | 硬失败 → `serviceFailed`；可选失败 → 仅 degraded |
| `NotificationIngestPgTest`（2 例） | 直调 `NotificationService.ingest`：重复评估只落一条；6 副本并发只落一条 |
| `PipelineSeedPgTest` | 直调 `PipelineStore.seedDefaults`：默认解析规则/流水线幂等，parser 关联完整 |

测试 schema 一律随机命名（`ruilog_t3_*` / `ruilog_alarm_*` / `ruilog_pipe_*`），建表前先核对 `current_schema()`，结束只 DROP 本 schema。为在模块内跑真库测试，`ruilog-alarm-service`、`ruilog-ingest-service` 的 pom 增加 test 作用域 `org.postgresql:postgresql`（不进镜像）。

## 四、测试结果

执行命令：

```
docker run --rm -e RUILOG_IT_JDBC="jdbc:postgresql://host.docker.internal:5432/logdb?currentSchema=ruilog_it" \
  -v "$PWD":/src -v "$HOME/.m2":/root/.m2 -w /src maven:3.9-eclipse-temurin-17 mvn -B -o test
```

| 模块 | 执行 | 通过 | 失败 | 跳过 |
| --- | --- | --- | --- | --- |
| ruilog-common | 57 | 57 | 0 | 0 |
| ruilog-system-service | 13 | 13 | 0 | 0 |
| ruilog-ingest-service | 26 | 26 | 0 | 0 |
| ruilog-search-service | 5 | 5 | 0 | 0 |
| ruilog-alarm-service | 12 | 12 | 0 | 0 |
| ruilog-ai-service | 9 | 9 | 0 | 0 |
| ruilog-agent-service | 4 | 4 | 0 | 0 |
| ruilog-auth-service / ruilog-dashboard-service | 0 | 0 | 0 | 0 |
| **合计** | **126** | **126** | **0** | **0** |

- 相对第二轮 115 例：新增 11 例，无删除、无跳过。
- 真库为 `postgres:16-alpine`（`ruilog-db`），`RUILOG_IT_JDBC` 指向该实例；GaussDB 侧行为通过 `DB_DIALECT=gaussdb` + 能力开关组合模拟（原生 PG 内核 + 强制 fallback/lookup）。
- 测试数据已清理：`SELECT nspname FROM pg_namespace WHERE nspname LIKE 'ruilog%'` 返回空，无残留 schema。

## 五、已知取舍与仍待确认

1. **MERGE 仍不实现**：复审要求"未实现的模式禁止对外宣称已支持"，因此外部只暴露 `auto|native|duplicate|fallback`，`merge` 仅作历史配置兼容解析（落到 auto），不宣称支持。
2. **已建表的 JSON 列类型不自动修改**：现场表可能已有数据，改列类型属运维动作，平台只 WARN 提示；`GAUSSDB_JSON_MODE` 更换后需要 DBA 按手册处理。
3. **GaussDB 真机未在本轮复跑**：本机只有 PG 容器，`2.23.T6` 现场实例不可达；本轮验证靠"PG 内核 + 强制降级开关 + 无探针"三条组合路径，真机建议保留 `deploy/init/gaussdb/gaussdb-compat-check.sql` 复核。
4. 镜像与整体交付包按用户要求暂不重建，等 Codex 复审结论后再定。