#!/bin/sh
# 单镜像多服务：SERVICE_NAME 决定启动哪个服务（与 Python 版 ruilog-backend 一致）。
set -e

SVC="${SERVICE_NAME:-auth-service}"
JAR="/app/services/ruilog-${SVC}.jar"

if [ ! -f "$JAR" ]; then
  echo "[ruilog] 未找到服务 $SVC 的 jar：$JAR" >&2
  echo "[ruilog] 可用服务：" >&2
  ls /app/services 2>/dev/null | sed 's/^ruilog-//; s/\.jar$//' | sed 's/^/  - /' >&2
  exit 1
fi

# 驱动外挂：GaussDB 用 gsjdbc4（原生过认证码 10/12），MySQL 用 mysql-connector-j，
# 其余（PolarDB PG / 原生 PG）用标准 pgjdbc
EXT=/app/ext/postgres
if [ "$DB_FLAVOR" = "gaussdb" ]; then
  EXT=/app/ext/gaussdb
elif [ "$DB_DIALECT" = "mysql" ] || [ "$DB_DIALECT" = "polardb-mysql" ] \
     || [ "$DB_FLAVOR" = "mysql" ] || [ "$DB_FLAVOR" = "polardb-mysql" ]; then
  EXT=/app/ext/mysql
fi

echo "[ruilog] service=${SVC} driver=${EXT} jar=${JAR}"
exec java -Dloader.path="$EXT" $JAVA_OPTS -jar "$JAR"
