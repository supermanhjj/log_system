#!/bin/sh
# RuiLog backend 启动入口：
#   CONFIG_SOURCE=env   -> 保持原有行为，执行 K8s command / compose command
#   CONFIG_SOURCE=nacos -> 先从 Nacos 拉 YAML，导出为环境变量，再启动
set -eu

CONFIG_SOURCE="${CONFIG_SOURCE:-env}"
APP_ROOT="${APP_ROOT:-/app}"

if [ "$CONFIG_SOURCE" = "nacos" ]; then
  if [ -z "${SERVICE_NAME:-}" ]; then
    echo "[entrypoint] CONFIG_SOURCE=nacos 时必须设置 SERVICE_NAME" >&2
    exit 1
  fi
  ENV_FILE="$(mktemp /tmp/ruilog-nacos-env.XXXXXX)"
  trap 'rm -f "$ENV_FILE"' EXIT INT TERM
  python "$APP_ROOT/services/_nacos_bootstrap.py" --service "$SERVICE_NAME" --export-env "$ENV_FILE"
  set -a
  . "$ENV_FILE"
  set +a
  rm -f "$ENV_FILE"
  trap - EXIT INT TERM
fi

# K8s command / compose command 传入的参数原样执行
if [ "$#" -gt 0 ]; then
  exec "$@"
fi

# Nacos 模式没有 command；按 SERVICE_NAME 启动对应 FastAPI 服务
if [ "$CONFIG_SOURCE" = "nacos" ]; then
  cd "$APP_ROOT/services/${SERVICE_NAME:?}"
  exec uvicorn app.main:app --host 0.0.0.0 --port "${PORT:-8000}"
fi

# env 模式没有 command：保持镜像默认行为，给出明确提示而不是静默退出
echo "[entrypoint] CONFIG_SOURCE=env 且没有 command；请通过 K8s command 指定服务" >&2
exit 1
