#!/bin/sh
# 部署后验收：Web、接入网关、采集器 key、ES 索引四件事一次查完（Java 版 0.2.0）。
#
# 用法：
#   export WEB_URL=http://10.0.0.20            # SLB/ELB 内网地址
#   export COLLECTOR_KEY=xxx                   # 可选；不设置时用于验证无凭证 401
#   export TEST_NAMESPACE=prod-order           # 已建好映射的业务 namespace
#   sh 04-verify.sh
set -eu

: "${WEB_URL:?需要 export WEB_URL，例如 http://10.0.0.20}"
# COLLECTOR_KEY 允许为空：不设置时用于验证 /heartbeat 必须返回 401
COLLECTOR_KEY="${COLLECTOR_KEY:-}"
TEST_NS="${TEST_NAMESPACE:-}"
FAIL=0

check() {
  name="$1"; shift
  if "$@" >/dev/null 2>&1; then echo "[ok]   $name"; else echo "[FAIL] $name"; FAIL=1; fi
}

echo "== 1. Web 控制台 =="
code=$(curl -s -o /dev/null -w '%{http_code}' "$WEB_URL/index.html" || true)
echo "  GET $WEB_URL/index.html -> $code"
[ "$code" = "200" ] || { echo "  Web 未返回 200，先查 web Pod 与 SLB 后端"; FAIL=1; }

echo "== 2. 采集接入通道（经网关 80 端口转发）=="
if [ -n "$COLLECTOR_KEY" ]; then
  HB_EXPECT=200
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$WEB_URL/heartbeat" \
    -H 'Content-Type: application/json' -H "X-Collector-Key: $COLLECTOR_KEY" \
    -d '{"hostname":"verify-agent","tenant":"'"${TENANT:-i6000}"'","status":"online"}' || true)
else
  HB_EXPECT=401
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$WEB_URL/heartbeat" \
    -H 'Content-Type: application/json' \
    -d '{"hostname":"verify-agent","tenant":"'"${TENANT:-i6000}"'","status":"online"}' || true)
fi
echo "  POST $WEB_URL/heartbeat -> $code"
[ "$code" = "$HB_EXPECT" ] || { echo "  期望 $HB_EXPECT：未设置 COLLECTOR_KEY 时应返回 401 证明鉴权生效，设置后应返回 200；否则查网关转发和 agent-service"; FAIL=1; }

echo "== 3. 采集器 key 与租户归属 =="
if [ -n "$TEST_NS" ]; then
  BODY='[{"src_file":"/var/log/containers/verify-pod_'"$TEST_NS"'_verify-0.log","log":"ruilog verify message","host":"verify-node","time":"now"}]'
  RESP=$(curl -s -X POST "$WEB_URL/ingest/collector" \
    -H 'Content-Type: application/json' \
    -H "X-Collector-Key: $COLLECTOR_KEY" \
    -d "$BODY" || true)
  echo "  POST /ingest/collector -> $RESP"
  case "$RESP" in
    *'"accepted"'*) echo "  key 有效，租户归属正常" ;;
    *401*|*Unauthorized*) echo "  key 无效：检查 Web 里创建的 key 与 Secret"; FAIL=1 ;;
    *) echo "  被拒收：多为 namespace 未建映射，按返回的 reason 处理"; FAIL=1 ;;
  esac
else
  echo "  （跳过：未设置 TEST_NAMESPACE）"
fi

echo "== 4. 检索侧索引 =="
if [ -n "${SEARCH_URL:-}" ]; then
  AUTH=""
  if [ -n "${SEARCH_USER:-}" ]; then AUTH="-u ${SEARCH_USER}:${SEARCH_PASSWORD}"; fi
  # shellcheck disable=SC2086
  curl -s $AUTH -k "$SEARCH_URL/_cat/indices/logs-*?v&h=index,docs.count,store.size" || true
else
  echo "  （跳过：未设置 SEARCH_URL）"
fi

echo
if [ "$FAIL" = "0" ]; then
  echo "[verify] 全部通过。下一步按部署手册第八章做采集端接入。"
else
  echo "[verify] 有未通过项，按部署手册第十章常见问题排查。" >&2
  exit 1
fi
