"""服务内数据库兼容层：把共享双方言层绑定到本服务名。

本文件由模板生成；业务代码不要直接 import psycopg2/pymysql。
"""
import os
import sys

_SERVICES_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
if _SERVICES_DIR not in sys.path:
    sys.path.insert(0, _SERVICES_DIR)

import ruilog_db as _db  # noqa: E402

SERVICE = "dashboard-service"


def is_mysql() -> bool:
    return _db.is_mysql()


def connect(pg_dsn: str = ""):
    return _db.connect(SERVICE, pg_dsn or None)


def query(sql: str, params=(), conn=None, pg_dsn: str = ""):
    return _db.query(sql, params, service=SERVICE, pg_dsn=pg_dsn or None, conn=conn)


def execute(sql: str, params=(), conn=None, pg_dsn: str = ""):
    return _db.execute(sql, params, service=SERVICE, pg_dsn=pg_dsn or None, conn=conn)


def scalar(sql: str, params=(), conn=None, pg_dsn: str = ""):
    return _db.scalar(sql, params, service=SERVICE, pg_dsn=pg_dsn or None, conn=conn)


def json_param(value):
    return _db.json_param(value)


def adapt_sql(sql: str, params=()):
    return _db.adapt_sql(sql, params)
