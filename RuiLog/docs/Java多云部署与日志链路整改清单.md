# RuiLog Java 多云部署与日志链路整改清单

2026-12-14 · feat/java-ruilog · c7ef709

本次静态走读以 RuiLog/ 下 Java 源码、Dockerfile.backend、docker-entrypoint.sh、deploy/manifests 和 deploy/nacos 为准。未启动容器、编译或运行测试，未访问现场 Nacos、云实例及已交付镜像。以下行号对应本次提交。优先级按日志可靠性和当前华为测试环境排序。P0 建议在依赖平台做日志对账前解决，P1 在对应场景上线前解决，P2 为运维优化。所有验收项均待执行。

## 一、华为云测试链路

两份华为 YAML 静态解析通过。清单实际为 10 个 Deployment，均为单副本。9 个 Java 工作负载包含独立接入和消费实例，另有 Web。两个实例的 SERVICE_NAME 都应保留 ingest-service，共用一个 jar 和 Nacos 服务段。改成 ingest-consumer 会改变启动目标。INGEST_ROLE 分别为 ingest、consumer。接入端把日志发到 ActiveMQ 的 STOMP 队列，消费端按租户写 ES8。GaussDB 承载关系数据，Agent 用 Redis 缓存心跳。Redis 不承担日志降级队列持久化。

当前模板的 MQ_TYPE=activemq、INGEST_STORAGE_MODE=kafka、AGG_ENGINE=es 与目标相符。kafka 在第二个键中表示只投递 MQ，实际中间件由第一个键决定。无需为了使用 ActiveMQ 把存储模式改成 activemq，填错会回落到 dual。

### 优先整改的三个数据丢失窗口

|编号|代码证据及故障后果|整改与验收|
|---|---|---|
|P0-01 发送确认|MqRouter.java 480、538–542、570–589 默认异步等 COMMIT 回执。IngestController.java 263–265 已标记 MQ 成功，稍后超时只计数、记日志并断连。调用方不知道结果未定。|先在 services.ingest-service 显式设 ACTIVEMQ_ASYNC_RECEIPT 为字符串 false，滚动更新并测吞吐。长期按连接和批次关联回执，超时返回可重试状态，重试沿用事件 ID。验收时分别模拟提交前断链与提交后回执丢失，核对客户端成功集合。仅改此开关仍有下一项风险。|
|P0-02 降级队列|IngestController.java 266–281 把内存入队标为 ES 写入成功。IngestFallbackWriter.java 42、65–81、87–92 取出后写失败只计数，Pod 重启也会丢队列。|短期仅在同步 bulk 逐项成功后报告已写入，否则返回可重试结果。长期可用持久化待投递表，记录租户、事件 ID、目标和重试次数。验收覆盖 MQ 停用、ES 部分失败及接入 Pod 重启，已确认事件必须可查或可恢复。|
|P0-03 死信确认|MqConsumer.java 188–192、219–226、270–279、536–570 在解析失败、缺租户或映射冲突时写死信。发送返回 false 只增加 dlqFailed，随后仍可 ACK。Kafka 提交位点和 RocketMQ 返回成功也有同类风险。|死信确认成功或已持久隔离后才允许确认原消息。将解析和写入都纳入各协议异常处理，避免直接抛错终止消费线程。按事件 ID 去重，限速重试并告警。验收用好坏混合批次和暂不可写的死信队列，恢复后逐条核对。|

对账按租户和稳定事件 ID 做集合比对。恢复并排空后，已成功受理的每条事件应有 ES 记录或可追查的隔离记录。另查跨索引重复、同一事件同时进入死信和正式索引、返回失败后实际落库的事件。单看总条数可能掩盖重复与缺失。

## 二、CCE 启动 YAML 与 Nacos

下表中启动清单指 ruilog-huawei-nacos-startup.yaml，业务配置指 ruilog-application-huawei.yaml。

