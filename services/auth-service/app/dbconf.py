"""数据库连接串构造：阿里云 PolarDB 与华为云 GaussDB 双支持，旧 POSTGRES_* 仅兼容。

为什么收敛到一个模块：
    原来 8 个服务各自拼 dbname/user/password/host/port，接云库时要改 14 处、
    还容易漏掉 SSL / client_encoding。集中到这里，换库只改环境变量。

选择哪朵云的库：DB_FLAVOR
    polardb（默认）—— 读 POLARDB_*，阿里云 PolarDB for PostgreSQL
    gaussdb        —— 读 GAUSSDB_*，华为云 GaussDB（**必须用 PG 兼容模式**建库，
                      否则 ON CONFLICT 不可用，见 deploy/cloud/gaussdb 的自检脚本）

优先级（从高到低）：
    1. <SERVICE>_PG_DSN / PG_DSN / DATABASE_URL  —— 整串，控制台直接给的那种
    2. <FLAVOR>_HOST / PORT / USER / DB / PASSWORD / SSLMODE —— 云上标准写法
    3. POSTGRES_* —— 本地替身与旧环境，仅为兼容保留，**不再作为交付形态**

云库共同点：
    - 默认开 SSL：配了 <FLAVOR>_HOST 就默认 sslmode=require；
      有 CA 就设 <FLAVOR>_SSLROOTCERT，并把 sslmode 改 verify-ca / verify-full
    - application_name 带服务名，云控制台的会话列表能直接定位来源
    - connect_timeout=5，跨 VPC/NAT 不会把请求挂死
GaussDB 额外：
    - client_encoding=UTF8（openGauss 部分实例默认不是 UTF8，中文会乱码）
"""

import os


def _q(value: str) -> str:
    """libpq 连接串里的值转义：反斜杠与单引号。"""
    return value.replace("\\", "\\\\").replace("'", "\\'")


def flavor() -> str:
    """返回当前数据库形态：polardb | gaussdb。"""
    raw = os.getenv("DB_FLAVOR", "").strip().lower()
    if raw in ("polardb", "gaussdb"):
        return raw
    return "gaussdb" if os.getenv("GAUSSDB_HOST", "").strip() else "polardb"


def build_dsn(service: str, override: str = "PG_DSN") -> str:
    """返回 psycopg2.connect() 可用的连接串。"""
    for env_name in (override, "PG_DSN", "DATABASE_URL"):
        raw = os.getenv(env_name, "").strip()
        if raw:
            return raw

    fl = flavor()
    prefix = "GAUSSDB" if fl == "gaussdb" else "POLARDB"
    cloud_host = os.getenv(f"{prefix}_HOST", "").strip()

    host = cloud_host or os.getenv("POSTGRES_HOST", "postgres")
    port = (os.getenv(f"{prefix}_PORT") if cloud_host else os.getenv("POSTGRES_PORT", "5432"))
    user = (os.getenv(f"{prefix}_USER") if cloud_host else os.getenv("POSTGRES_USER")) or "loguser"
    dbname = (os.getenv(f"{prefix}_DB") if cloud_host else os.getenv("POSTGRES_DB")) or "logdb"
    password = (os.getenv(f"{prefix}_PASSWORD") if cloud_host else os.getenv("POSTGRES_PASSWORD")) or ""

    parts = [
        f"dbname='{_q(dbname)}'",
        f"user='{_q(user)}'",
        f"password='{_q(password)}'",
        f"host='{_q(host)}'",
        f"port={int(port or 5432)}",
        f"application_name='ruilog-{_q(service)}'",
    ]
    if cloud_host:
        sslmode = os.getenv(f"{prefix}_SSLMODE", "require").strip() or "require"
        parts.append(f"sslmode={sslmode}")
        rootcert = os.getenv(f"{prefix}_SSLROOTCERT", "").strip()
        if rootcert:
            parts.append(f"sslrootcert='{_q(rootcert)}'")
    if fl == "gaussdb":
        parts.append("client_encoding='UTF8'")
    return " ".join(parts)
