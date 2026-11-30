# 云上 K8s overlay 使用说明

三层 overlay 的分工：

| overlay | 用途 | 数据层形态 |
|---|---|---|
| `local` | Docker Desktop 本地验证 | 单 Pod、local-path、小 PVC、Kafka RF1、OS 1/0 |
| `cloud` | 云上测试环境 | 单 Pod、云盘 StorageClass、按日量扩 PVC、OS 3 分片 0 副本、RocketMQ 单 Broker |
| `cloud-ha` | 3 节点生产形态 | 继承 cloud，OS 3 分片 2 副本、Kafka RF3/min ISR2 |

## 部署前

1. 改 `cloud/kustomization.yaml`：
   - `images` 里的 `registry.example.com/ruilog` 换成实际 Harbor/ACR 地址；
   - `cloud-ssd` 换成集群实际 StorageClass；如果集群有默认 StorageClass，可删掉所有 `storageClassName` 的 add patch；
   - PVC 大小按真实日量调整（当前按 0.05–0.1 TB/天估算）。
2. 构建并推送镜像（先构建 Flink base，再构建 job）：

```bash
REGISTRY=<registry>/ruilog TAG=0.9.0-test \
  sh deploy/release/build-images.sh
```

3. 确认 `frontend/dist` 和 `flink-jobs/java/target/log-pipeline.jar` 已存在；构建脚本会预检。
4. RocketMQ 镜像同步到 Harbor/ACR：`docker pull apache/rocketmq:5.3.1` 后重新打 tag 为
   `registry.example.com/ruilog-rocketmq:5.3.1` 并推送；清单里已做 image 替换，
   不要依赖节点直连 Docker Hub。

## 部署

```bash
sh deploy/k8s/apply.sh cloud
kubectl -n ruilog-system get pods -w
```

> 不要直接 `kubectl apply -k`：base 的 configMapGenerator 引用了 `deploy/shared`，
> 超出 base 根目录会被 Kustomize 默认加载限制拒绝；`apply.sh` 已用
> `--load-restrictor LoadRestrictionsNone` 处理。

首次启动顺序：`postgres` → `opensearch` / `rocketmq-namesrv` / `rocketmq-broker` / `clickhouse` / `redis` →
`kafka-init` / `opensearch-init` → 业务服务 → `flink-jobmanager/taskmanager` →
`flink-job-supervisor`（常驻，等 JM 就绪后自动提交并持续守护作业）。

> **RocketMQ 是当前 cloud overlay 的默认 MQ 主干**，不是灰色占位：
> `MQ_TYPE=rocketmq`、`INGEST_STORAGE_MODE=kafka`、`MQ_CONSUMER_ENABLED=1`；
> ingest 写入 `ruilog-logs-raw`，内置消费端回写 ES/CH。
> `FLINK_JOBMANAGER` 被显式置空，因为当前 Flink 作业只支持 Kafka Source；
> 若要启用 Flink，请先把 Flink Source 适配 RocketMQ，或切回 Kafka 链路。
> `rocketmq-broker` 使用 50Gi PVC、单 Broker 异步刷盘；生产建议直接使用云托管
> RocketMQ 多副本，并把 `rocketmq.yaml` 从 `resources` 移除。

建 Topic（`rocketmq-broker` 已设 `autoCreateTopicEnable=true`，生产仍建议显式建）：

```bash
kubectl -n ruilog-system exec -it deploy/rocketmq-namesrv -- \
  sh -c 'cd /home/rocketmq/rocketmq-5.3.1/bin && \
  ./mqadmin updateTopic -n rocketmq-namesrv:9876 -c DefaultCluster \
  -t ruilog-logs-raw -r 4 -w 4'
```

## 云上入口

`cloud` overlay 把 `web` Service 改为 `NodePort 30080`，保留容器化 nginx：

- nginx 负责前端静态资源、`/api/<svc>` 前缀剥离和 `/api/pipelines` 特殊路由；
- SLB/ELB 后端服务器组填「K8s 节点 IP:30080」，监听 80/443；
- 健康检查用 `/health`；
- 节点安全组需放行 SLB 后端到节点 `30080` 的入方向。

不要在 SLB 上按 `/api/*` 直接拆到各后端，否则前缀不会被剥离，FastAPI 路由会 404。

## 采集器

云上测试用 `values-cloud.yaml`，替换 4 个占位值后再装：

```bash
helm upgrade --install ruilog-collector ./deploy/k8s/collector \
  -n ruilog-system --create-namespace \
  -f deploy/k8s/collector/values-cloud.yaml
```

`inputs: []` 表示先只上报心跳；接入真实业务后按文件内注释追加 input。

## 注意

- `cloud-ha` 只改副本策略，不会把 Kafka/OpenSearch StatefulSet 从 1 Pod 变 3 Pod；
  多副本 StatefulSet 或托管中间件需要单独准备。
- 云上测试默认仍关闭 OpenSearch 安全插件；要开启时按 `cloud/kustomization.yaml`
  末尾注释同时改 `OPENSEARCH_SCHEME`、`OPENSEARCH_URL`，并在 `ruilog-secret`
  里加 `OPENSEARCH_USER` / `OPENSEARCH_PASSWORD`。
- 已有 Kafka topic 不会被 `kafka-init` 改副本数；RF 调整只对首次创建生效。
