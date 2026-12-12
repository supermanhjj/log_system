#!/bin/sh
# 平台清单渲染：把 manifests/ruilog-managed.template.yaml 里的 __TOKEN__ 换成 deploy.env 的值。
#
# 用法：
#   cd scripts
#   cp ../deploy.env.example ../deploy.env && vi ../deploy.env
#   sh 00-render-platform.sh ../deploy.env
#
# 产物：
#   manifests/ruilog-managed.yaml —— 可直接 kubectl apply，或在 EDAS / ServiceStage 控制台导入
#
# 说明：token 列表从模板里自动扫，模板新增变量不需要改本脚本；
# 必填项缺一个就停，不生成半成品。
set -eu

ENVF="${1:?用法: sh 00-render-platform.sh <deploy.env>}"
BASE=$(cd "$(dirname "$0")/.." && pwd)
TPL="$BASE/manifests/ruilog-managed.template.yaml"
OUT="$BASE/manifests/ruilog-managed.yaml"

[ -f "$ENVF" ] || { echo "[render] 找不到 $ENVF" >&2; exit 2; }
[ -f "$TPL" ] || { echo "[render] 找不到 $TPL" >&2; exit 2; }

set -a
. "$ENVF"
set +a

required="IMAGE_PREFIX TAG DB_FLAVOR SEARCH_URL REDIS_HOST JWT_SECRET ADMIN_PASSWORD"
# DB_DIALECT 决定连库协议：gaussdb/postgres=原生 PG 语法，mysql=PolarDB MySQL（运行时改写 SQL）
DB_DIALECT="${DB_DIALECT:-postgres}"
for key in $required; do
  eval "v=\${$key-}"
  [ -n "$v" ] || { echo "[render] deploy.env 缺少必填项 $key" >&2; exit 2; }
done

# 数据库按 DB_FLAVOR 校验，不能两边都空
case "${DB_DIALECT}" in
  gaussdb|postgres|postgresql|pg|polardb|polardb-pg) ;;
  mysql|mariadb|polardb-mysql) ;;
  *) echo "[render] DB_DIALECT 只能是 gaussdb/postgres/mysql，当前：${DB_DIALECT}" >&2; exit 2 ;;
esac

case "${DB_FLAVOR}" in
  gaussdb)
    for key in GAUSSDB_HOST GAUSSDB_PORT GAUSSDB_USER GAUSSDB_DB GAUSSDB_PASSWORD; do
      eval "v=\${$key-}"
      [ -n "$v" ] || { echo "[render] DB_FLAVOR=gaussdb 时缺少必填项 $key" >&2; exit 2; }
    done
    ;;
  polardb)
    if [ "${DB_DIALECT}" = "mysql" ]; then
      for key in POLARDB_MYSQL_HOST POLARDB_MYSQL_PORT POLARDB_MYSQL_USER POLARDB_MYSQL_DB POLARDB_MYSQL_PASSWORD; do
        eval "v=\${$key-}"
        [ -n "$v" ] || { echo "[render] DB_DIALECT=mysql 时缺少必填项 $key" >&2; exit 2; }
      done
    else
      for key in POLARDB_HOST POLARDB_PORT POLARDB_USER POLARDB_DB POLARDB_PASSWORD; do
        eval "v=\${$key-}"
        [ -n "$v" ] || { echo "[render] DB_FLAVOR=polardb 时缺少必填项 $key" >&2; exit 2; }
      done
    fi
    ;;
  *)
    echo "[render] DB_FLAVOR 只能是 gaussdb 或 polardb，当前：${DB_FLAVOR}" >&2
    exit 2
    ;;
esac

cp "$TPL" "$OUT"

tokens=$(grep -o '__[A-Z0-9_]*__' "$OUT" | sed 's/^__//; s/__$//' | sort -u)
for key in $tokens; do
  eval "val=\${$key-}"
  case "$val" in
    *"|"*|*"&"*) echo "[render] $key 的值不能包含 | 或 &" >&2; exit 2 ;;
  esac
  sed "s|__${key}__|${val}|g" "$OUT" > "$OUT.tmp"
  mv "$OUT.tmp" "$OUT"
done

left=$(grep -o '__[A-Z0-9_]*__' "$OUT" | sort -u || true)
if [ -n "$left" ]; then
  echo "[render] 渲染后仍有未替换占位符：" >&2
  echo "$left" >&2
  exit 2
fi

echo "[render] 已生成 $OUT"
echo "[render] 镜像 ${IMAGE_PREFIX}/backend:${TAG} 、 ${IMAGE_PREFIX}/frontend:${TAG}"
echo "[render] 数据库 ${DB_FLAVOR}（方言 ${DB_DIALECT}）"
