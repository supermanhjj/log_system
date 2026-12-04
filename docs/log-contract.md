# 平台自身日志契约（面向人工排查与大模型分析）

本平台的日志既要能人工排查，也要能直接交给大模型做异常判断。所以格式不是自由文本，
而是一套有约束的结构化事件流。新增日志时按本文的规则写，不要绕开。

## 一、格式

一行一条 JSON，写到 stdout，由容器日志采集，不落本地文件。

```json
{"ts":"2026-12-04T02:45:33.414Z","level":"INFO","service":"ingest-service",
 "host":"ingest-service-5b9d76f4cd-474m4","logger":"ingest-service.http",
 "trace_id":"f135005edc1c4d288906f9997f5fd952","tenant_id":"i6000",
 "message":"http.request","event":"http.request","duration_ms":64.5,
 "path":"/ingest/collector","method":"POST","status":200}
```

| 字段 | 必有 | 说明 |
|---|---|---|
| `ts` | 是 | UTC ISO8601，毫秒精度 |
| `level` | 是 | INFO / WARNING / ERROR / DEBUG |
| `service` | 是 | 产生日志的服务名，如 `ingest-service` |
| `host` | 是 | 容器 hostname，用于定位实例 |
| `logger` | 是 | 模块 logger 名 |
| `trace_id` | 是 | 请求链路 ID，缺失记 `-` |
| `tenant_id` | 是 | 租户，缺失记 `-` |
| `message` | 是 | 稳定的事件名，**不放变量** |
| `event` | 业务日志必有 | 与 message 一致的事件枚举值 |
| `error` | 异常日志必有 | `{type, detail, stack}`，stack 截断 2000 字符 |
| `duration_ms` | 性能相关必有 | 耗时，数值型 |

所有变量参数（数量、目标地址、队列、索引、规则 ID、原因）放扩展字段，
不要拼进 `message`，否则大模型无法按事件类型聚合。

## 二、事件命名

`域.对象.动作`，全小写，点分隔，固定枚举，禁止把变量塞进名字：

| 已用事件 | 含义 |
|---|---|
| `http.request` / `http.request.failed` / `http.unhandled` | HTTP 请求与异常 |
| `mq.publish.failed` | 入口侧写入 MQ 失败（backend 字段标明 kafka/rocketmq/activemq） |
| `mq.consume.failed` / `mq.write.failed` / `mq.start.failed` | 消费拉取、批量写库、消费端启动失败 |
| `mq.activemq.decode.failed` / `mq.activemq.ack.failed` | ActiveMQ 坏消息、ACK 失败 |
| `rocketmq.send.broker_failed` / `rocketmq.consume.decode_failed` | RocketMQ 单 broker 发送失败、消息体解析失败 |
| `rocketmq.json.compat` | fastjson 裸整数 key 走兼容解析（DEBUG） |
| `search.ppl.failed` | 检索 PPL 查询失败 |
| `alarm.rule.count_failed` / `alarm.rule.query_failed` | 告警规则评估的 ES 查询失败 |
| `writer.kafka.failed` | Kafka 生产者创建失败 |

新增事件时先在这里登记，再写代码。

## 三、级别语义

| 级别 | 含义 | 大模型处理建议 |
|---|---|---|
| ERROR | 功能不可用或数据可能丢失，需要人处理 | 立即判为异常，给根因与处置建议 |
| WARNING | 降级、重试、丢弃单条数据，服务仍在跑 | 计入异常统计，按频次判断是否升级 |
| INFO | 正常轨迹（请求、启动、状态变更） | 作为上下文，不用来判故障 |
| DEBUG | 诊断细节，默认不输出 | 只在排障时临时打开 |

不要用 `print()`：全仓的 `print` 已被 `log_setup` 捕获成 JSON，但事件名会退化成
`app.print`，失去语义。新代码一律用 `log.error/warning/info(事件名, extra={...})`。

## 四、长度与脱敏

