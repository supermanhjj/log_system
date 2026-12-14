# GaussDB 兼容改造复审与验收清单

2026-12-14 · feat/java-ruilog · c7ef709 之后的本地工作区，含尚未加入 Git 的源码。行号以本次快照为准。静态审查，未编译、未跑服务或数据库。以下验收项均需后续验证。

**建议暂缓全量发布。** 华为云测试库此前明确拒绝 ON CONFLICT，默认 auto 在探测为不支持或未知时都会进入 TWO_STEP。原有 tenants、storage_config 和 platform_health_events 三条报错 SQL 均有简单 VALUES 改写路径，不能据此认定平台完成兼容。无权创建临时表时也会走下列问题路径。

## P0 · 进入现场业务灰度前修复

### 01　默认规则初始化、流水线和站内通知仍会失败

- UpsertStatement.java 76–85 显式拒绝 INSERT SELECT。RuiLogJdbcTemplate.java 68–86、121–126 将这类语句送进同一解析器。
- PipelineStore.java 111–113、165–167、189–191、214–216，AlarmBootstrap.java 417–421，NotificationService.java 154–163 的六处业务语句仍在。其中通知 SQL 在运行时拼接。
- IngestSchema.java 103–122 中，seedDefaults 首处 INSERT SELECT 抛错后，后续规则及 ingest_security_audit 建表跳过。外层只记日志。IngestBootstrap.java 64–73 继续启动，ReadyController.java 98–120 数据库项检查连接，无法反映这次初始化失败。
- **整改** 为这六条实现显式的 GaussDB 分支，保留原生 PG 和 MySQL 语义。注意通知一次可匹配多个用户，迁移状态必须确认目标写入后再删源记录。必需的初始化失败时就绪返回 503，禁止按正常状态继续处理。
- **验收** 从空库和半初始化库各启动两次，验证默认规则、审计表、流水线保存、告警迁移、多用户通知和重复投递去重。

### 02　首次新增数据源可能返回 201，实际没有插入

