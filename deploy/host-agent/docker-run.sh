#!/bin/sh
# RuiLog 主机采集器容器方式（不安装系统包）
# 适用：目标主机已安装 Docker，且能加载交付包里的 ruilog-fluent-bit 镜像。
# 镜像默认按本机架构取离线包内 tag（x86_64 → 0.9.3-amd64，aarch64 → 0.9.3-arm64）；
# 已推到私网仓库时，可用环境变量指定：FLUENTBIT_IMAGE=<REGISTRY>/ruilog-fluent-bit:0.9.3
#
# 用法：
#   sudo sh docker-run.sh \
#     --ingest-host 10.10.10.21 \
#     --ingest-port 80 \
#     --collector-key dev-collector-key \
#     --cluster-id offline-cluster \
#     --app-name order-service
set -eu

INGEST_HOST=""
INGEST_PORT="80"
COLLECTOR_KEY="dev-collector-key"
CLUSTER_ID="offline-cluster"
APP_NAME="app"
HOST_NAME="$(hostname 2>/dev/null || echo host)"
NAME="ruilog-fluent-bit"
case "$(uname -m)" in
  x86_64) IMAGE="ruilog-fluent-bit:0.9.3-amd64" ;;
  aarch64|arm64) IMAGE="ruilog-fluent-bit:0.9.3-arm64" ;;
  *) IMAGE="ruilog-fluent-bit:0.9.3-amd64" ;;
esac
IMAGE="${FLUENTBIT_IMAGE:-$IMAGE}"

while [ $# -gt 0 ]; do
  case "$1" in
    --ingest-host) INGEST_HOST="$2"; shift 2 ;;
    --ingest-port) INGEST_PORT="$2"; shift 2 ;;
    --collector-key) COLLECTOR_KEY="$2"; shift 2 ;;
    --cluster-id) CLUSTER_ID="$2"; shift 2 ;;
    --app-name) APP_NAME="$2"; shift 2 ;;
    --host-name) HOST_NAME="$2"; shift 2 ;;
    --name) NAME="$2"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

if [ -z "$INGEST_HOST" ]; then
  echo "必须指定 --ingest-host" >&2
  exit 2
fi

DIR=$(cd "$(dirname "$0")" && pwd)
CONF="$DIR/config/fluent-bit.conf"

if ! command -v docker >/dev/null 2>&1; then
  echo "找不到 docker，请改用 install.sh" >&2
  exit 2
fi

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  case "$(uname -m)" in
    x86_64) TAR="$DIR/../images/x86_64/ruilog-images-x86_64.tar.gz" ;;
    aarch64|arm64) TAR="$DIR/../images/aarch64/ruilog-images-aarch64.tar.gz" ;;
    *) TAR="" ;;
  esac
  if [ -n "$TAR" ] && [ -f "$TAR" ]; then
    echo "[load] $TAR"
    gzip -dc "$TAR" | docker load
  else
    echo "[error] 主机上没有 $IMAGE，也找不到 $TAR；请先从离线包 images 目录导入" >&2
    exit 2
  fi
fi

# 导入后再确认一次：镜像 tag 与本机架构不匹配时，这里能直接报出来
if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "[error] 导入后仍找不到镜像 $IMAGE" >&2
  echo "        请确认本机架构（uname -m）与离线包目录一致，或用 FLUENTBIT_IMAGE 指定仓库镜像" >&2
  exit 2
fi

mkdir -p /var/lib/ruilog/buffer

docker rm -f "$NAME" >/dev/null 2>&1 || true

docker run -d \
  --name "$NAME" \
  --restart unless-stopped \
  -p 2020:2020 \
  -e "COLLECTOR_KEY=$COLLECTOR_KEY" \
  -e "HOST_NAME=$HOST_NAME" \
  -e "INGEST_HOST=$INGEST_HOST" \
  -e "INGEST_PORT=$INGEST_PORT" \
  -e "APP_NAME=$APP_NAME" \
  -e "CLUSTER_ID=$CLUSTER_ID" \
  -v /var/log:/var/log:ro \
  -v /var/lib/ruilog:/var/lib/ruilog \
  -v "$CONF:/fluent-bit/etc/fluent-bit.conf:ro" \
  "$IMAGE" -c /fluent-bit/etc/fluent-bit.conf

sleep 2
docker ps --filter "name=$NAME"
echo "[health] curl -s http://127.0.0.1:2020/api/v1/health"
curl -s http://127.0.0.1:2020/api/v1/health || true
echo
echo "[ok] 容器已启动。查看日志：docker logs -f $NAME"
