# 容器采集器

| 文件 | 用途 |
|---|---|
| `ruilog-collector.template.yaml` | DaemonSet + ConfigMap + Secret 模板，默认 inputs 为空（只上报心跳） |
| `collector.env.example` | 参数模板 |
| `render.sh` | 替换占位符，生成 `ruilog-collector.yaml` |
| `inputs-example.conf` | 接入业务时粘贴到 ConfigMap「业务 INPUT 区」的片段 |

## 用法

```sh
cp collector.env.example collector.env
vi collector.env          # 填 key / clusterId / tenant / 镜像地址
sh render.sh collector.env
```

然后在目标集群的 `ruilog-system` 命名空间导入 `ruilog-collector.yaml`。

## 同集群与跨集群

| 场景 | INGEST_HOST / PORT | AGENT_HOST / PORT |
|---|---|---|
| 平台与业务同一个集群 | `ingest-service` / `8000` | `agent-service` / `8000` |
| 采集器装在另一个集群 | 平台网关地址 / `80` | 平台网关地址 / `80` |

跨集群时走网关上已经配好的 `/ingest/` 与 `/heartbeat` 转发，不需要开 NodePort。

## 接入业务

1. 先在 Web「租户管理 → Namespace 映射」登记 namespace；
2. 把 `inputs-example.conf` 的 INPUT + FILTER 粘进 ConfigMap，改 namespace / container / Tag / DB 文件名；
3. 重新部署 DaemonSet 触发滚动。

只做第 1 步不采日志；只做第 2 步日志会被拒收。