|编号|走读结论|整改与验收|
|---|---|---|
|P1-01 鉴权开关|NacosConfigLoader.java 71、76、318 只认 0 为关闭。填 false 且用户名非空仍会登录。|统一解析 true/false、1/0，未知值报错。当前关闭用字符串 0。验收检查关闭时无登录请求、开启时先登录。|
|P1-02 命名空间|启动清单 25–36 同时提供 namespace、tenant。加载器 64–68、143–144 优先拿 tenant 发请求，未替换的非空占位会覆盖正确 namespace。业务配置第 4 行称空配置会静默通过，与加载器 234–250 不符。|只维护 namespace ID，移除独立 tenant 或要求相等。核对 group 和完整 Data ID，默认 ruilog-application 不含扩展名。拒绝未替换占位符，空文档与错分组应明确失败。|
|P1-03 驱动选择|docker-entrypoint.sh 18–23 在 Java 加载 Nacos 前选驱动。Dockerfile.backend 55–57 分目录放置驱动。CCE 已在 9 个后端注入数据库变量，ACK 使用占位。仅改 Nacos 可能造成驱动与方言不一致。|发布前比较容器与 Nacos 的 DB_FLAVOR、DB_DIALECT。华为 gaussdb/gaussdb，阿里 polardb/mysql。故意配错时应在建连接池前明确报错。|
|P1-04 覆盖顺序|NacosEnvironmentPostProcessor.java 39 将配置置前，NacosConfigLoader.java 47–51、254–266 先合并 common 再覆盖服务段。业务配置 88–89、187–188 和清单 516–519 重复声明批量参数。INGEST_ROLE 未列入保护键。|保留服务段一处批量设置，角色仅由 Deployment 指定并加入保护键。服务段拼错时目前可只取 common，宜校验必填项。验收两个 Pod 输出不同角色、相同配置版本及实际批量参数。|
|P1-05 就绪误报|ReadyController.java 71–95 仅检查数据库、ES 和可选模板。MqConsumer.java 162–167、499–518 的线程启动、订阅与重连状态不参与判断。消费实例可能 Ready 却未消费。|按角色报告订阅、线程、最近一次成功 poll 或心跳、积压和回执。空队列应健康。断开 MQ 后消费者应显示异常，恢复后自动转绿。摘流不会停止后台线程，消费循环需独立恢复。|
|P1-06 GaussDB 参数|业务配置 24 提示对口令做 URL 编码。RuiLogDataSourceConfig.java 69–88、171–175 将独立口令直接取出，未做 URL 解码。照注释操作会改变原值。|修订为独立字段使用原值并按 YAML 规则引用。验收含特殊字符的测试值。若使用自有 CA，配置路径须与 Pod 挂载一致。|
|P1-07 配置交付|启动清单 15–40 将 Nacos 连接凭据放在 ConfigMap，业务配置 14 起由多个服务共用。|连接凭据改用 Secret 引用，业务参数按服务拆分所需范围。发布检查只记录版本、角色及非敏感配置，确认示例值已替换。|
|P2-01 运维一致性|清单第 3 行仍写 9 个 Deployment。Nacos 由启动处理器读取，MqConsumer 等用静态字段缓存。|更正为 10 个。按重启生效管理，变更前保存配置版本与镜像标签，滚动后核对全部关联 Pod，回退时同时恢复对应配置。|
|P2-02 Redis|agent 的 application.yml 13–18 映射 DCS 参数。HeartbeatStore.java 58–66 写失败会返回 redis=false，计数键与近期列表的过期处理不同。|分别监控缓存失败率与计数键数量，明确累计计数保留期。验收 DCS 短时不可用时能区分缓存异常与主机离线。|

## 三、多云和可选引擎

