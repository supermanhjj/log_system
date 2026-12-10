#!/bin/sh
# 采集器 DaemonSet 渲染：替换 collector.env 中的占位符。
# 用法：
#   cd collector
#   sh render.sh collector.env
# 产物：collector/ruilog-collector.yaml（控制台 YAML 导入用）
set -eu

ENVF="${1:-collector.env}"
DIR=$(cd "$(dirname "$0")" && pwd)
TPL="$DIR/ruilog-collector.template.yaml"
OUT="$DIR/ruilog-collector.yaml"

[ -f "$ENVF" ] || ENVF="$DIR/$ENVF"
[ -f "$ENVF" ] || { echo "[collector] 找不到 $ENVF" >&2; exit 2; }

set -a
. "$ENVF"
set +a

cp "$TPL" "$OUT"
for key in COLLECTOR_KEY CLUSTER_ID TENANT INGEST_HOST INGEST_PORT INGEST_URI AGENT_HOST AGENT_PORT HEARTBEAT_URI FLUENTBIT_IMAGE; do
  eval "val=\${$key-}"
  if [ -z "$val" ]; then echo "[collector] collector.env 缺少 $key" >&2; exit 2; fi
  case "$val" in
    *"|"*|*"&"*) echo "[collector] $key 的值不能包含 | 或 &" >&2; exit 2 ;;
  esac
  sed "s|__${key}__|${val}|g" "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
done

if grep -n '__[A-Z0-9_]*__' "$OUT" >/dev/null 2>&1; then
  echo "[collector] 仍有未替换的占位符：" >&2
  grep -n '__[A-Z0-9_]*__' "$OUT" | head >&2
  exit 2
fi

echo "[collector] 已生成 $OUT"
echo "[collector] 接入地址 http://$INGEST_HOST:$INGEST_PORT$INGEST_URI"
echo "[collector] 下一步：在目标集群 ruilog-system 命名空间导入本 YAML"
