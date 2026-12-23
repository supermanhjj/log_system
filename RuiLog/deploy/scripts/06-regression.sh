#!/bin/sh
# 回归测试（Java 版 0.2.1）：部署完成后用一条命令验证「能用」而不是「起来了」。
#
# 覆盖 6 条主链路：
#   1. 登录与租户上下文
#   2. 数据源台账是否干净（没有 logger 名 / Pod 名冒充的数据源）
#   3. 告警误报（按需打日志的服务是否又报「日志静默」）
#   4. 智能检索 NL→PPL：生成 + 真正执行（不是只生成不跑）
#   5. 采集闭环：collector → MQ → ES → 检索命中
#   6. 平台自监测：服务心跳是否持续写入（判断静默监测机制本身是否成立）
#
# 用法：
#   export WEB_URL=http://127.0.0.1:18081
#   export COLLECTOR_KEY=$(cat /tmp/collector.key)
#   export HOST_NAME=desktop-control-plane      # 必须是 hosts 台账里的主机
#   export ES_URL=http://127.0.0.1:9201 ES_USER=elastic ES_PASS='RuiLog@2026'  # 可选，用于清理测试数据
#   sh deploy/scripts/06-regression.sh
#
# 退出码：0 全部通过；1 有失败项。测试写入的日志会按 marker 精确清理。
set -eu

: "${WEB_URL:?需要 export WEB_URL，例如 http://127.0.0.1:18081}"
TENANT="${TENANT:-log-system}"
ACCOUNT="${ADMIN_ACCOUNT:-admin}"
PASSWORD="${ADMIN_PASSWORD:-Admin@123}"
COLLECTOR_KEY="${COLLECTOR_KEY:-}"
HOST_NAME="${HOST_NAME:-}"
MARKER="regression-$(date +%Y%m%d%H%M%S)-$$"
FAIL=0
PASS=0

py() { command -v python3 >/dev/null 2>&1; }

ok() { PASS=$((PASS + 1)); echo "[ok]   $1"; }
bad() {
  FAIL=$((FAIL + 1))
  echo "[FAIL] $1"
  if [ $# -gt 1 ]; then echo "       $2"; fi
  return 0
}

# 从 stdin 的 JSON 里取字段，兼容 python3 / 无 python 时用 grep 兜底
jget() {
  key="$1"
  if py; then
    python3 -c 'import json,sys
d=json.load(sys.stdin)
for k in sys.argv[1].split("."):
    d = d[int(k)] if isinstance(d,list) else d.get(k)
    if d is None: break
if d is None: print("")
elif isinstance(d,str): print(d)
else: print(json.dumps(d))' "$key"
  else
    grep -o "\"${key}\"[^,}]*" | head -1 | sed 's/.*: *"\?//; s/"\?$//'
  fi
}

api() {
  method="$1"; path="$2"; body="${3:-}"
  if [ -n "$body" ]; then
    curl -s -X "$method" "$WEB_URL$path" -H 'Content-Type: application/json' \
      ${TOKEN:+-H "Authorization: Bearer $TOKEN"} -d "$body"
  else
    curl -s -X "$method" "$WEB_URL$path" ${TOKEN:+-H "Authorization: Bearer $TOKEN"}
  fi
}

echo "== 0. 环境 =="
echo "  WEB_URL=$WEB_URL  TENANT=$TENANT  MARKER=$MARKER"

echo "== 1. 登录与租户上下文 =="
LOGIN=$(api POST /api/auth/login "{\"account\":\"$ACCOUNT\",\"password\":\"$PASSWORD\"}" || true)
TOKEN=$(printf '%s' "$LOGIN" | jget token)
if [ -n "$TOKEN" ]; then ok "登录成功，拿到 token"; else bad "登录失败" "$LOGIN"; fi

TENANTS=$(api GET /api/system/tenants 2>/dev/null || true)
case "$TENANTS" in
  *"$TENANT"*) ok "租户 $TENANT 可见" ;;
  *) echo "[warn] 租户接口未返回 $TENANT（接口路径可能随版本变化，不阻塞）" ;;
esac

