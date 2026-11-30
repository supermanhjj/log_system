"""升级迁移只跑一次：复兴的同名租户/自建账号不能被每次启动的清理逻辑删掉。"""
from app import db

RETIRE_KEY = "migration.retire_demo_tenants.v1"
DEMO_KEY = "migration.remove_demo_users.v1"


def _run_init(monkeypatch, markers):
    executed = []

    def scalar(sql, params=()):
        if params and params[0] in (RETIRE_KEY, DEMO_KEY):
            return markers.get(params[0])
        return 1  # 用户已存在、租户 id 可用，跳过种子写入

    monkeypatch.setattr(db, "pg_scalar", scalar)
    monkeypatch.setattr(db, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    monkeypatch.setattr(db, "pg_query", lambda sql, params=(): [{"code": "i6000"}])
    db.init_db()
    return executed


def test_migrations_skip_destructive_sql_when_marker_present(monkeypatch):
    executed = _run_init(monkeypatch, {RETIRE_KEY: "done", DEMO_KEY: "done"})
    sqls = " ".join(sql for sql, _ in executed)
    assert "DELETE FROM tenants" not in sqls
    assert "DELETE FROM users" not in sqls
    assert "UPDATE users SET tenant_id" not in sqls
    assert "DELETE FROM namespace_tenant" not in sqls


def test_retire_migration_runs_once_and_writes_marker(monkeypatch):
    executed = _run_init(monkeypatch, {})
    sqls = [(sql, p) for sql, p in executed]
    joined = " ".join(s for s, _ in sqls)
    assert "UPDATE users SET tenant_id" in joined
    assert "DELETE FROM tenants" in joined
    marker_writes = [p for s, p in sqls if "INSERT INTO system_params" in s and p and p[0] == RETIRE_KEY]
    assert marker_writes and marker_writes[0][1] == "done"


def test_demo_user_cleanup_never_touches_admin(monkeypatch):
    executed = _run_init(monkeypatch, {})
    delete_users = [p for s, p in executed if "DELETE FROM users" in s]
    assert delete_users, "首次升级应清理历史演示账号"
    sql_text = [s for s, _ in executed if "DELETE FROM users" in s][0]
    assert "account <> 'admin'" in sql_text
    accounts = delete_users[0][0]
    assert "admin" not in accounts
    assert {"ops_chenli", "ops_zhouhang", "ops_gaoyuan"} <= set(accounts)


def test_seed_user_is_created_only_once(monkeypatch):
    executed = _run_init(monkeypatch, {RETIRE_KEY: "done", DEMO_KEY: "done"})
    inserts = [p for s, p in executed if "INSERT INTO users" in s]
    assert inserts == []  # pg_scalar 返回“已存在”，不得重写密码或启停状态
