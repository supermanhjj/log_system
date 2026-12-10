# Nacos 配置

本目录有两份单 Data ID 配置模板，按云厂商选择：

| 文件 | 适用 | 关键取值 |
|---|---|---|
| `ruilog-application-aliyun.yaml` | 阿里云 ACK + Nacos | PolarDB MySQL 5.7；RocketMQ；Kafka/ActiveMQ 可选 |
| `ruilog-application-huawei.yaml` | 华为云 CCE + Nacos | GaussDB（PG 兼容）；ActiveMQ STOMP 61613，Kafka 可选；CSS ES8；ClickHouse 可选 |

- **Data ID 固定为 `ruilog-application`**，不是文件名。文件名带 `-aliyun` / `-huawei` 只为区分云厂商；在 Nacos 里建配置时 Data ID 一律填 `ruilog-application`，否则启动报 `Client error '404'`（dataId not found）
- Group：一般 `DEFAULT_GROUP`；命名空间：填现场**命名空间 ID**（默认 `public`；自建命名空间填控制台里的 ID）
- **命名空间在接口里有两个叫法**：控制台用 `namespace`，v1 配置接口用 `tenant`（历史叫法，值都是命名空间 ID）。启动清单里 `NACOS_NAMESPACE` 和 `NACOS_TENANT` **填同一个值**；只填前者时，0.9.1 老镜像会静默去查 `public`，报 `404 config data not exist`
- Data ID 不要带 `.yaml` 后缀，Nacos 的键是逐字比较的字符串
- 格式：YAML
- 结构：`common` 为 9 个服务共享；`services.<服务名>` 为服务级覆盖；`web` 段只放 `NGINX_RESOLVER`
- 组件密码：全部放在 `common`，不要放回 K8s Secret
- 启动 YAML 只保留 Nacos 连接账号（已集中在 ConfigMap `ruilog-nacos`），不包含组件密码

上传前替换所有 `<...>` 占位符，以下三个必须替换且容易漏填：

- `NGINX_RESOLVER`：可留空，留空时自动取 Pod 的 `/etc/resolv.conf` nameserver；保持字面 `<cluster-dns>` 会让 nginx 启动失败
- `JWT_SECRET`：换成现场随机串（建议 32 位以上），所有服务共用同一个值
- `INGEST_API_KEYS`：格式为 `<key>=<租户编码>`，多条用逗号分隔；租户编码必须是平台上已创建的租户，留空等于全部拒收

测试环境不要直接使用模板中的示例密码。华为云模板默认 `MQ_TYPE=activemq`，切 Kafka 时改 `MQ_TYPE=kafka` 并补齐 `KAFKA_*`；未部署 ClickHouse 时保持 `AGG_ENGINE=os`。
