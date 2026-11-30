"""主机台账契约：普通账号只能看自己租户的主机；写操作只归管理员；禁写停用租户。"""
import pytest
from fastapi import HTTPException

from app import main

ADMIN = {"username": "admin", "role_key": "platform_admin", "tenant_code": "log-system"}
OPS = {"username": "ops", "role_key": "ops_duty", "tenant_code": "i6000"}
QUERY_CALLS = []


def _capture(monkeypatch, rows=None):
    QUERY_CALLS.clear()

    def q(sql, params=()):
        QUERY_CALLS.append((sql, params))
        return rows if rows is not None else []

    monkeypatch.setattr(main, "pg_query", q)


def test_non_admin_hosts_query_is_forced_to_own_tenant(monkeypatch):
    _capture(monkeypatch)
    main.list_hosts(tenant=None, keyword="", identity=OPS)
    sql, params = QUERY_CALLS[0]
    assert "h.tenant=%s" in sql
    assert params == ("i6000",)


def test_non_admin_cannot_read_other_tenant_hosts(monkeypatch):
    _capture(monkeypatch)
    with pytest.raises(HTTPException) as err:
        main.list_hosts(tenant="log-system", keyword="", identity=OPS)
    assert err.value.status_code == 403
    assert QUERY_CALLS == []


def test_admin_without_tenant_sees_all_hosts(monkeypatch):
    _capture(monkeypatch)
    main.list_hosts(tenant=None, keyword="", identity=ADMIN)
    sql, params = QUERY_CALLS[0]
    assert "h.tenant=%s" not in sql
    assert params == ()


def test_keyword_search_matches_host_role_and_note(monkeypatch):
    _capture(monkeypatch)
    main.list_hosts(tenant="i6000", keyword=" db ", identity=OPS)
    sql, params = QUERY_CALLS[0]
    assert "ILIKE" in sql
    assert params == ("i6000", "%db%", "%db%", "%db%")


def test_non_admin_cannot_write_host_ledger(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    with pytest.raises(HTTPException) as err:
        main.upsert_host(main.HostIn(host="h1", tenant="i6000"), OPS)
    assert err.value.status_code == 403
    assert executed == []


def test_host_upsert_rejects_disabled_tenant(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    monkeypatch.setattr(main, "tenant_enabled", lambda code: False)
    with pytest.raises(HTTPException) as err:
        main.upsert_host(main.HostIn(host="h1", tenant="ghost"), ADMIN)
    assert err.value.status_code == 400
    assert "停用" in err.value.detail
    assert executed == []


def test_host_upsert_clears_route_cache(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    monkeypatch.setattr(main, "tenant_enabled", lambda code: True)
    main._HOST_CACHE["ts"] = 123.0
    out = main.upsert_host(main.HostIn(host="10.0.0.9", tenant="I6000"), ADMIN)
    assert out["tenant"] == "i6000"
    assert main._HOST_CACHE["ts"] == 0.0
    assert "ON CONFLICT (host) DO UPDATE" in executed[0][0]


def test_delete_missing_host_is_404(monkeypatch):
    _capture(monkeypatch, rows=[])
    with pytest.raises(HTTPException) as err:
        main.delete_host("ghost", ADMIN)
    assert err.value.status_code == 404
