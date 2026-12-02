#!/usr/bin/env sh
# ES 7 / ES 8 兼容冒烟入口：同一套动作打到指定引擎。
#
# 用法：
#   sh scripts/es-compat-check.sh es7      # 打 9200（默认无认证）
#   sh scripts/es-compat-check.sh es8      # 打 9201（默认 elastic / RuiLog@2026）
#   sh scripts/es-compat-check.sh all
#
# 可覆盖的环境变量：
#   ES7_URL / ES8_URL / ES8_USER / ES8_PASSWORD / SMOKE_IMAGE
# 说明：冒烟在 ruilog-backend 镜像里跑（镜像自带 httpx 等依赖），
#      代码用 -v 挂载当前仓库，因此验证的是工作区代码而不是旧镜像内容。
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SMOKE_IMAGE=${SMOKE_IMAGE:-ruilog-backend:0.9.1-arm64}
ES7_URL=${ES7_URL:-http://host.docker.internal:9200}
ES8_URL=${ES8_URL:-http://host.docker.internal:9201}
ES8_USER=${ES8_USER:-elastic}
ES8_PASSWORD=${ES8_PASSWORD:-RuiLog@2026}

run_es7() {
    echo "=== ES7 ($ES7_URL)"
    docker run --rm --user root \
        -v "$ROOT":/src -w /src/services/ingest-service -e PYTHONPATH=. \
        -e SEARCH_URL="$ES7_URL" -e SMOKE_TENANT=smoke7 \
        "$SMOKE_IMAGE" python /src/scripts/smoke-es-compat.py
}

run_es8() {
    echo "=== ES8 ($ES8_URL)"
    docker run --rm --user root \
        -v "$ROOT":/src -w /src/services/ingest-service -e PYTHONPATH=. \
        -e SEARCH_URL="$ES8_URL" -e SEARCH_USER="$ES8_USER" -e SEARCH_PASSWORD="$ES8_PASSWORD" \
        -e SMOKE_TENANT=smoke8 \
        "$SMOKE_IMAGE" python /src/scripts/smoke-es-compat.py
}

case "${1:-all}" in
    es7) run_es7 ;;
    es8) run_es8 ;;
    all) run_es7; run_es8 ;;
    *) echo "用法: $0 es7|es8|all" >&2; exit 2 ;;
esac
