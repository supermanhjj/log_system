"""模型接入选择契约：显式 provider_id 只能命中已启用接入。"""
from app import main
from app.main import Nl2PplIn


def test_explicit_disabled_or_missing_provider_is_rejected(monkeypatch):
    captured = {}

    monkeypatch.setattr(main, "resolve_tenant", lambda identity, tenant: "i6000")

    def fake_query(sql, params=()):
        captured["sql"] = sql
        return []

    monkeypatch.setattr(main, "pg_query", fake_query)

    out = main.nl_to_ppl(Nl2PplIn(question="查询最近错误日志", provider_id=9), {"id": 1})

    assert out["ok"] is False
    assert out["stage"] == "config"
    assert "停用" in out["error"]
    assert "enabled=TRUE" in captured["sql"]