- IngestController.java 953–964、987–1006 调用 insertReturningId。RuiLogJdbcTemplate.java 130–136、448–452 先调用 queryForObject 执行 UPDATE RETURNING。新键匹配 0 行时会抛 EmptyResultDataAccessException，无法到达后续 INSERT。IngestDb.java 38–43 将异常转成 null，控制器仍返回 ok=true。Spring 行为见 [JdbcTemplate](https://github.com/spring-projects/spring-framework/blob/v6.1.6/spring-jdbc/src/main/java/org/springframework/jdbc/core/JdbcTemplate.java) 和 [DataAccessUtils](https://github.com/spring-projects/spring-framework/blob/v6.1.6/spring-tx/src/main/java/org/springframework/dao/support/DataAccessUtils.java#L174-L182)。
- **整改** 中间 UPDATE 使用可返回零行的查询，区分无行、返回列为 NULL 和多行。整个写入完成后再按调用方要求转换结果。接口缺失 ID 不得报创建成功。
- **验收** 新键返回非空 ID，数据库有一行。再次提交同键返回相同 ID，字段更新。增加 queryForMap、标量和列表三种入口测试。

### 03　两步法没有保证事务恢复，冲突目标未知时可能误报成功

- RuiLogJdbcTemplate.java 80–117、121–144 多次调用 super，未建立统一事务或保存点。无外部事务时没有原子性保证。已有事务时，唯一冲突使事务失败后，直接捕获异常再 UPDATE 可能继续失败。
- UniqueConstraintIndex.java 61–101 可能返回 null，按表名缓存和查询，未限定 schema。对于显式目标，调用方仅在 FALSE 时抛出，未知也可能当作 DO NOTHING 成功。无目标 DO NOTHING 需要单独保留原语义。
- **整改** 在同一事务连接中执行，插入前设置保存点，冲突后恢复事务再检查目标。优先使用结构化约束信息，按数据源、schema、表限定元数据，无法确认目标时禁止静默成功。重试一次后检查实际行数。
- **验收** 两连接并发写同键、不同唯一约束冲突、外层事务后续写入和回滚、同名跨 schema 表、元数据不可读，均核对实际数据和返回值。

### 04　能力探针可能误判，探测没有全部回滚

- DbCapabilities.java 190–235 建 TEMP 表后归还连接，每个探针重新借连接并开启自动提交。不同物理连接不共享临时表。241–259 将表不存在的 42P01 判为 UNSUPPORTED。没有显式回滚或删除临时表，静态结果会延续到进程重启。
- **整改** 每项探测的建表和验证使用同一物理连接，独立事务回滚或用保存点隔离失败，结束清理。区分探针对象不可见、无权限与语法不支持。实际触发重复行，分别验证 DO NOTHING、DO UPDATE、RETURNING 和 JSONB 运算。
- **验收** 多连接池、禁 TEMP、关闭探针、探针中途失败、原生和不支持语法分别验证。检查业务表无变更，复用连接时无探针对象残留。

## P1 · 对应功能交付前修复

|编号|证据和实际影响|整改与验收|
|---|---|---|
|05 告警参数错位|NotificationService.java 197–211 有四个 VALUES 参数和一个 SET 中的阈值。UpsertStatement.java 142–153、240–263 只跟踪插入值与 EXCLUDED。生成 UPDATE 有六个占位符却只收集五个参数，INSERT 仍收到原始五个参数。失败后返回当前时间，告警分批失效。|为这条语句建立专门执行计划，单独排列两条 SQL 的参数。验证首次、间隔内、超时后及并发批次。|
|06 开关与执行不一致|DbCapabilities.java 120–173、201–210 声明 MERGE、RETURNING、索引策略。JdbcTemplate 仅对 DUPLICATE 特判，merge 实际落入两步法。RETURNING 探测结果和 indexIfNotExistsUsable 没有接入执行。索引存在只核名称。|移除未实现选项或完整实现。禁 RETURNING 时按稳定键同事务回查。验证同名不同定义索引不能被当作成功。健康信息记录实际路径。|
|07 JSON 兼容未完成|SystemSchema.java 79、93 和 PipelineStore.java 36 仍固定 JSONB。DbDialect.java 128 只能处理部分 SQL，拆分后的 UPSERT 直接执行，保留 ::jsonb。自检只验证建列。|统一建表、参数绑定和查询。校验配置枚举及现有列类型。用确实不支持 JSONB 的环境验证空库和既有库，禁止探测失败时自动改已有列。|
|08 驱动、Schema 与离线 SQL|docker-entrypoint.sh 39–42 双空仍回退 PG，未区分 Nacos。RuiLogDataSourceConfig.java 59–77 对 NULL 和 SQLException 放行，PG 也被强制校验默认 public。未见容器和 Nacos 驱动一致性判断。0.2.1 包 init/sql/ruilog-schema-pgcompat.sql 22 起仍指定 public。|云模式缺值及配置不一致时阻断。GaussDB 无有效 schema 时停止业务初始化，避免影响原 PG 搜索路径。离线和应用建表要落在同一 schema。|
|09 ACK 角色遗漏|仓库 ruilog-ack-nacos-startup.yaml 414–421 未给 ingest-service 指定 INGEST_ROLE，497 给消费实例指定了 consumer。阿里 Nacos 74 默认开启 MQ 消费，MqConsumer.java 80–93 使接入端也消费。0.2.1 包已指定角色，仓库清单仍有差异。|仓库接入实例补 INGEST_ROLE=ingest，消费实例保留 consumer。核验仅专用消费实例订阅。同组额外消费者并不必然造成重复投递。|
|10 DDL 与探针隔离|IngestDb.java 34–35 将建表也送到 update，绕开 executeDdl。RuiLogJdbcTemplate.java 202–223 又对原生 PG 额外借连接执行 DDL。DbCapabilities.ensure 在所有方言启动时执行，MySQL 也会尝试 TEMP 语法。|统一 DDL 入口，保留已有事务边界和原生 PG、MySQL 行为，GaussDB 专属探测限定方言。回归两个接入角色同时初始化以及小连接池场景。|

## 合并前检查

- 本地现有 Surefire 报告显示 UpsertStatementTest 7 项、UpsertWhitelistTest 1 项，TwoStepUpsertPgTest 0 项。后者第 40 行在未提供环境变量时会跳过，不能视为真库通过。测试虽创建 ruilog_it，但代码没有强制选择该 schema，测试表应先隔离并确认连接实际 schema。
- UpsertWhitelistTest.java 67–88 扫描字面量哈希，包含动态 SQL 片段。登记不代表执行成功。补齐以上真实调用链，尤其是无探测权限、queryForObject 空结果及告警第五个参数。
- 仓库和 0.2.1 包的两云清单均有 10 个 Deployment，9 个后端继承共享驱动配置。当前瑞行·日志_现场修复包/java 下启动 YAML 与 SHA256SUMS 不符。0.2.1 包 init/gaussdb/gaussdb-compat-check.sql 仍写接库前必须执行，交付前同步改为可选诊断。
- 工作区新增的 6 个公共类、3 个测试类和 SQL 基线尚未纳入 Git。提交时核对完整文件列表，从干净检出验证构建。此次没有更改源码、配置、校验值或交付包。
