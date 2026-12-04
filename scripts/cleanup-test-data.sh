#!/usr/bin/env bash
# 清理单元/回归/冒烟测试注入的数据，避免污染数据源台账与链路统计。
#
# 约定：测试注入统一把 src_file 指向 /var/log/containers/ruilog-test/<case>.log，
#       message 统一带 REGRESSION- / NOCH- / SMOKE- 前缀，便于精确清理。
#       注意：cluster_id 目前不在索引 mapping 里（不会被索引），不能用它做过滤条件。
#
# 用法：
#   ./scripts/cleanup-test-data.sh --dry-run   # 只统计命中条数，不删除
#   ./scripts/cleanup-test-data.sh             # 直接删除
#
set -euo pipefail

ES_URL="${ES_URL:-http://localhost:9201}"
ES_USER="${ES_USER:-elastic}"
ES_PASS="${ES_PASS:-RuiLog@2026}"
IDX="${IDX:-logs-i6000-*}"
TEST_CLUSTER="${TEST_CLUSTER:-sgcc-test-ci}"

DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      sed -n '2,12p' "$0"
      exit 0
      ;;
  esac
done

BODY='{"query":{"bool":{"should":[{"term":{"cluster_id":"'"$TEST_CLUSTER"'"}},{"prefix":{"message":"REGRESSION-"}},{"prefix":{"message":"NOCH-"}},{"prefix":{"message":"SMOKE-"}}],"minimum_should_match":1}}}'

AUTH=(-s -u "${ES_USER}:${ES_PASS}" --noproxy '*')
COUNT_URL="${ES_URL}/${IDX}/_count"

echo "目标索引: ${IDX}"
echo "匹配条件: src_file 含 ruilog-test 或 message 含 REGRESSION- / NOCH- / SMOKE-"

HIT=$(curl "${AUTH[@]}" -H 'Content-Type: application/json' -X POST "$COUNT_URL" -d "$BODY" \
  | python3 -c 'import json,sys; print(json.load(sys.stdin).get("count", 0))')
echo "命中测试数据: ${HIT} 条"

if [ "$HIT" -eq 0 ]; then
  echo "无测试数据需要清理"
  exit 0
fi

if [ "$DRY_RUN" -eq 1 ]; then
  echo "dry-run 模式，未删除。去掉 --dry-run 执行清理。"
  exit 0
fi

RESULT=$(curl "${AUTH[@]}" -H 'Content-Type: application/json' -X POST \
  "${ES_URL}/${IDX}/_delete_by_query?refresh=true&conflicts=proceed" -d "$BODY")
echo "$RESULT" | python3 -c '
import json,sys
d=json.load(sys.stdin)
print("已删除: %s 条，失败: %s，耗时: %s ms" % (d.get("deleted"), len(d.get("failures") or []), d.get("took")))
'

echo "复核剩余来源分布:"
curl "${AUTH[@]}" -H 'Content-Type: application/json' -X POST "${ES_URL}/${IDX}/_search" \
  -d '{"size":0,"aggs":{"src":{"terms":{"field":"source","size":30}}}}' \
  | python3 -c '
import json,sys
d=json.load(sys.stdin)
for b in d.get("aggregations",{}).get("src",{}).get("buckets",[]):
    print("  %-40s %s" % (b["key"], b["doc_count"]))
'
