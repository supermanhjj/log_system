#!/bin/sh
# 镜像发布：多架构构建 + 推送云镜像仓库 + 生成 imagePullSecret。
#
# 为什么不用 load-images.sh：
#   现场/云平台的 K8s 节点不给 master 权限，也禁止 docker exec 进 control-plane
#   用 ctr import。镜像必须走云镜像仓库（ACR / SWR / Harbor），节点只做 pull。
#
# 用法：
#   REGISTRY=registry.cn-hangzhou.aliyuncs.com/ruilog TAG=0.9.0 \
#     sh deploy/release/push-images.sh
#
#   只构建不推送（离线校验用）：
#   PUSH=0 sh deploy/release/push-images.sh
#
# 产物：
#   - 多架构镜像（linux/amd64 + linux/arm64），现场 aarch64 节点可直接跑
#   - deploy/release/out/images.txt  镜像清单（含 digest，交付包要用）
#   - deploy/release/out/pull-secret.sh  imagePullSecret 生成脚本
set -e
REGISTRY="${REGISTRY:?需要设置 REGISTRY，例如 registry.cn-hangzhou.aliyuncs.com/ruilog}"
TAG="${TAG:-latest}"
PLATFORMS="${PLATFORMS:-linux/amd64,linux/arm64}"
PUSH="${PUSH:-1}"
HERE=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$HERE/deploy/release/out"
cd "$HERE"
mkdir -p "$OUT"

[ -f frontend/dist/index.html ] || {
  echo "[push] 缺少 frontend/dist/index.html，先执行 npm --prefix frontend run build"
  exit 1
}

BUILD_ARGS=""
[ "$PUSH" = "1" ] && BUILD_ARGS="--push"

build() {
  name="$1"; file="$2"; shift 2
  printf '[push] %s:%s (%s)\n' "$REGISTRY/$name" "$TAG" "$PLATFORMS"
  # shellcheck disable=SC2086
  docker buildx build --platform "$PLATFORMS" $BUILD_ARGS "$@" \
    -f "$file" -t "$REGISTRY/$name:$TAG" .
  printf '%s\n' "$REGISTRY/$name:$TAG" >> "$OUT/images.txt"
}

: > "$OUT/images.txt"
build ruilog-backend deploy/release/dockerfiles/backend.Dockerfile
build ruilog-web deploy/release/dockerfiles/web.Dockerfile

# Flink 作业镜像只有在需要集群内跑 Flink 时才构建；
# 用云 Flink/实时计算时不需要，现场也就不必拉这个大镜像。
if [ "${WITH_FLINK:-0}" = "1" ]; then
  printf '[push] %s:%s (context=flink-jobs)\n' "$REGISTRY/ruilog-flink" "$TAG"
  # shellcheck disable=SC2086
  docker buildx build --platform "$PLATFORMS" $BUILD_ARGS \
    -f flink-jobs/Dockerfile -t "$REGISTRY/ruilog-flink:$TAG" flink-jobs
  build ruilog-flink-job deploy/release/dockerfiles/flink-job.Dockerfile \
    --build-arg "FLINK_BASE=$REGISTRY/ruilog-flink:$TAG"
fi

cat > "$OUT/pull-secret.sh" <<'EOF'
#!/bin/sh
# 在目标命名空间生成 imagePullSecret。集群不给 master 权限时，
# 这一步只需命名空间内的 Secret 写权限（普通开发者角色即可）。
NS="${NS:-ruilog-managed}"
SECRET="${SECRET:-ruilog-registry}"
SERVER="${REGISTRY%%/*}"
USER="${REGISTRY_USER:?需要 REGISTRY_USER}"
PASS="${REGISTRY_PASS:?需要 REGISTRY_PASS}"

kubectl -n "$NS" create secret docker-registry "$SECRET" \
  --docker-server="$SERVER" --docker-username="$USER" --docker-password="$PASS" \
  --dry-run=client -o yaml | kubectl apply -f -

echo "已创建 $NS/$SECRET；在 Deployment 的 spec.template.spec 里加："
echo "  imagePullSecrets: [{ name: $SECRET }]"
EOF
chmod +x "$OUT/pull-secret.sh"

echo "[push] 镜像清单：$OUT/images.txt"
cat "$OUT/images.txt"
echo "[push] 下一步：把 images.txt 里的镜像地址写进 overlays/managed 的 images，"
echo "        并在目标命名空间生成 imagePullSecret：sh $OUT/pull-secret.sh"
