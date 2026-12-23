# manifests/ — 三套清单怎么选

| 文件 | 适用环境 | 配置方式 | 说明 |
|---|---|---|---|
| `ruilog-huawei-nacos-startup.yaml` | 华为云 CCE（测试/现场） | Nacos | 1 个 ConfigMap `ruilog-nacos` 只放 Nacos 连接信息，9 Service + 9 Deployment |
| `ruilog-ack-nacos-startup.yaml` | 阿里云 ACK | Nacos | 同上，镜像仓库与 Nacos 地址按阿里云现场填 |
| `ruilog-managed.template.yaml` | EDAS / ServiceStage / 本地 K8s | ConfigMap + Secret | 模板，`__TOKEN__` 由 `scripts/00-render-platform.sh` 按 `deploy.env` 渲染 |

## 三处必改

1. `<IMAGE_PREFIX>` → 仓库命名空间，例如 `swr.cn-north-4.myhuaweicloud.com/i6000test`；镜像名固定 `ruilog-backend` / `ruilog-web`
2. `<TAG>` → `0.2.3`（双架构包里的版本号）
3. `<NACOS_*>`（Nacos 模式）或 `deploy.env`（模板模式）

## 几条硬规则

- **集群内不起中间件**：清单里没有数据库、Elasticsearch、Redis、消息队列的 Deployment，全部指向云上组件。
- **只有一个后端镜像**：8 个 Deployment 用同一个镜像，靠 `SERVICE_NAME` 选择启动哪个 jar；不要拆成 8 个镜像。
- **Nacos 模式不要塞业务配置**：`ruilog-nacos` 这个 ConfigMap 只放连接信息，业务键全部在配置中心的 `ruilog-application` 里，否则改配置要重打清单。
- **Nacos 改了要重启**：Java 版启动时加载配置，没有热更新；`kubectl rollout restart deploy/<服务>`。
- **探针分工**：`readinessProbe` 走 `/health/ready`（数据库初始化、ES 未就绪时 503，Pod 先不接流量）；`livenessProbe` 走 `/health`（固定 200，避免初始化慢被杀）。前端两个探针都走 `/`。
- **日志导出单副本约束**：导出任务队列在 `search-service` 进程内，结果文件落在本机导出目录（默认 `/var/lib/ruilog-exports`），`search-service` 必须保持 1 副本并挂载持久卷；不要通过增加副本提升导出吞吐。
- **滚动策略**：`maxUnavailable: 0` / `maxSurge: 1`，单副本也不中断；`preStop` 睡 15 秒等在途请求收尾。

## 校验

```bash
kubectl apply --dry-run=client -f ruilog-huawei-nacos-startup.yaml
kubectl apply --dry-run=client -f ruilog-ack-nacos-startup.yaml
```
