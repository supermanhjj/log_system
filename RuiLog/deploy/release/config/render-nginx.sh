#!/bin/sh
# web Pod 的 initContainer：把网关模板渲染成 nginx 正式配置。
#
# 为什么要渲染而不是烤死配置：DNS 地址与命名空间都是运行期才知道的，
# 换集群、换命名空间都不该重建镜像。
#
# 输入（全部来自 env，缺一即失败，不生成半成品）：
#   POD_NAMESPACE   downward API 注入的当前命名空间
#   NGINX_RESOLVER  可选；留空时自动取 /etc/resolv.conf 第一个 nameserver
# 产物：/etc/nginx/conf.d/default.conf
set -eu

TPL="${NGINX_TEMPLATE:-/app/config/nginx-k8s.conf}"
OUT="${NGINX_OUTPUT:-/etc/nginx/conf.d/default.conf}"
NS="${POD_NAMESPACE:-}"
RES="${NGINX_RESOLVER:-}"

[ -f "$TPL" ] || { echo "[web] 网关模板不存在：$TPL" >&2; exit 1; }
[ -n "$NS" ] || { echo "[web] POD_NAMESPACE 为空" >&2; exit 1; }

if [ -z "$RES" ]; then
  RES=$(awk '/^nameserver/ {print $2; exit}' /etc/resolv.conf 2>/dev/null || true)
fi
[ -n "$RES" ] || { echo "[web] 未取到 DNS nameserver，请显式配置 NGINX_RESOLVER" >&2; exit 1; }

mkdir -p "$(dirname "$OUT")"
sed -e "s|__RESOLVER__|$RES|g" -e "s|__NAMESPACE__|$NS|g" "$TPL" > "$OUT"

# 占位符没换干净就退出，避免带着 __XXX__ 起 nginx（表现为 502 且难查）
if grep -q '__[A-Z][A-Z0-9_]*__' "$OUT"; then
  echo "[web] 渲染后仍有未替换占位符：" >&2
  grep -o '__[A-Z][A-Z0-9_]*__' "$OUT" | sort -u >&2
  exit 1
fi

echo "[web] rendered $OUT resolver=$RES namespace=$NS" >&2
