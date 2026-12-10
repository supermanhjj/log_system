"""从本地 PostgreSQL 的 information_schema 生成 MySQL 5.7 DDL。

只用于本次方言切换的 DDL 基线生成；生成后仍以 deploy/init/sql/ruilog-schema-mysql.sql 为准。
"""
import os
import re
from collections import defaultdict

import psycopg2
import psycopg2.extras

PG = dict(host=os.getenv("PGHOST", "127.0.0.1"), port=int(os.getenv("PGPORT", "5432")),
          user=os.getenv("PGUSER", "loguser"), password=os.getenv("PGPASSWORD", "logpass"),
          dbname=os.getenv("PGDATABASE", "logdb"))

OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "services", "ruilog_schema_mysql.sql")
OUT2 = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "deploy", "sql", "ruilog-schema-mysql.sql")


def q(name: str) -> str:
    return "`" + name.replace("`", "``") + "`"


def main():
    conn = psycopg2.connect(**PG)
    cur = conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
    cur.execute("""SELECT table_name, column_name, data_type, udt_name, character_maximum_length,
                          is_nullable, column_default, ordinal_position
                     FROM information_schema.columns
                    WHERE table_schema='public'
                    ORDER BY table_name, ordinal_position""")
    cols = defaultdict(list)
    for r in cur.fetchall():
        cols[r["table_name"]].append(r)

    cur.execute("""SELECT tc.table_name, tc.constraint_name, tc.constraint_type, kcu.column_name, kcu.ordinal_position
                     FROM information_schema.table_constraints tc
                     JOIN information_schema.key_column_usage kcu
                       ON tc.constraint_name=kcu.constraint_name AND tc.table_schema=kcu.table_schema
                    WHERE tc.table_schema='public'
                    ORDER BY tc.table_name, tc.constraint_type, kcu.ordinal_position""")
    constraints = defaultdict(lambda: defaultdict(list))
    for r in cur.fetchall():
        constraints[r["table_name"]][r["constraint_name"]].append((r["constraint_type"], r["column_name"]))

    cur.execute("""SELECT tablename, indexname, indexdef FROM pg_indexes
                    WHERE schemaname='public' ORDER BY tablename, indexname""")
    indexes = defaultdict(list)
    for r in cur.fetchall():
        indexes[r["tablename"]].append((r["indexname"], r["indexdef"]))

    cur.execute("""SELECT tc.table_name, tc.constraint_name, kcu.column_name,
                          ccu.table_name AS ref_table, ccu.column_name AS ref_col, rc.delete_rule
                     FROM information_schema.table_constraints tc
                     JOIN information_schema.key_column_usage kcu
                       ON tc.constraint_name=kcu.constraint_name AND tc.table_schema=kcu.table_schema
                     JOIN information_schema.constraint_column_usage ccu
                       ON tc.constraint_name=ccu.constraint_name AND tc.table_schema=ccu.table_schema
                     JOIN information_schema.referential_constraints rc
                       ON tc.constraint_name=rc.constraint_name AND tc.table_schema=rc.constraint_schema
                    WHERE tc.table_schema='public' AND tc.constraint_type='FOREIGN KEY'""")
    fks = defaultdict(list)
    for r in cur.fetchall():
        fks[r["table_name"]].append(r)

    # 索引/主键/唯一键/外键列需要可索引长度；统一 191，保证 utf8mb4 复合索引不超过 3072 字节。
    indexed = set()
    for t, cs in constraints.items():
        for name, parts in cs.items():
            if any(k in ("PRIMARY KEY", "UNIQUE", "FOREIGN KEY") for k, _ in parts):
                indexed.update((t, c) for _, c in parts)
    for t, idxs in indexes.items():
        for _, definition in idxs:
            m = re.search(r"USING btree \(([^)]*)\)", definition)
            if m:
                for part in m.group(1).split(","):
                    col = part.strip().split()[0].strip('"')
                    indexed.add((t, col))

    tables = list(cols.keys())
    # 有外键依赖的排在后面；其余保持名称顺序，便于比对。
    deps = {t: set() for t in tables}
    for t, rows in fks.items():
        for r in rows:
            deps[t].add(r["ref_table"])
    ordered = []
    pending = set(tables)
    while pending:
        ready = sorted(t for t in pending if not (deps[t] & pending))
        if not ready:  # 兜底，不应发生
            ready = sorted(pending)
        for t in ready:
            ordered.append(t)
            pending.remove(t)

    def default_sql(r):
        d = r["column_default"]
        if d is None:
            return None
        if d.startswith("nextval("):
            return "__AUTO__"
        if d in ("true", "false"):
            return "1" if d == "true" else "0"
        if d.startswith("now()"):
            return "CURRENT_TIMESTAMP(3)"
        # 'x'::text / '{}'::jsonb / 'all'::text
        m = re.match(r"'(.*)'::", d, re.S)
        if m:
            return "'" + m.group(1).replace("'", "''") + "'"
        if re.match(r"^-?\d+(\.\d+)?$", d):
            return d
        return None

    def col_type(r, table):
        dt = r["data_type"]
        name = r["column_name"]
        default = default_sql(r)
        if dt == "integer":
            return "INT"
        if dt == "bigint":
            return "BIGINT"
        if dt == "smallint":
            return "SMALLINT"
        if dt == "boolean":
            return "TINYINT(1)"
        if dt == "date":
            return "DATE"
        if dt == "timestamp with time zone":
            return "DATETIME(3)"
        if dt == "jsonb":
            # MySQL 5.7 的 TEXT/BLOB/JSON 不能带默认值。需要默认值的 JSONB 用 VARCHAR；
            # 无默认值且调用方一定传值的（definition / ingest value / saved view payload）用 LONGTEXT。
            if (table, name) in (("log_parsers", "definition"), ("ingest_settings", "value")):
                return "LONGTEXT"
            if (table, name) in (("dashboards", "widgets"), ("saved_views", "payload")):
                # 看板/检索视图的 JSON 可能较大；其余表有多个 JSON 列，统一 1024
                # 控制 InnoDB 行大小（agents 表的 6 个 JSON 列已接近 64KB 上限）。
                return "VARCHAR(4096)"
            return "VARCHAR(1024)"
        if dt == "text":
            if (table, name) in indexed:
                return "VARCHAR(191)"
            if default is not None or r["is_nullable"] == "NO":
                return "VARCHAR(1024)"
            return "TEXT"
        raise ValueError(f"未映射类型 {table}.{name}: {dt}")

    parts = [
        "-- RuiLog 关系库 MySQL 5.7 / PolarDB MySQL 5.7 兼容 schema",
        "-- 由 scripts/gen_mysql_schema.py 从 PostgreSQL information_schema 生成；",
        "-- JSONB 在 MySQL 5.7 下用 VARCHAR/LONGTEXT 保存 JSON 字符串，避免 TEXT/JSON 不能带默认值。",
        "SET NAMES utf8mb4;",
        "",
    ]
    for t in ordered:
        lines = [f"CREATE TABLE IF NOT EXISTS {q(t)} ("]
        body = []
        pk_cols = []
        auto_col = None
        for r in cols[t]:
            c = q(r["column_name"])
            typ = col_type(r, t)
            default = default_sql(r)
            is_auto = default == "__AUTO__"
            if is_auto:
                auto_col = r["column_name"]
                default = None
            seg = f"  {c} {typ}"
            if r["is_nullable"] == "NO":
                seg += " NOT NULL"
            if is_auto:
                # MySQL 5.7 要求 AUTO_INCREMENT 位于 NOT NULL 之后
                seg += " AUTO_INCREMENT"
            if default is not None:
                seg += " DEFAULT " + default
            body.append(seg)
        # 主键
        for name, cparts in constraints[t].items():
            if any(typ == "PRIMARY KEY" for typ, _ in cparts):
                pk_cols = [c for _, c in cparts]
        if pk_cols:
            body.append("  PRIMARY KEY (" + ", ".join(q(c) for c in pk_cols) + ")")
        # 唯一键 / 普通索引
        for idx_name, definition in sorted(indexes[t]):
            if idx_name.endswith("_pkey"):
                continue
            m = re.search(r"USING btree \(([^)]*)\)", definition)
            if not m:
                continue
            idx_cols = []
            for part in m.group(1).split(","):
                token = part.strip().split()[0].strip('"')
                idx_cols.append(token)
            uniq = "UNIQUE " if "CREATE UNIQUE INDEX" in definition else ""
            body.append(f"  {uniq}KEY {q(idx_name)} (" + ", ".join(q(c) for c in idx_cols) + ")")
        # 外键
        for r in fks[t]:
            on_delete = r["delete_rule"].replace("NO ACTION", "NO ACTION")
            body.append(
                f"  CONSTRAINT {q(r['constraint_name'])} FOREIGN KEY ({q(r['column_name'])}) "
                f"REFERENCES {q(r['ref_table'])}({q(r['ref_col'])}) ON DELETE {on_delete}"
            )
        lines.append(",\n".join(body))
        lines.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;")
        parts.append("\n".join(lines))
        parts.append("")

    text = "\n".join(parts)
    for path in (OUT, OUT2):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as fh:
            fh.write(text)
    print(f"wrote {OUT} and {OUT2}: {len(text.splitlines())} lines, {len(ordered)} tables")
    print("order:", ", ".join(ordered))


if __name__ == "__main__":
    main()