echo "== 2. 数据源台账是否干净 =="
SOURCES=$(api GET "/api/data/sources?tenant=$TENANT" || true)
if py; then
  BAD=$(printf '%s' "$SOURCES" | python3 -c '
import json,re,sys
try: d=json.load(sys.stdin)
except Exception: print("PARSE"); raise SystemExit
items=d.get("items") or d.get("sources") or []
bad=[]
for it in items:
    k=str(it.get("sourceKey") or it.get("source_key") or "")
    # 伪数据源：Java logger 全限定名、带 hash 后缀的 Pod 名、空值
    if not k: bad.append("(空)")
    elif re.match(r"^[a-z][a-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*){2,}$", k): bad.append(k)
    elif re.search(r"-[a-z0-9]{9,10}-[a-z0-9]{5}$", k): bad.append(k)
print("; ".join(bad[:10]))')
  if [ -z "$BAD" ]; then ok "数据源无 logger/Pod 名伪条目"; else bad "发现疑似伪数据源：${BAD}"; fi
else
  echo "[warn] 无 python3，跳过数据源形状校验"
fi

echo "== 3. 告警误报（日志静默）=="
EVENTS=$(api GET "/api/alarms/events?tenant=$TENANT&pageSize=200" || true)
if py; then
  SILENT=$(printf '%s' "$EVENTS" | python3 -c '
import json,sys
try: d=json.load(sys.stdin)
except Exception: print("PARSE"); raise SystemExit
items=d.get("items") or []
sil=[i for i in items if "静默" in str(i.get("name",""))]
print(len(sil))
for i in sil[:5]:
    print("       -", i.get("name"), i.get("firstSeen"), i.get("detail"))
' 2>/dev/null || echo PARSE)
  FIRST=$(printf '%s\n' "$SILENT" | head -1)
  if [ "$FIRST" = "0" ]; then
    ok "无「日志静默」误报"
  elif [ "$FIRST" = "PARSE" ]; then
    echo "[warn] 告警接口未返回可解析 JSON，跳过"
  else
    bad "存在 ${FIRST} 条「日志静默」事件（按需打日志的服务缺心跳时会误报）"
    printf '%s\n' "$SILENT" | tail -n +2
  fi
else
  echo "[warn] 无 python3，跳过告警校验"
fi

echo "== 4. 智能检索 NL→PPL：生成并执行 =="
for q in "查询最近 10 分钟的告警日志" "查询最近 10 分钟的错误日志" "按级别统计最近 1 小时"; do
  RESP=$(api POST /api/ai/nl2ppl "{\"tenant\":\"$TENANT\",\"question\":\"$q\"}" || true)
  ISOK=$(printf '%s' "$RESP" | jget ok)
  PPL=$(printf '%s' "$RESP" | jget ppl)
  if [ "$ISOK" = "true" ] && [ -n "$PPL" ]; then
    ok "生成「${q}」→ ${PPL}"
    # 只执行不带聚合的前两条，聚合语句单独验证
    case "$PPL" in
      stats*)
        RUN=$(api POST /api/search/pql "{\"tenant\":\"$TENANT\",\"pql\":\"$PPL\"}" || true)
        TOTAL=$(printf '%s' "$RUN" | jget total)
        if [ -n "$TOTAL" ]; then ok "执行聚合语句成功（total=${TOTAL}）"; else bad "聚合语句执行失败" "$RUN"; fi ;;
      *)
        NOW_TO=$(date -u +%Y-%m-%dT%H:%M:%S+00:00)
        FROM_TO=$(date -u -v-1H +%Y-%m-%dT%H:%M:%S+00:00 2>/dev/null || date -u -d '1 hour ago' +%Y-%m-%dT%H:%M:%S+00:00)
        RUN=$(api POST /api/search/pql "{\"tenant\":\"$TENANT\",\"pql\":\"$PPL\",\"timeRange\":{\"from\":\"$FROM_TO\",\"to\":\"$NOW_TO\"}}" || true)
        TOTAL=$(printf '%s' "$RUN" | jget total)
        if [ -n "$TOTAL" ]; then ok "执行语句成功（total=${TOTAL}）"; else bad "语句执行失败" "$RUN"; fi ;;
    esac
  else
    ERR=$(printf '%s' "$RESP" | jget error)
    bad "生成失败「${q}」：${ERR}" "$RESP"
  fi
