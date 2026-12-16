# GaussDB 第三轮整改复核 · 0a758dc

2026-12-14　对比 02417a2..0a758dc 共 27 个变更文件，核对第三轮整改说明、相关生产调用链、测试源码和已有 Surefire XML。静态审查，未启动容器或连接数据库。

**建议暂缓带历史数据的升级和正式交付。** 上轮两个并发写入缺陷已在代码中修复。仍需防止迁移选错目标、误删并发写入，以及规则未初始化时启动消费者。可以先在独立空库验收 system-service。

## 已核实的进展

- RuiLogJdbcTemplate.java 115–139、216–236、250–305 已在两条路径恢复保存点，重试 UPDATE 并检查影响行数。外层事务失败时回滚到入口保存点。
- AlarmBootstrap.java 419–442 通过 inTransaction 执行状态迁移，目标写入抛错时可以回滚。下文 01、02 是该事务之外的目标选择及事务内的并发边界。
- Agent、Dashboard、AI 建表已接入动态 JSON 定义。GaussDB 的 RETURNING 未知时选 lookup。系统初始化和接入关键种子失败已接入就绪状态。新测试直接调用通知和流水线生产方法。
- 现存 31 份报告的 126 个用例全部通过，失败、错误、跳过均为 0。common 57、system 13、ingest 26、search 5、alarm 12、ai 9、agent 4。auth 和 dashboard 无本轮用例。整改说明标明运行于 PG16 模拟路径，不能独立确认现场内核、数据库清理结果或已部署镜像。

## 发布阻塞项

### 01　P0　普通 INSERT 的回查可能选错规则，进而搬错告警状态