- `reason` 截断 200 字符，`error.stack` 截断 2000 字符，避免单条日志撑爆上下文
- 不记录请求体、鉴权头（`Authorization`、`x-collector-key`）、密码
- 不记录消息全文；坏消息只记 `queue / offset / size` 和原因
- 高频路径（`/health`、`/metrics`）不记 INFO，防止淹没业务事件

## 五、给大模型的分析入口

单行 JSON + 稳定事件名，意味着可以直接做“按事件聚合 + 按时间切片”的分析，不需要先清洗：

```
# 某服务最近 1 小时的异常事件
event:* AND level:(ERROR OR WARNING) AND service:ingest-service

# 某条请求的完整链路
trace_id:"f135005edc1c4d288906f9997f5fd952"

# 某类失败的频次与原因分布
event:mq.publish.failed，按 reason 聚合
```

后续“智能日志判断”功能读取这份日志流时，建议以 `event` 为分类单元、
以 `error.type` 归因、以 `trace_id` 串联链路，而不是把整段文本丢给模型。

## 六、新增埋点检查清单

1. 事件名是否已登记、是否符合 `域.对象.动作`
2. `message` 里有没有混入变量
3. 异常是否带了 `exc_info`（确保有 `error.stack`）
4. 关键参数（数量、目标、队列、租户）是否放进了扩展字段
5. 是否属于高频路径，需不需要降级到 DEBUG 或加采样

## 七、两类日志：业务日志与系统日志

平台只认两类来源，字段口径完全一致，不做第二套规范。

### 7.1 业务日志（服务组件产生）

来源是平台自己的服务，级别由服务声明，状态码是 HTTP 语义。

关键位置必须产生事件，而不是只记录访问流水：

| 服务 | 关键位置 | 事件 | 级别 | 关键字段 |
|---|---|---|---|---|
| ingest | 采集批次落库完成 | `ingest.batch.written` | INFO；0 条或 >1s 记 WARN | count、rejected、tenant、backend、duration_ms |
| ingest | MQ 消费批量写库 | `mq.consume.batch` | INFO；失败 ERROR | queue、count、duration_ms |
| ingest | MQ 投递/写库失败 | `mq.publish.failed`、`mq.write.failed` | ERROR | backend、target、count、reason |
| search | 检索查询 | `search.query` | INFO；>1s WARN；异常 ERROR | index、tenant、hits、duration_ms |
| search | 检索失败 | `search.query.failed` | ERROR | index、tenant、reason |
| auth | 登录 | `auth.login` / `auth.login.failed` | 成功 INFO；失败 WARN | user、tenant、status、ip、reason |
| 各服务 | 进程启动 | `app.startup` | INFO | version、env、mq_type、storage_mode |
| web | 访问日志 | `http.access` | 2xx INFO、4xx WARN、5xx ERROR | method、path、status、duration_ms、UA |

### 7.2 系统日志（数据库/中间件产生）

来源是组件本身：`postgres`、`redis`、`activemq`、`elasticsearch`、`kafka`、`rocketmq-namesrv`、`rocketmq-broker`。
级别从组件日志里解析（PG 的 `LOG/ERROR/WARNING`、Redis 的 `#/*`、AMQ 的 `WARN |`、ES 的 `log.level`）。
`status` 只在能明确表达时填（连接失败、退出码），没有就留空，不硬造 0。

平台侧已具备接收能力：`log_class=database|middleware`、`source_type`、`host` 台账归属、字段归一与索引模板都已就绪。
采集器见 `scripts/infra-log-collector.py`（宿主机 `docker logs -f` 跟随 → 解析 → `/ingest/collector`），
**默认不启动**，需要接入时按 `INFRA_CONTAINERS` 指定组件即可，无需改服务端。

### 7.3 价值分级

- `noise`：2xx 且 <300ms 的普通访问（页面轮询、心跳、探活），默认隐藏
- `normal`：正常轨迹，保留
- `important`：ERROR/WARN、4xx/5xx、慢请求（≥300ms）、业务失败事件、登录失败
