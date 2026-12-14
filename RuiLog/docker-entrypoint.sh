#!/bin/sh
# 单镜像多服务：SERVICE_NAME 决定启动哪个服务（本地开发与云上共用）。
set -e

SVC="${SERVICE_NAME:-auth-service}"
JAR="/app/services/ruilog-${SVC}.jar"

if [ ! -f "$JAR" ]; then
  echo "[ruilog] 未找到服务 $SVC 的 jar：$JAR" >&2
  echo "[ruilog] 可用服务：" >&2
  ls /app/services 2>/dev/null | sed 's/^ruilog-//; s/\.jar$//' | sed 's/^/  - /' >&2
  exit 1
fi

# ---------------------------------------------------------------------------
# 驱动外挂：GaussDB 用 gsjdbc4（原生过认证码 10/12），MySQL 用 mysql-connector-j，
# 其余（PolarDB PG / 原生 PG）用标准 pgjdbc。
#
# 关键：驱动目录必须在 JVM 启动前确定，所以 DB_FLAVOR/DB_DIALECT 只能来自容器 env
# （ConfigMap 注入），写在 Nacos 里来不及——那时 JVM 已经带着错的驱动起来了，
# 表现是 GaussDB 报 "Invalid or unsupported by client SCRAM mechanisms"。
# ---------------------------------------------------------------------------
lower() {
  echo "$1" | tr '[:upper:]' '[:lower:]'
}

FLAVOR="$(lower "${DB_FLAVOR:-}")"
DIALECT="$(lower "${DB_DIALECT:-}")"

# 未替换的占位符（<DB_FLAVOR> 之类）比空值更危险：能匹配上分支却加载错驱动
case "${FLAVOR}${DIALECT}" in
  *"<"*|*">"*)
    echo "[ruilog] 数据库驱动参数仍是未替换的占位符：DB_FLAVOR='${DB_FLAVOR}' DB_DIALECT='${DB_DIALECT}'" >&2
    echo "[ruilog] 请在启动清单的 ConfigMap 里填真实值（华为云 gaussdb/gaussdb，阿里云 polardb/mysql）" >&2
    exit 1
    ;;
esac

if [ -z "$FLAVOR" ] && [ -z "$DIALECT" ]; then
  # 双空不再静默回落 PG：现场漏配时会连错库（表现是 SCRAM 失败/权限报错），
  # 必须显式声明本地开发才允许用标准 PostgreSQL 驱动
  case "$(lower "${DB_LOCAL_DEV:-}")" in
    1|true|yes|on)
      EXT=/app/ext/postgres
      echo "[ruilog] DB_LOCAL_DEV=${DB_LOCAL_DEV}，按本地开发使用标准 PostgreSQL 驱动" >&2
      ;;
    *)
      echo "[ruilog] 未配置 DB_FLAVOR/DB_DIALECT：云上必须显式指定（华为云 gaussdb/gaussdb，阿里云 polardb/mysql）" >&2
      echo "[ruilog] 仅本地开发可设 DB_LOCAL_DEV=1 使用标准 PostgreSQL 驱动" >&2
      exit 1
      ;;
  esac
else
  if [ -z "$FLAVOR" ] || [ -z "$DIALECT" ]; then
    echo "[ruilog] 数据库驱动参数不完整：DB_FLAVOR='${DB_FLAVOR}' DB_DIALECT='${DB_DIALECT}'，两个必须同时配置" >&2
    exit 1
  fi

  case "${FLAVOR}/${DIALECT}" in
    gaussdb/gaussdb|gaussdb/postgres|gaussdb/postgresql|gaussdb/pg)
      EXT=/app/ext/gaussdb
      ;;
    polardb/mysql|mysql/mysql|mariadb/mysql|polardb-mysql/mysql|polardb_mysql/mysql)
      EXT=/app/ext/mysql
      ;;
    polardb/postgres|polardb/postgresql|polardb/pg|postgres/postgres|postgres/postgresql|postgres/pg)
      EXT=/app/ext/postgres
      ;;
    *)
      echo "[ruilog] 不支持的数据库驱动组合：DB_FLAVOR='${DB_FLAVOR}' DB_DIALECT='${DB_DIALECT}'" >&2
      echo "[ruilog] 支持：gaussdb/gaussdb、polardb/mysql、polardb/postgres" >&2
      exit 1
      ;;
  esac
fi

if [ ! -d "$EXT" ]; then
  echo "[ruilog] 驱动目录不存在：${EXT}" >&2
  echo "[ruilog] 镜像内可用目录：" >&2
  ls /app/ext 2>/dev/null | sed 's/^/  - /' >&2
  exit 1
fi

if ! ls "$EXT"/*.jar >/dev/null 2>&1; then
  echo "[ruilog] 驱动目录为空：${EXT}" >&2
  exit 1
fi

echo "[ruilog] service=${SVC} flavor=${FLAVOR:-default} dialect=${DIALECT:-default} driver=${EXT} jar=${JAR}"
exec java -Dloader.path="$EXT" $JAVA_OPTS -jar "$JAR"