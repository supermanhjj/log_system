# GaussDB 兼容改造复核 · 02417a2

2026-12-14　对照 c7ef709、第二轮整改说明和工作区现存 Surefire XML。静态复核，未运行服务、容器或测试，未访问测试库。行号对应 02417a2。

**结论**　建议保留当前改造，先修复并发写入和测试隔离问题，再进行华为云全链路验收。原先三条现场 SQL 有改写路径，尚未取得 GaussDB 2.23.T6 实例执行结果。

## 1. 先修复的两条写入路径

### P0　无 RETURNING 的并发更新会丢失本次变更

[RuiLogJdbcTemplate.java 107–132](../ruilog-common/src/main/java/com/nari/ruilog/common/db/RuiLogJdbcTemplate.java#L107) 在 UPDATE 命中 0 行、INSERT 撞目标唯一键后，传给 recoverFromConflict 的重试动作固定为 `() -> 0`。第 193–197 行区分了 DO NOTHING 和 DO UPDATE，但后者执行的回调也只返回 0。事务可成功提交，调用方的更新没有执行。

- 可触发业务包括 AlarmController.java 853–863 的告警状态，TenantController.java 207–213 的配额，以及平台健康事件。更严重的是 AlarmBootstrap.java 417–433 的迁移没核对目标影响行数就删除源记录。源状态可能没有复制到目标。
- 在保存点恢复并确认目标后，对 DO UPDATE 重新执行已生成的 UPDATE，核验恰好一行，未命中则回滚并报告。DO NOTHING 继续返回 0。迁移的读源、写目标、确认和删源应处在同一事务，并防止并发覆盖源的新状态。
- 验收用两个连接、相同新键、不同业务值。A 先更新未命中，B 插入并提交，A 再插入撞键。断言 A 返回 1 且最终为 A 的更新值，非目标冲突必须抛错。显式控制交错顺序，仅用相同参数重复写无法证明重试生效。

### P0　禁用 RETURNING 的冲突路径绕过保存点恢复

[RuiLogJdbcTemplate.java 201–218](../ruilog-common/src/main/java/com/nari/ruilog/common/db/RuiLogJdbcTemplate.java#L201) 的 writeThenLookup 在 INSERT 前未设保存点。失败后在原事务内查询约束，未知归属仍可能放行，随后直接 SELECT，没有补做 UPDATE。可能出现事务失败，或查到竞争方的数据并当成本次成功。

- 复用同一个事务内的写入、回滚、冲突归属校验及更新重试逻辑，再回查。外层事务场景要有本方法入口的保存点或清晰的整笔回滚约定，230–274 行目前仅在自开事务时主动回滚。
- 强制让 RETURNING 探针返回 UNSUPPORTED，重复上一项交错，核对返回主键与最终字段。增加外层事务、非目标冲突、元数据不可读和异常回滚断言。

## 2. 对照原十项的验收结果

|原编号|复核结果|证据与追补要求|
|---|---|---|
|P0-01|主要 SQL 已改，就绪仍有缺口|六处 SELECT 型写入已拆分。IngestSchema 39–52、147–155 对建表失败做标记，种子失败仍 markOk。system 的 DbInitializer 98–102 只修改自身 ready，ReadyController 84–89 只检查公共 BootstrapState.failed()。按服务声明必需步骤，模拟租户初始化失败，连接正常时也应 503。可选规则失败至少显示降级。|
|P0-02|原零行故障已修|先按列表执行再整形，控制器防空 ID。PG 模拟覆盖首建及二次保存。无 RETURNING 的竞争见第 1 节。|
|P0-03|未关闭|主路径已同连接，约束查询已限定 schema。两个并发分支仍有缺陷，见第 1 节。|
|P0-04|探针连接问题已修，未知能力处理仍有限|DbCapabilities 179–222 单连接、保存点、最终回滚。无 TEMP 时 ON CONFLICT 走两步，但 150–173 对未知 RETURNING、JSONB、索引语法仍假设可用。仅探测 INSERT RETURNING，不能推导 UPDATE RETURNING。探测未按方言限定。|
|P1-05|旧占位符问题已修，告警并发仍有风险|NotificationService 185–223 两个副本可同时读到过期 last_seen，用不同 now 无条件更新并分别产生 occurrence，绕开通知唯一键。异常也直接返回 now。建议条件更新并复读胜出值或事务锁行，验证跨阈值并发只产生一批通知。|
|P1-06|未关闭|RuiLogJdbcTemplate 417–482 定义不匹配后仍尝试建索引，重复对象错误直接视为成功，部分语法错误也只告警。未核对目标表，两侧列格式归一不一致。已有索引不符应报错，竞争建索引后重新核验。update 656–659 不经 executeIndexDdl。普通 RETURNING 适配 807–812 只识别 MySQL，GaussDB 的 lookup 只覆盖部分 UPSERT。|
|P1-07|未关闭|SystemSchema 和 ingest 等已有动态定义。AgentBootstrap 42–47、75、94，DashboardsBootstrap 45，AiBootstrap 114、140 仍有固定 JSONB。GaussDB runDdl 522–525 原样执行。MonitorService 1173 仍依赖 JSONB 包含运算。DbCapabilities 155–163 自动只选 JSONB 或 JSON，未验证 JSON 也未自动选择 TEXT。离线 schema 仍有 jsonb。需按服务在空库、既有列和降级模式回归。|
|P1-08|部分完成|显式 schema 校验与双空拦截已实现。RuiLogDataSourceConfig 100–124 只校验有效配置与 URL 及类名，标准 PG 与 gsjdbc4 都可用 org.postgresql.Driver。需比对容器选定驱动和 Nacos 最终配置，记录实际驱动 JAR。离线脚本需手改 search_path。华为 Nacos 模板 39 仍列 merge，当前实现会回落 auto。|
|P1-09|已修|实解析仓库 ACK、CCE 两套 YAML，接入和消费角色分别为 ingest、consumer。|
|P1-10|主要分流已修|update 的 DDL 已收口，原生 PG 常规 DDL 不额外借连接。索引入口差异见 P1-06。建议仅 GaussDB 运行这些专用探针。|

## 3. 测试报告与补测

当前七个模块共 27 份 Surefire XML。common 49、system 13、ingest 25、search 5、alarm 10、ai 9、agent 4，共 115，失败、错误和跳过均为 0。包含 BusinessSqlPgTest 5、TwoStepUpsertPgTest 6、DbCapabilitiesProbeTest 3。未看到 auth、dashboard 的本轮 XML。已有文件不能独立确认数据库版本、库内清理结果或现场行为。

- BusinessSqlPgTest.java 190–209 的八线程使用相同字段值及 RETURNING id，断言 ID 有效和只留一行。补无 RETURNING 更新和强制 lookup 两组，断言真正提交的业务值。215、260 行为测试类自写的告警和流水线实现，应补生产方法集成测试。
- **共享库重跑前先修测试隔离**。BusinessSqlPgTest 38–52、130–136 和 TwoStepUpsertPgTest 49–57、79–86 会复用固定名称 schema 并在清理时级联删除。后者还依赖 URL 的 currentSchema，未指定时可能操作默认 schema 的同名表。使用独立临时库或随机专属 schema，创建失败不得复用，核验当前 schema 后仅清理本次创建的对象。
- 现场推荐顺序为数据库初始化与二次启动、非默认 schema、无 TEMP 权限、并发写入、告警通知、Agent 与看板，最后验证 ActiveMQ 到 ES8。无需为此部署 Flink 或 ClickHouse。
