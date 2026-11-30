#!/bin/sh
# 交付包生成：云托管形态（apps-only）。对应现场批注「交付内容缺失」的整改。
#
# 用法： sh deploy/release/package-managed.sh 0.9.0
# 产物： dist/ruilog-managed-deploy-<ver>.tar.gz
#
# 与旧的 package.sh 的差别：
#   1) 交付物是「应用清单 + 初始化资产 + 参数模板」，不再附带集群内中间件；
#   2) 清单是**渲染好的 yml**，现场不需要 kubectl/kustomize 现场拼装；
#   3) 所有脚本都 chmod +x 且用 POSIX sh，避免「脚本不可执行」；
#   4) 单独的 tools/ 目录放运维工具与说明，不和应用混在一起。
set -e
VER="${1:-0.9.0}"
HERE=$(cd "$(dirname "$0")/../.." && pwd)
cd "$HERE"
OUT="dist"
NAME="ruilog-managed-deploy-$VER"
rm -rf "$OUT/$NAME"
mkdir -p "$OUT/$NAME"

# ---------------------------------------------------------------------------
# 1. 应用清单（渲染好的 yml，零 PVC / 零 StatefulSet）
# ---------------------------------------------------------------------------
mkdir -p "$OUT/$NAME/manifests"
cp deploy/k8s/platform/rendered/ruilog-managed.yaml "$OUT/$NAME/manifests/"
cp deploy/k8s/platform/rendered/ruilog-managed-mysql.yaml "$OUT/$NAME/manifests/"

# ---------------------------------------------------------------------------
# 2. 初始化资产：数据库、索引模板、MQ topic
# ---------------------------------------------------------------------------
mkdir -p "$OUT/$NAME/init/sql" "$OUT/$NAME/init/search" "$OUT/$NAME/init/mq" "$OUT/$NAME/init/polardb" "$OUT/$NAME/init/gaussdb"
cp deploy/sql/ruilog-schema-pgcompat.sql "$OUT/$NAME/init/sql/"
cp deploy/sql/ruilog-schema-mysql.sql "$OUT/$NAME/init/sql/"
cp deploy/cloud/polardb/polardb-compat-check.sql "$OUT/$NAME/init/polardb/"
cp deploy/cloud/polardb/polardb-mysql-compat-check.sql "$OUT/$NAME/init/polardb/"
cp deploy/cloud/gaussdb/gaussdb-compat-check.sql "$OUT/$NAME/init/gaussdb/"
cp -r deploy/shared/opensearch/index-templates "$OUT/$NAME/init/search/opensearch"
cp -r deploy/shared/elasticsearch/index-templates "$OUT/$NAME/init/search/elasticsearch"
cp deploy/shared/scripts/opensearch/apply-logs-template.sh "$OUT/$NAME/init/search/opensearch/"
chmod +x "$OUT/$NAME/init/search/opensearch/apply-logs-template.sh"
cat > "$OUT/$NAME/init/mq/README.md" <<'EOF'
# Topic 初始化（按现场 MQ 类型二选一）

## 阿里云 RocketMQ
控制台创建 Topic（或 mqadmin）：
- Topic：`ruilog-logs-raw`（RocketMQ 不允许 `.`，Kafka 的 `ruilog.logs.raw` 会自动归一化）
- 写队列 ≥ 4，读队列 ≥ 4
- 死信：`ruilog-logs-dlq`

## 华为云 Kafka(DMS)
- Topic：`ruilog.logs.raw`、`ruilog.logs.dlq`
- 分区 ≥ 3，副本 ≥ 2（单节点测试可 1）
EOF

# ---------------------------------------------------------------------------
# 3. 配置中心配置（阿里云 ACM/Nacos、华为云 CSE 通用键值清单）
# ---------------------------------------------------------------------------
mkdir -p "$OUT/$NAME/config-center"
cp deploy/cloud/config-center/ruilog-application.yaml "$OUT/$NAME/config-center/"
cp deploy/cloud/config-center/README.md "$OUT/$NAME/config-center/"

