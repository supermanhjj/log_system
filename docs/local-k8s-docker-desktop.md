# 本地 K8s（Docker Desktop）部署与联调

面向开发与本机验证：在 Docker Desktop 自带 Kubernetes 上跑整套平台。**不是交付形态**，交付按华为云（CCE）和阿里云（ACK/EDAS）两条路线走，见交付包 `docs/` 里的四本手册。

## 和云上两条路线的差别

| 项 | 云上（华为 / 阿里） | 本地 |
|---|---|---|
| 集群 | CCE / ACK，多节点 | Docker Desktop 单节点，context `docker-desktop` |
| 配置源 | Nacos 或 ConfigMap | 只有 ConfigMap `ruilog-env`，不接 Nacos |
| 依赖组件 | 云托管（GaussDB/PolarDB、DCS、云 ES、MQ） | 宿主机 docker 容器，K8s 里用 `host.docker.internal` 访问 |
| 数据库 | GaussDB（私有认证，经 `ruilog-gaussdb-proxy`） | `postgres:16` 直连，`DB_DIALECT=postgres`（渲染自动剔除代理） |
| Service 暴露 | NodePort 30080 / 30091-30098 | 全 ClusterIP + `kubectl port-forward` |
| 镜像来源 | ACR / SWR | 本地 buildx 构建后 `ctr import` 进节点 |
| 命名空间 | `ruilog-managed` | `ruilog-managed`（相同，便于复用命令） |

## 一、前置

1. Docker Desktop → Settings → Kubernetes → 勾选 Enable Kubernetes，等状态变绿。
2. 资源建议 ≥ 8 GB：平台 9 个 Pod 加 ES 单节点（512 MB 堆）比较吃内存。
3. 确认上下文：

```bash
kubectl config current-context        # 期望 docker-desktop
kubectl get nodes                     # 期望 desktop-control-plane Ready
```

## 二、起依赖组件（宿主机 docker）

四个容器，名字和端口与默认 `deploy.env.example.local` 对应：

```bash
# PostgreSQL：本地充当 GaussDB 方言库（PG 兼容模式，标准认证）
docker run -d --name ruilog-db -p 5432:5432 \
  -e POSTGRES_DB=logdb -e POSTGRES_USER=loguser -e POSTGRES_PASSWORD=logpass \
  -e TZ=Asia/Shanghai postgres:16-alpine

# Elasticsearch 8.5.3：单节点、关 TLS、开安全认证，映射到 9201 避开本机 9200
docker run -d --name ruilog-es8 -p 9201:9200 \
  -e discovery.type=single-node -e xpack.security.enabled=true \
  -e xpack.security.http.ssl.enabled=false -e xpack.security.transport.ssl.enabled=false \
  -e ELASTIC_PASSWORD='RuiLog@2026' -e ES_JAVA_OPTS='-Xms512m -Xmx512m' \
  docker.elastic.co/elasticsearch/elasticsearch:8.5.3

# Redis 5.0（平台只用 INCR/EXPIRE），带密码
docker run -d --name ruilog-redis -p 6379:6379 redis:5.0.14-alpine redis-server --requirepass logredis --appendonly yes

# ActiveMQ（可选，本地默认不起 MQ，见第六节）
docker run -d --name ruilog-activemq -p 61613:61613 -p 8161:8161 apache/activemq-classic:5.18.3
```

ES 就绪检查：`curl -u elastic:'RuiLog@2026' http://localhost:9201/_cluster/health`。

## 三、初始化数据库

首次部署先建表，之后服务启动也会幂等补建/迁移缺失表：

```bash
docker exec -i ruilog-db psql -U loguser -d logdb < deploy/init/sql/ruilog-schema-pgcompat.sql
```

## 四、构建并导入镜像

```bash
# Apple Silicon 用 arm64；Intel 把下面两处换成 amd64
docker buildx build --platform linux/arm64 -f deploy/release/dockerfiles/backend.Dockerfile \
  -t ruilog-backend:0.9.3-arm64 --load .
docker buildx build --platform linux/arm64 -f deploy/release/dockerfiles/web.Dockerfile \
  -t ruilog-web:0.9.3-arm64 --load .

# 导入 K8s 节点（Docker Desktop 的节点是容器 desktop-control-plane）
docker save ruilog-backend:0.9.3-arm64 ruilog-web:0.9.3-arm64 | \
  docker exec -i desktop-control-plane ctr -n k8s.io images import -

# 核对
docker exec desktop-control-plane ctr -n k8s.io images ls -q | grep ruilog
```