[AlarmBootstrap.java 368–396](../ruilog-alarm-service/src/main/java/com/nari/ruilog/alarm/web/AlarmBootstrap.java#L368) 用 INSERT SELECT WHERE NOT EXISTS RETURNING id 复制历史规则。如果目标租户已有同名规则，插入影响 0 行，业务原本应按 tenant 和 name 定位已有规则。

[RuiLogJdbcTemplate.java 895–934、976–1001](../ruilog-common/src/main/java/com/nari/ruilog/common/db/RuiLogJdbcTemplate.java#L895) 丢弃实际插入行数。没有返回键时又用首个插入列查询。这里首列是 tenant，可能返回该租户全部规则 ID。调用方直接取第一个 ID，导致旧状态被写入无关规则，并且删除旧状态。无需并发就可能触发。无 TEMP 权限、探测关闭或强制 lookup 均需覆盖。存在这条代码路径不代表现场已损坏数据。

**整改** 零行插入必须返回空结果。规则迁移按唯一的租户和规则名回查，结果不唯一时保留源并报错。通用层禁止按任意首列猜主键。普通 INSERT 要按明确主键列取值，驱动无返回键时使用经过验证的业务唯一键。确认所用驱动的生成键模式在禁用 RETURNING 时仍可用。

**验收** 同租户预置规则 A、B，B 已存在，迁移旧 B，强制 lookup，断言仅 B 状态改变，A 保持原样。再覆盖零行写入、无返回键、同名重复、第二次重启和中途失败重试。

### 02　P0　迁移事务仍有未写入就删除的路径

[AlarmBootstrap.java 419–440](../ruilog-alarm-service/src/main/java/com/nari/ruilog/alarm/web/AlarmBootstrap.java#L419) 查询源记录没有锁。查不到时会跳过写入，仍执行 DELETE。若并发请求在两条语句之间插入源状态，新记录可能被直接删除。已读出的源状态也可能被更新后按旧快照搬迁。多副本重试可能覆盖较新的目标。

**整改** 无源立即结束。对存在的源加行锁或按版本做条件删除并核对行数，目标较新时需明确保留策略。迁移期间防止旧规则继续接收状态写入。验收交错插入、修改、两副本同时迁移和回滚。

### 03　P0　接入种子失败后，后台消费仍可启动

[IngestSchema.java 47–55](../ruilog-ingest-service/src/main/java/com/nari/ruilog/ingest/db/IngestSchema.java#L47) 在关键种子失败后记录失败并正常返回。[IngestBootstrap.java 62–76、87–104](../ruilog-ingest-service/src/main/java/com/nari/ruilog/ingest/web/IngestBootstrap.java#L62) 仍会启动后台线程，ES 模板通过后仍可调用 consumer.start()。就绪探针 503 只能反映服务状态，无法阻止应用主动订阅 ActiveMQ。

**整改** 初始化结果作为启动消费和后台任务的前置条件。失败后停止启动或有限重试，恢复后确保只启动一次。验收故意让 seedDefaults 失败且 ES 健康，确认 503、没有建立消费订阅、没有 ACK，恢复后再消费。

## 其他须处理的兼容问题

|编号|影响和定位|验收要求|
|---|---|---|
|04　P1 告警服务启动|AlarmBootstrap.java 30–33 改为构造注入 RuiLogJdbcTemplate，RuiLogDataSourceConfig.java 158 仍声明基类 JdbcTemplate。Bean 未实例化时具体类型可能无法匹配，受初始化顺序影响。参见 [Spring 对 Bean 返回类型的说明](https://docs.spring.io/spring-framework/reference/core/beans/java/bean-annotation.html)。|工厂方法声明具体返回类型。用真实 Spring 上下文创建告警服务，验证告警初始化和事务方法可用。现有通知测试不覆盖服务装配。|
|05　P1 PolarDB MySQL 回归|AlarmBootstrap.java 435 对所有方言要求 written == 1。DbDialect.java 157–164 对 MySQL 改写为 ON DUPLICATE KEY UPDATE。更新已有行可能返回 2，值相同时可能为 0 或 1，见 [MySQL 官方说明](https://dev.mysql.com/doc/refman/8.0/en/insert-on-duplicate.html)。|按方言和实际目标状态确认结果。覆盖新增、更新、相同值重放。不能简单接受全部零行写入。|
|06　P1 索引重启误判|RuiLogJdbcTemplate.java 443–445 原生路线绕过定义比对。501–519、545–549 仅对期望列去空格，实际定义只转小写。正确的 (user_id, event_id, occurrence) 与 (user_id,event_id,occurrence) 会被判不同，created_at DESC 也可能误报。SystemSchema.java 99 的索引涉及启动。|优先用结构化元数据比较列和排序，两侧一致归一。原生和 fallback 路线均连续初始化两次，覆盖多列、降序、同名异义和并发创建。|
|07　P1 普通 RETURNING 与模式组合|RuiLogJdbcTemplate.java 937–959 普通 UPDATE、DELETE 的写查没有统一事务或影响行数校验。143–157 的 duplicate 分支早于 returningUsable，可能仍发 RETURNING。|按稳定主键在同事务读写并验证行数。覆盖普通增删改、条件列变化、两连接交错，以及 duplicate + lookup。不支持的组合应在启动时报明原因。|
|08　P1 驱动一致性|RuiLogDataSourceConfig.java 100–146 已记录来源并校验声明类名，标准 PG 和 gsjdbc4 却可使用相同类名及 URL。未见将容器选中的实际驱动类型与 Nacos 最终类型进行独立比对。|用标准 PG 目录配 GaussDB 声明，反向再测一次，均应在首次业务连接前给出明确诊断。|
|09　P1 能力未知|DbCapabilities.java 181–212 对 JSONB 和 JSON 均未知时选择 JSON，索引未知时选择原生。第三轮关闭探针用例只创建一张样例表并执行两次 UPSERT。|在无 TEMP 权限下跑完整建表、重复启动、普通 RETURNING 和已有 JSONB 列。记录不支持 JSON 的环境如何显式选 TEXT。|

## 测试隔离与验收边界

第三轮新增的三组真库测试使用随机 schema。旧的 [TwoStepUpsertPgTest.java 49–57、84–86](../ruilog-common/src/test/java/com/nari/ruilog/common/db/TwoStepUpsertPgTest.java#L49) 和 [BusinessSqlPgTest.java 38–52、130–136](../ruilog-common/src/test/java/com/nari/ruilog/common/db/BusinessSqlPgTest.java#L38) 仍复用固定的 ruilog_it、ruilog_biz_it，结束时级联删除。前者还依赖外部 URL 指定实际 schema。清理后无残留不能证明执行前没有同名对象。

**两组旧测试修复前仅允许使用可销毁的独立测试库。** 改为每次随机命名、创建失败不复用、核验实际 schema、只删除本次创建的对象。新增用例应验证预置的旧同名 schema 及其内容保持不变。

建议下一轮优先提交 01–03 的失败复现和修复，再执行具体 Bean 装配、MySQL 迁移、重复建索引、历史库重入及测试隔离验证。此轮未改业务源代码或部署文件。