done

echo "== 5. 采集闭环：collector → ES → 检索 =="
if [ -z "$COLLECTOR_KEY" ] || [ -z "$HOST_NAME" ]; then
  echo "[skip] 未提供 COLLECTOR_KEY / HOST_NAME"
else
  BODY="[{\"src_file\":\"/var/log/containers/regression_${TENANT}_r-0.log\",\"log\":\"$MARKER 回归测试日志 level=WARN\",\"host\":\"$HOST_NAME\",\"time\":\"now\"}]"
  ING=$(curl -s -X POST "$WEB_URL/ingest/collector" -H 'Content-Type: application/json' \
        -H "X-Collector-Key: $COLLECTOR_KEY" -d "$BODY" || true)
  case "$ING" in
    *'"accepted":0'*|*'error'*) bad "采集上报被拒" "$ING" ;;
    *) ok "采集上报被接受" ;;
  esac
  sleep 6
  # 关键词走 filters.keyword（顶层 keyword 不参与过滤，别被“total=10000”这种假命中骗了）
  HIT=$(api POST /api/search/query "{\"tenant\":\"$TENANT\",\"pageSize\":5,\"page\":1,\"filters\":{\"keyword\":\"$MARKER\"}}" || true)
  TOTAL=$(printf '%s' "$HIT" | jget total)
  if [ "$TOTAL" = "1" ]; then
    ok "检索精确命中测试日志（total=1）"
  elif [ -n "$TOTAL" ] && [ "$TOTAL" != "0" ]; then
    bad "命中条数不是 1（total=${TOTAL}），检查是否有重复写入" ""
  else
    bad "检索未命中，链路可能断在 MQ 或写入" "$HIT"
  fi
  MISS=$(api POST /api/search/query "{\"tenant\":\"$TENANT\",\"pageSize\":1,\"page\":1,\"filters\":{\"keyword\":\"no-such-log-$MARKER\"}}" || true)
  MT=$(printf '%s' "$MISS" | jget total)
  if [ "$MT" = "0" ]; then ok "不存在的关键词返回 0 条（过滤条件真实生效）"; else bad "不存在的关键词仍返回 ${MT} 条，关键词过滤未生效" ""; fi
fi

echo "== 6. 平台自监测：心跳日志 =="
if [ -n "${ES_URL:-}" ]; then
  HB=$(curl -s -u "${ES_USER:-elastic}:${ES_PASS:-}" -H 'Content-Type: application/json' \
    "$ES_URL/logs-$TENANT-*/_count" \
    -d '{"query":{"bool":{"filter":[{"match_phrase":{"message":"服务心跳"}},{"range":{"@timestamp":{"gte":"now-15m"}}}]}}}' || true)
  CNT=$(printf '%s' "$HB" | jget count)
  if [ -n "$CNT" ] && [ "$CNT" -gt 0 ] 2>/dev/null; then ok "近 15 分钟收到 ${CNT} 条服务心跳"; else bad "近 15 分钟无服务心跳，静默监测会误报" "$HB"; fi
else
  echo "[skip] 未提供 ES_URL，跳过心跳校验"
fi

echo "== 7. 清理测试数据 =="
if [ -n "${ES_URL:-}" ]; then
  DEL=$(curl -s -u "${ES_USER:-elastic}:${ES_PASS:-}" -H 'Content-Type: application/json' \
    -X POST "$ES_URL/logs-$TENANT-*/_delete_by_query?refresh=true&conflicts=proceed" \
    -d "{\"query\":{\"match_phrase\":{\"message\":\"$MARKER\"}}}" || true)
  DELN=$(printf '%s' "$DEL" | jget deleted)
  echo "  已删除测试日志 $DELN 条"
else
  echo "  [warn] 未提供 ES_URL，测试日志 $MARKER 需手工清理"
fi

echo
echo "== 结果：通过 $PASS 项，失败 $FAIL 项 =="
[ "$FAIL" -eq 0 ] || exit 1
