#!/bin/sh
# 平台清单渲染：把 manifests/ruilog-managed.template.yaml 里的 __TOKEN__ 换成 deploy.env 的值。
#
# 用法：
#   cd scripts
#   sh 00-render-platform.sh ../deploy.env
#
# 产物：
#   manifests/ruilog-managed.yaml —— 可直接在 EDAS / ServiceStage 控制台导入
set -eu

ENVF="${1:?用法: sh 00-render-platform.sh <deploy.env>}"
BASE=$(cd "$(dirname "$0")/.." && pwd)
TPL="$BASE/manifests/ruilog-managed.template.yaml"
OUT="$BASE/manifests/ruilog-managed.yaml"

[ -f "$ENVF" ] || { echo "[render] 找不到 $ENVF" >&2; exit 2; }
[ -f "$TPL" ] || { echo "[render] 找不到 $TPL" >&2; exit 2; }

set -a
. "$ENVF"
set +a

cp "$TPL" "$OUT"

replace() {
  key="$1"
  eval "val=\${$key-}"
  case "$val" in
    *"|"*|*"&"*) echo "[render] $key 的值不能包含 | 或 &" >&2; exit 2 ;;
  esac
  sed "s|__${key}__|${val}|g" "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
}

# 必填项：缺一个就停，不生成半成品
for key in \
  REGISTRY TAG \
  DB_DIALECT DB_FLAVOR \
  REDIS_HOST REDIS_PORT \
  SEARCH_URL MQ_TYPE AGG_ENGINE \
  REDIS_PASSWORD SEARCH_PASSWORD JWT_SECRET
do
  eval "v=\${$key-}"
  [ -n "$v" ] || { echo "[render] deploy.env 缺少必填项 $key" >&2; exit 2; }
  replace "$key"
done

# 数据库按方言校验：阿里云 MySQL / 华为云 GaussDB，不能两边都空
if [ "$DB_DIALECT" = "mysql" ]; then
  for key in MYSQL_HOST MYSQL_PORT MYSQL_USER MYSQL_DB MYSQL_PASSWORD; do
    eval "v=\${$key-}"
    [ -n "$v" ] || { echo "[render] MySQL 现场缺少必填项 $key" >&2; exit 2; }
  done
elif [ "$DB_DIALECT" = "postgres" ]; then
  # 本地 / 已具备标准协议握手的 PG 现场：直连，不经代理
  for key in GAUSSDB_HOST GAUSSDB_PORT GAUSSDB_USER GAUSSDB_DB GAUSSDB_PASSWORD; do
    eval "v=\${$key-}"
    [ -n "$v" ] || { echo "[render] postgres 现场缺少必填项 $key" >&2; exit 2; }
  done
else
  # GaussDB 私有认证现场：业务连集群内代理，真实库地址必须体现在 UPSTREAM 三项，否则代理起不来
  [ "${GAUSSDB_HOST-}" = "ruilog-gaussdb-proxy" ] || {
    echo "[render] GaussDB 现场 GAUSSDB_HOST 必须是 ruilog-gaussdb-proxy（当前：${GAUSSDB_HOST-}），真实库地址填 GAUSSDB_PROXY_UPSTREAM_HOST" >&2; exit 2; }
  for key in GAUSSDB_PROXY_UPSTREAM_HOST GAUSSDB_PROXY_UPSTREAM_PORT \
             GAUSSDB_PROXY_UPSTREAM_SSLMODE GAUSSDB_USER GAUSSDB_DB GAUSSDB_PASSWORD; do
    eval "v=\${$key-}"
    [ -n "$v" ] || { echo "[render] GaussDB 现场缺少必填项 $key" >&2; exit 2; }
  done
fi

# MQ 必填项按类型校验：避免现场把 Kafka 的 broker 填进 ActiveMQ 配置却没人报错
case "$MQ_TYPE" in
  kafka)
    [ -n "${KAFKA_BROKER-}" ] || { echo "[render] MQ_TYPE=kafka 但 KAFKA_BROKER 为空" >&2; exit 2; }
    ;;
  activemq)
    for key in ACTIVEMQ_HOST ACTIVEMQ_PORT ACTIVEMQ_USER ACTIVEMQ_QUEUE ACTIVEMQ_PASSWORD; do
      eval "v=\${$key-}"
      [ -n "$v" ] || { echo "[render] MQ_TYPE=activemq 但 $key 为空" >&2; exit 2; }
    done
    ;;
  rocketmq)
    [ -n "${ROCKETMQ_NAMESRV-}" ] || { echo "[render] MQ_TYPE=rocketmq 但 ROCKETMQ_NAMESRV 为空" >&2; exit 2; }
    ;;
  *) echo "[render] MQ_TYPE 只能是 kafka / rocketmq / activemq" >&2; exit 2 ;;