导入后镜像全名是 `docker.io/library/ruilog-backend:0.9.3-arm64`，所以 `deploy.env.local` 里 `REGISTRY=docker.io/library`。

## 五、渲染清单并部署

```bash
cp deploy/deploy.env.example.local deploy/deploy.env.local
sh deploy/scripts/00-render-platform.sh deploy/deploy.env.local

kubectl apply -f deploy/manifests/ruilog-managed.yaml
kubectl -n ruilog-managed get pods -w
```

期望：2 ConfigMap + 9 Deployment + 9 Service + 1 Secret，**没有** `ruilog-gaussdb-proxy`（`DB_DIALECT=postgres` 时渲染脚本自动剔除，日志里会打印一行提示）。

## 六、访问与验证

```bash
# 控制台
kubectl -n ruilog-managed port-forward svc/web 8080:80
# 浏览器 http://localhost:8080 ，admin / Admin@123

# 接入网关直连调试（注意 Service 端口是 8000，不是 80）
kubectl -n ruilog-managed port-forward svc/ingest-service 18081:8000

# 全链路自检
bash scripts/validate-chain.sh
```

**MQ 说明**：本地默认不启 broker（`MQ_TYPE=kafka`、`KAFKA_BROKER=host.docker.internal:9092` 连不上）。写入失败时接入层会打一条中文日志并**降级直写 ES**，检索照样可用；日志里出现「MQ 写入失败…已降级直写 Elasticsearch」是预期现象，不是故障。要联调 MQ 就把上面 ActiveMQ 起起来，把 `MQ_TYPE` 改成 `activemq`、`ACTIVEMQ_HOST=host.docker.internal` 后重新渲染。

## 七、日常迭代

改代码后只需三步：

```bash
docker buildx build --platform linux/arm64 -f deploy/release/dockerfiles/backend.Dockerfile \
  -t ruilog-backend:0.9.3-arm64 --load .
docker save ruilog-backend:0.9.3-arm64 | docker exec -i desktop-control-plane ctr -n k8s.io images import -
kubectl -n ruilog-managed rollout restart deploy/ingest-service   # 换对应服务名
```

只改前端时重建 `ruilog-web` 并 `rollout restart deploy/web`。改了 `deploy.env.local` 要重新渲染再 `kubectl apply`；只改 ConfigMap 里的值也要 `rollout restart`，env 只在容器创建时注入。

## 八、容易踩的坑

- **依赖容器别用旧命令重建**：Docker Desktop 停止再启动后，早期创建的 `ruilog-db` 若还挂着 `deploy/sql/ruilog-schema-pgcompat.sql`（重组前的路径），`docker start` 会报 `not a directory: Are you trying to mount a directory onto a file`。按第二节的命令重建容器即可（数据卷 `ruilog-infra_dbdata` 不动，表和数据都在）。
- **`host.docker.internal` 只在 Docker Desktop 有效**，Linux 上的 K8s 要换成节点 IP 或 `extra_hosts`。
- **镜像 tag 写错**：清单里的 tag 来自 `deploy.env.local` 的 `TAG`，和 `ctr images ls` 里的必须一字不差，否则 `ErrImageNeverPull`。
- **节点里会留历史镜像**（`0.9.1-*`、`dev`、`escompat*`），占几 GB，定期清：`docker exec desktop-control-plane ctr -n k8s.io images rm <ref>`。
- **本地是单节点**，`SEARCH_REPLICAS=0`、`SEARCH_SHARDS=1`，别照抄云上的 3/1。
- **采集器可选**：需要验证容器日志采集时，用 `deploy/collector/render.sh` 渲染模板后 apply（默认装在 `ruilog-system` 命名空间，集群外主机用 `deploy/host-agent/`）；不装不影响主链路验证，可用 `tools/log-generator` 造数或直接 `curl` 网关。

## 九、清理

```bash
kubectl delete namespace ruilog-managed          # 删掉整套平台
docker rm -f ruilog-db ruilog-es8 ruilog-redis ruilog-activemq
bash scripts/cleanup-test-data.sh                # 清测试租户与测试日志（服务在跑时执行）
```
