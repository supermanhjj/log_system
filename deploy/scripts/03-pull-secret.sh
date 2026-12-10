#!/bin/sh
# 生成 imagePullSecret（仅在平台未预置凭证、且镜像仓库私有时补建；平台免密/预置时跳过）。
#
# 用法：
#   export NS=ruilog-managed
#   export REGISTRY_SERVER=registry.cn-hangzhou.aliyuncs.com
#   export REGISTRY_USER=xxx REGISTRY_PASS=xxx
#   sh 03-pull-secret.sh
#
# 控制台已经预置了凭证（EDAS「镜像凭证」/ ServiceStage「密钥」）时，
# 本步骤跳过，只要清单里的 imagePullSecrets 名字与预置 Secret 一致即可。
set -eu

NS="${NS:-ruilog-managed}"
SECRET="${SECRET:-ruilog-registry}"
: "${REGISTRY_SERVER:?需要 export REGISTRY_SERVER，例如 registry.cn-hangzhou.aliyuncs.com}"
: "${REGISTRY_USER:?需要 export REGISTRY_USER}"
: "${REGISTRY_PASS:?需要 export REGISTRY_PASS}"

if ! command -v kubectl >/dev/null 2>&1; then
  echo "[pull-secret] 本机没有 kubectl。请在控制台创建 Secret：" >&2
  echo "  名称=$SECRET 类型=docker-registry 仓库地址=$REGISTRY_SERVER" >&2
  exit 2
fi

kubectl -n "$NS" create secret docker-registry "$SECRET" \
  --docker-server="$REGISTRY_SERVER" \
  --docker-username="$REGISTRY_USER" \
  --docker-password="$REGISTRY_PASS" \
  --dry-run=client -o yaml | kubectl apply -f -

echo "[pull-secret] 已写入 $NS/$SECRET"