esac

# 索引分片/副本给默认值：生产多节点在 deploy.env 覆盖即可
SEARCH_SHARDS=${SEARCH_SHARDS:-3}
SEARCH_REPLICAS=${SEARCH_REPLICAS:-1}

for key in \
  MYSQL_HOST MYSQL_PORT MYSQL_USER MYSQL_DB MYSQL_SSLMODE MYSQL_PASSWORD \
  GAUSSDB_HOST GAUSSDB_PORT GAUSSDB_USER GAUSSDB_DB GAUSSDB_SSLMODE GAUSSDB_PASSWORD \
  GAUSSDB_PROXY_UPSTREAM_HOST GAUSSDB_PROXY_UPSTREAM_PORT GAUSSDB_PROXY_UPSTREAM_SSLMODE \
  SEARCH_USER SEARCH_INSECURE SEARCH_SHARDS SEARCH_REPLICAS \
  ROCKETMQ_NAMESRV KAFKA_BROKER KAFKA_SECURITY_PROTOCOL KAFKA_SASL_MECHANISM KAFKA_SSL_CA_LOCATION KAFKA_SASL_PASSWORD \
  ACTIVEMQ_HOST ACTIVEMQ_PORT ACTIVEMQ_USER ACTIVEMQ_QUEUE ACTIVEMQ_DEST_TYPE ACTIVEMQ_SSL ACTIVEMQ_PASSWORD \
  CLICKHOUSE_HOST CLICKHOUSE_PORT CLICKHOUSE_HTTP_URL CLICKHOUSE_DB CLICKHOUSE_USER CLICKHOUSE_PASSWORD \
  INGEST_API_KEYS
do
  replace "$key"
done

# PULL_SECRET：平台已预置/免密拉取时留空，删除清单里的 imagePullSecrets；
# 需要手工凭证时填 Secret 名。
if [ -n "${PULL_SECRET-}" ]; then
  replace PULL_SECRET
else
  awk '
    /^[[:space:]]*imagePullSecrets:[[:space:]]*$/ { skip=1; next }
    skip && /^[[:space:]]*- name:/ { skip=0; next }
    { print }
  ' "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
  echo "[render] PULL_SECRET 为空，已移除 imagePullSecrets"
fi

# 非 GaussDB 现场（PolarDB MySQL）不需要认证代理：删掉代理三个对象和 UPSTREAM 三行，
# 否则会多起 2 个连不上库的 Pod。GaussDB 现场原样保留。
if [ "$DB_DIALECT" != "gaussdb" ]; then
  awk '
    function flush(){ if (buf != "" && buf !~ /name: ruilog-gaussdb-proxy/) printf "%s", buf; buf="" }
    /^---[[:space:]]*$/ { flush(); buf = $0 "\n"; next }
    { buf = buf $0 "\n" }
    END { flush() }
  ' "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
  sed -e '/# GaussDB 私有认证/,/# 换库：改 UPSTREAM 三项/d' \
      -e '/GAUSSDB_PROXY_UPSTREAM_/d' \
      -e 's|^  GAUSSDB_HOST: "ruilog-gaussdb-proxy"|  GAUSSDB_HOST: ""|' \
      -e 's|^  GAUSSDB_PORT: "36543"|  GAUSSDB_PORT: "8000"|' "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
  echo "[render] DB_DIALECT=${DB_DIALECT}，已移除 GaussDB 认证代理（Secret/Service/Deployment）"
fi

# __RESOLVER__ / __NAMESPACE__ 是 web 网关在容器启动时渲染的，不能在这里替换
if grep -n '__[A-Z0-9_]*__' "$OUT" | grep -vE '__RESOLVER__|__NAMESPACE__' >/dev/null 2>&1; then
  echo "[render] 仍有未替换的占位符：" >&2
  grep -n '__[A-Z0-9_]*__' "$OUT" | grep -vE '__RESOLVER__|__NAMESPACE__' | head -20 >&2
  exit 2
fi

echo "[render] 已生成 $OUT"
printf '[render] Deployment=%s  PVC=%s\n' "$(grep -c 'kind: Deployment' "$OUT")" "$(grep -c 'PersistentVolumeClaim' "$OUT")"
grep 'image:' "$OUT" | sort -u | sed 's/^/  /'