|编号|已确认的实现或限制|整改与验收|
|---|---|---|
|P1-08 Flink 切换|MonitorService.java 441–465、545–546 根据 FLINK_JOBMANAGER 显示内置计算已关闭。MqConsumer.java 80–93 却让 consumer 角色强制开启，覆盖 MQ_CONSUMER_ENABLED。Java 目录未见可交付的 Flink 作业。|独立设置计算模式。当前 CCE 切外部作业时需停止内置消费 Deployment，提前定义位点交接、目标索引和回退。监控同时核实作业和内置线程。验收只配置地址不会显示切换成功，两种模式切换无漏读或双写。|
|P1-09 ClickHouse 地址|ChWriter.java 34–51 要求 HOST 非空且 AGG_ENGINE=ch。ChClient.java 55–61 接受 HTTP_URL，StorageService.java 516–519 使用 HOST 和 HTTP_PORT。华为模板 111–115、170–171 提供 URL、HOST、PORT。|共用一个连接配置对象，明确 URL 优先级与端口别名。只配 URL、非默认端口时，写入、看板、存储管理应指向同一实例。关闭时不探测。|
|P1-10 双引擎一致性|MqConsumer.java 212–245 跳过 ES 非法文档后仍将整租户批次发给 CH。ChWriter.java 128–139 写失败会抛错，导致 ES 已成功的批次重投。降级队列仅写 ES。|先确定 ES 为明细主存还是两端强一致。建议按 ES 逐项成功集合生成持久补写任务，覆盖降级路径。验收映射冲突、CH 中断、恢复重放后按租户和时间桶对账。|
|P1-11 ES7/8|IndexManager.java 267–285 固定调用组合模板和 ILM 接口，自动安装时每次 PUT。ReadyController.java 184–215 要求两项 GET 返回 200。两云模板均开启 SEARCH_REQUIRE_TEMPLATE。IngestBootstrap.java 89–118 失败后每 10 秒重试并暂停消费。|删除“自动识别全部版本”的无条件承诺。按目标小版本和云实例能力预检模板、ILM、别名、bulk、聚合。建议发布阶段安装，运行期只校验。验收预装且只读、缺策略、模板升级三种情况。关闭自动安装仍会校验。|
|P1-12 RocketMQ|MqRouter.java 391–407 普通发送忽略 SendResult，而 279 死信会检查 SEND_OK。MqConsumer.java 439–443 固定从末尾策略启动，未使用通用 START_FROM。|普通发送逐条检查状态，保留部分成功明细。明确新消费组策略。对照实际阿里实例核实 NameServer、客户端协议、接入方式及组名，未验证托管实例兼容性。|
|P1-13 Kafka|MqConsumer.java 333、395–410 在新组默认 latest。空有效文档批次的 commit 在写入异常处理之外，提交异常可跳出消费循环。|按是否需要历史回放明确 earliest/latest，将所有提交纳入异常处理并区分再均衡。验收新组已有积压、全坏批次提交失败、消费组再均衡。|
|P1-14 PolarDB MySQL|RuiLogJdbcTemplate.java 272–295 模拟 RETURNING 时先更新再按原条件查询，删除则先查询再删除。若更新改变条件列或并发修改，返回行可能与实际变更不一致。此为条件风险，未确认现场命中。|按主键锁定目标行，在同一事务内执行，核对影响行数。回归状态迁移、并发删除、唯一键冲突，和 GaussDB 对照返回结果。|
|P1-15 无效配置|MqRouter.java 85–109 对未知存储模式回落 dual，未知 MQ 类型回落 Kafka。StompConnection.java 45–46 创建普通 Socket，模板 ACTIVEMQ_SSL 没有对应分支。|枚举非法值启动即报错。当前华为模板 SSL=0 与实现一致，要求 TLS 的环境须先实现相应连接。验收拼错参数时无意外投递。|
|P2-03 吞吐|MqRouter.java 495–508 在同一把锁内发送各分块，Kafka 357 每次 flush，RocketMQ 391–407 逐条同步发送。华为模板 124 默认每实例单租户 2000 EPS。|分别记录限流、锁等待、回执、队列积压和 ES bulk 延迟。单租户 5000 EPS 目标需先核对限流与副本数，不能根据 500 条和 200ms 推算吞吐。|

## 四、建议验收顺序

1. **华为基线**。CCE + Nacos + GaussDB PG 兼容模式 + DCS + ActiveMQ + ES8，关闭 Flink、CH。先核对有效配置、订阅与模板，再验证两租户接入、检索、看板、告警、Agent 心跳和三个 P0 故障窗口。
2. **华为 Kafka**。仅换消息后端及连接配置，复用同一组事件，核对启动位点、重投和死信。保留内置消费。
3. **阿里基线**。ACK + Nacos + PolarDB MySQL + RocketMQ。验证空库初始化、旧库升级、配置增删改、消息部分成功、消费组恢复。对实际交付的 ES7 小版本和 ES8 各跑一次。
4. **可选组合**。在基线上分别覆盖内置 + ES、内置 + ES/CH、Flink + ES、Flink + ES/CH。每组记录唯一消费方、位点、明细数、隔离数、聚合差异、恢复时长。外部作业未交付前将 Flink 两组标为未验收。

建议先合入 P0 和华为配置校验，再推进多云适配。保留现有接入与消费分离结构，暂不需要为当前测试环境引入 Flink 或 ClickHouse。
