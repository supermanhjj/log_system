# Nacos 配置（Java 版）

两份模板，按云厂商选一份发布到 Nacos；Data ID 固定 `ruilog-application`。

| 文件 | 适用 | 关键取值 |
|---|---|---|
| `ruilog-application-huawei.yaml` | 华为云 CCE + Nacos | GaussDB 直连（8000）；**ActiveMQ STOMP 61613**；DCS Redis；CSS ES8 |
| `ruilog-application-aliyun.yaml` | 阿里云 ACK + Nacos | **PolarDB MySQL（3306，`DB_DIALECT=mysql`）**；RocketMQ；云 Redis；阿里云 ES |

- **Data ID 固定 `ruilog-application`**，不带 `.yaml` 后缀；文件名带厂商只为区分，发布时不要照抄文件名。
- Group 一般 `DEFAULT_GROUP`；命名空间填**命名空间 ID**（`public` 为默认）。
- v1 配置接口的命名空间参数叫 `tenant`，与 `namespace` 同值；清单里 `NACOS_NAMESPACE` 与 `NACOS_TENANT` 填同一个值。
- 结构：`common` 为 8 个服务共享；`services.<服务名>` 覆盖同名键；`web` 段只放 `NGINX_RESOLVER`（留空自动取 `/etc/resolv.conf`）。
- 组件密码全部写在本文件，K8s 清单里只留 Nacos 连接账号——与 Python 版一致。

## 与 Python 版配置的差异

1. **删掉 `GAUSSDB_PROXY_UPSTREAM_*` 三行**。Java 版用 gsjdbc4 驱动直连，`GAUSSDB_HOST`/`GAUSSDB_PORT` 直接填库地址与端口（华为云一般 8000），不再指向代理的 36543。
2. **`MQ_TYPE` 按现场实际填**：华为云测试环境是 `activemq`（STOMP 61613），不是 `kafka`；切 Kafka 时改 `MQ_TYPE=kafka` 并补齐 `KAFKA_*`。
3. **Redis 用云上组件**（华为云 DCS / 阿里云 Tair），`REDIS_HOST` 填云实例地址，集群里不部署 Redis。
4. **数据库按 `DB_DIALECT` 分方言**：`gaussdb` / `postgres` 走原生 PG 语法；`mysql` 走 PolarDB MySQL（执行前改写 SQL、首启自建 29 表）。
   阿里云模板默认 `mysql`，若现场给的是 PolarDB PG 版，把 `DB_DIALECT` 改 `postgres`、改用 `POLARDB_*`（5432）即可。
4. 其余键名与 Python 版一致，现场已有配置可直接复用，只需改上面三处。

## 发布方式

控制台：配置管理 → 新建配置 → Data ID `ruilog-application` → Group `<nacos-group>` → 命名空间 `<namespace-id>` → 格式 YAML → 粘贴文件内容 → 发布。

命令行（替换地址与账号）：

```sh
curl -X POST 'http://<nacos>:8848/nacos/v1/cs/configs' \
  -d 'dataId=ruilog-application' -d 'group=DEFAULT_GROUP' -d 'tenant=<namespace-id>' \
  -d 'type=yaml' --data-urlencode "content@ruilog-application-huawei.yaml"
```

发布后重启服务或滚动发布即生效（Java 版在**启动时**加载 Nacos，不做运行期热更新；改配置后 `kubectl rollout restart`）。
