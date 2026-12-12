#!/bin/sh
# 索引模板与 ILM 生命周期初始化（只支持 Elasticsearch 7.x / 8.x）。
#
# 用法：
#   export SEARCH_URL=https://es内网地址:9200
#   export SEARCH_USER=elastic SEARCH_PASSWORD=xxx
#   export SEARCH_INSECURE=true        # 自签证书/内网 HTTP 时置 true
#   sh 02-apply-template.sh
#
# 说明：
#   1) 模板 priority=205，覆盖 ES 7 自动创建的 .ds-* 数据流模板；
#      必须先建模板再写数据，否则脏字段会先落成错误类型。
#   2) ILM 策略 ruilog-detail-retention 在这里先播种 90 天，
#      后续在“存储配置”页改保留期时，system-service 会重写该策略并绑定存量索引。
#   3) 本脚本不再支持 OpenSearch；云上统一使用 Elasticsearch 引擎。
#   4) 安装前会删除旧版模板 ruilog-logs（与 logs-daily-template 同优先级，
#      同名匹配会导致 ES 拒绝安装）；脚本可重复执行。
set -eu

: "${SEARCH_URL:?需要 export SEARCH_URL，例如 https://10.0.0.10:9200}"
BASE=$(cd "$(dirname "$0")/.." && pwd)

AUTH=""
if [ -n "${SEARCH_USER:-}" ] && [ -n "${SEARCH_PASSWORD:-}" ]; then
  AUTH="-u ${SEARCH_USER}:${SEARCH_PASSWORD}"
fi
INSECURE=""
[ "${SEARCH_INSECURE:-false}" = "true" ] && INSECURE="-k"

RETENTION_DAYS="${SEARCH_RETENTION_DAYS:-90}"
# 分片/副本由部署参数注入：模板里的数字不再写死，3 节点生产必须给 1 副本，否则无冗余。
SHARDS="${SEARCH_SHARDS:-1}"
REPLICAS="${SEARCH_REPLICAS:-0}"
case "$SHARDS" in ''|*[!0-9]*) echo "[search] SEARCH_SHARDS 必须是正整数，收到 '$SHARDS'" >&2; exit 1;; esac
case "$REPLICAS" in ''|*[!0-9]*) echo "[search] SEARCH_REPLICAS 必须是非负整数，收到 '$REPLICAS'" >&2; exit 1;; esac
[ "$SHARDS" -ge 1 ] || { echo "[search] SEARCH_SHARDS 必须 >= 1" >&2; exit 1; }

TEMPLATE=$(mktemp)
trap 'rm -f "$TEMPLATE"' EXIT
sed -e "s/\"number_of_shards\": 1,/\"number_of_shards\": ${SHARDS},/" \
    -e "s/\"number_of_replicas\": 0,/\"number_of_replicas\": ${REPLICAS},/" \
    "$BASE/init/search/elasticsearch/logs-template.json" > "$TEMPLATE"

echo "[search] url=$SEARCH_URL retention=${RETENTION_DAYS}d shards=$SHARDS replicas=$REPLICAS"
[ "$REPLICAS" -eq 0 ] && echo "[search] 提示：replicas=0 只适合单节点/测试环境；生产 3 节点请设置 SEARCH_REPLICAS=1"

echo "[search] 1/4 连通性"
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH "$SEARCH_URL/_cluster/health?pretty" | head -20

echo "[search] 2/4 关闭自动创建索引（只放行 logs-*）"
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH -XPUT "$SEARCH_URL/_cluster/settings" \
  -H 'Content-Type: application/json' \
  -d '{"persistent":{"action.auto_create_index":"+logs-*,-*"}}' >/dev/null || true

echo "[search] 3/4 安装 ILM 策略 ruilog-detail-retention（${RETENTION_DAYS} 天删除）"
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH -XPUT "$SEARCH_URL/_ilm/policy/ruilog-detail-retention" \
  -H 'Content-Type: application/json' \
  -d "{\"policy\":{\"phases\":{\"hot\":{\"min_age\":\"0ms\",\"actions\":{\"set_priority\":{\"priority\":100}}},\"delete\":{\"min_age\":\"${RETENTION_DAYS}d\",\"actions\":{\"delete\":{}}}}}}"

echo
echo "[search] 清理旧版模板 ruilog-logs（同优先级会导致新模板安装被拒）"
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH -XDELETE "$SEARCH_URL/_index_template/ruilog-logs" >/dev/null 2>&1 || true

echo "[search] 4/4 安装索引模板 logs-daily-template（shards=${SHARDS} replicas=${REPLICAS}）"
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH -XPUT "$SEARCH_URL/_index_template/logs-daily-template" \
  -H 'Content-Type: application/json' \
  --data-binary @"$TEMPLATE"

echo
echo "[search] 完成。校验："
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH "$SEARCH_URL/_index_template/logs-daily-template?pretty" | head -30
# shellcheck disable=SC2086
curl -fsS $INSECURE $AUTH "$SEARCH_URL/_ilm/policy/ruilog-detail-retention?pretty" | head -20
