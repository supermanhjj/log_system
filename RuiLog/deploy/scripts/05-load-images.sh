#!/bin/sh
# 离线镜像导入：把 images/ 下的双架构镜像包 load 到本机，再按需推到私有仓库。
#
# 用法：
#   sh 05-load-images.sh x86_64                      # 只在本机 load
#   sh 05-load-images.sh aarch64 harbor.local       # load 并重打 tag（前缀按现场仓库）
#   PUSH=1 sh 05-load-images.sh aarch64 harbor.local/ruilog   # 再推仓库
#
# 说明：云上 EDAS/ServiceStage 推荐直接从 ACR/SWR 拉镜像（推镜像用
#       deploy/release/push-images.sh）；本脚本给「现场只有私有仓库」的场景用。
set -eu

ARCH="${1:-x86_64}"
TARGET="${2:-}"
BASE=$(cd "$(dirname "$0")/.." && pwd)
TAR="$BASE/images/$ARCH/ruilog-java-images-$ARCH.tar.gz"

case "$ARCH" in
  x86_64) IMG_ARCH=amd64 ;;
  aarch64) IMG_ARCH=arm64 ;;
  *) echo "用法: sh 05-load-images.sh x86_64|aarch64 [目标仓库前缀]" >&2; exit 2 ;;
esac

[ -f "$TAR" ] || { echo "[load] 找不到 $TAR" >&2; exit 2; }

echo "[load] 当前机器架构：$(uname -m)；镜像包架构：$IMG_ARCH"
if [ "$(uname -m)" != "$ARCH" ]; then
  echo "[load] 注意：在 $(uname -m) 机器上导入 $IMG_ARCH 镜像只用于转运，不能在本机直接运行"
fi

echo "[load] 导入 $TAR"
gzip -dc "$TAR" | docker load

echo "[load] 已导入："
docker images | grep -E 'ruilog-java/(backend|frontend)|ruilog-fluent-bit' | head

if [ -n "$TARGET" ]; then
  for repo in ruilog-java/backend ruilog-java/frontend ruilog-fluent-bit; do
    src="$repo:0.2.0-$IMG_ARCH"
    dst="$TARGET/$repo:0.2.0"
    echo "[tag] $src -> $dst"
    docker tag "$src" "$dst"
    if [ "${PUSH:-0}" = "1" ]; then
      echo "[push] $dst"
      docker push "$dst"
    fi
  done
  [ "${PUSH:-0}" = "1" ] || echo "[hint] 只打了 tag，未推送。需要推送时加 PUSH=1 重跑本脚本"
fi

echo "[load] 完成"