# ---------------------------------------------------------------------------
# 4. 云平台部署参数模板
# ---------------------------------------------------------------------------
mkdir -p "$OUT/$NAME/cloud/edas" "$OUT/$NAME/cloud/servicestage"
cp deploy/cloud/edas/* "$OUT/$NAME/cloud/edas/" 2>/dev/null || true
cp deploy/cloud/servicestage/* "$OUT/$NAME/cloud/servicestage/" 2>/dev/null || true

# ---------------------------------------------------------------------------
# 5. 运维脚本（全部可执行）
# ---------------------------------------------------------------------------
mkdir -p "$OUT/$NAME/scripts"
cat > "$OUT/$NAME/scripts/01-init-db.sh" <<'EOF'
#!/bin/sh
# 数据库初始化：阿里云 PolarDB MySQL 5.7 / 华为云 GaussDB(PG 兼容)
# 密码从环境变量读，不进脚本。DB_DIALECT=mysql 时走 MySQL 分支。
DIALECT="${DB_DIALECT:-postgres}"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
SQL_DIR="$SCRIPT_DIR/../init/sql"

case "$DIALECT" in
  mysql)
    : "${MYSQL_HOST:?}" "${MYSQL_USER:?}" "${MYSQL_DB:?}" "${MYSQL_PASSWORD:?}"
    MYSQL_PORT="${MYSQL_PORT:-3306}"
    MYSQL_SSLMODE="${MYSQL_SSLMODE:-required}"
    # mysql 客户端 SSL 参数：required/verify_ca/verify_identity 与 PolarDB 控制台一致
    echo "[1/2] PolarDB MySQL 5.7 兼容性自检"
    mysql --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" \
      --ssl-mode="$MYSQL_SSLMODE" "$MYSQL_DB" \
      < "$SCRIPT_DIR/../init/polardb/polardb-mysql-compat-check.sql"
    echo "[2/2] 初始化业务表"
    mysql --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" \
      --ssl-mode="$MYSQL_SSLMODE" "$MYSQL_DB" < "$SQL_DIR/ruilog-schema-mysql.sql"
    ;;
  postgres|gaussdb)
    : "${POLARDB_HOST:?}" "${POLARDB_USER:?}" "${POLARDB_DB:?}" "${POLARDB_PASSWORD:?}"
    export PGHOST="$POLARDB_HOST" PGPORT="${POLARDB_PORT:-5432}"
    export PGUSER="$POLARDB_USER" PGDATABASE="$POLARDB_DB" PGPASSWORD="$POLARDB_PASSWORD"
    export PGSSLMODE="${POLARDB_SSLMODE:-require}"
    [ -n "${POLARDB_SSLROOTCERT:-}" ] && export PGSSLROOTCERT="$POLARDB_SSLROOTCERT"
    echo "[1/2] PolarDB/GaussDB 兼容性自检"
    if [ "$DIALECT" = "gaussdb" ]; then
      psql -v ON_ERROR_STOP=1 -f "$SCRIPT_DIR/../init/gaussdb/gaussdb-compat-check.sql"
    else
      psql -v ON_ERROR_STOP=1 -f "$SCRIPT_DIR/../init/polardb/polardb-compat-check.sql"
    fi
    echo "[2/2] 初始化业务表"
    psql -v ON_ERROR_STOP=1 -f "$SQL_DIR/ruilog-schema-pgcompat.sql"
    ;;
  *)
    echo "DB_DIALECT 只能是 mysql / postgres / gaussdb"; exit 1 ;;
esac
EOF
cat > "$OUT/$NAME/scripts/02-apply-template.sh" <<'EOF'
#!/bin/sh
# 应用索引模板：OpenSearch / Elasticsearch 二选一
: "${SEARCH_URL:?}" "${SEARCH_ENGINE:?}"
DIR=$(dirname "$0")/../init/search
case "$SEARCH_ENGINE" in
  elasticsearch)
    curl -fsS -XPUT "$SEARCH_URL/_index_template/ruilog-logs" \
      -H 'Content-Type: application/json' -d @"$DIR/elasticsearch/logs-template.json" ;;
  opensearch)
    # 用交付包里的 apply-logs-template.sh（会替换分片/副本占位符）
    sh "$DIR/opensearch/apply-logs-template.sh" ;;
  *) echo "SEARCH_ENGINE 只能是 elasticsearch 或 opensearch"; exit 1 ;;
esac
EOF
cat > "$OUT/$NAME/scripts/03-pull-secret.sh" <<'EOF'
#!/bin/sh
: "${NS:?}" "${REGISTRY_USER:?}" "${REGISTRY_PASS:?}" "${REGISTRY_SERVER:?}"
kubectl -n "$NS" create secret docker-registry ruilog-registry \
  --docker-server="$REGISTRY_SERVER" --docker-username="$REGISTRY_USER" \
  --docker-password="$REGISTRY_PASS" --dry-run=client -o yaml | kubectl apply -f -
EOF
cat > "$OUT/$NAME/scripts/04-deploy-test.sh" <<'EOF'
#!/bin/sh
# 测试环境直连部署（现场 K8s 给普通开发者权限即可）
: "${NS:=ruilog-managed}"
kubectl create namespace "$NS" --dry-run=client -o yaml | kubectl apply -f -
kubectl -n "$NS" apply -f "$(dirname "$0")/../manifests/ruilog-managed.yaml"
EOF
chmod +x "$OUT/$NAME"/scripts/*.sh

# ---------------------------------------------------------------------------
# 6. 镜像清单与说明
# ---------------------------------------------------------------------------
cp deploy/release/out/images.txt "$OUT/$NAME/" 2>/dev/null || echo "（未构建镜像，images.txt 缺省）" > "$OUT/$NAME/images.txt"
cp deploy/k8s/platform/overlays/managed/README.md "$OUT/$NAME/README.md"

# 脚本换行统一为 LF 并再确认可执行位（Windows 打包常见坑）
find "$OUT/$NAME" -name '*.sh' -exec sh -c 'tr -d "\r" < "$1" > "$1.tmp" && mv "$1.tmp" "$1" && chmod +x "$1"' _ {} \;

tar -czf "$OUT/$NAME.tar.gz" -C "$OUT" "$NAME"
echo "[package] 已生成 $OUT/$NAME.tar.gz"
find "$OUT/$NAME" -type f | sed "s|$OUT/$NAME/||" | sort | sed 's/^/  /'
