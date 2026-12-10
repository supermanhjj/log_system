"""内置服务数据源登记：升级后新组件必须自动出现在数据源页，且不覆盖人工配置。"""
from app import main as m


def test_builtin_sources_cover_all_platform_services():
    keys = {k for k, _ in m.BUILTIN_SOURCES}
    for key in ("agent-service", "ai-service", "alarm-service", "auth-service",
                "dashboard-service", "ingest-service", "search-service", "system-service"):
        assert key in keys
    # GaussDB 认证代理是业务服务的实际数据库入口，必须登记，否则挂在「未登记」
    assert "gaussdb-proxy" in keys


def test_gaussdb_proxy_uses_day_level_silence_threshold():
    # 代理只在启动/失败时写日志，分钟级阈值会长期误报
    warn, offline = m._BUILTIN_SILENCE["gaussdb-proxy"]
    assert warn >= 1440 and offline >= 4320


def test_seed_is_idempotent_and_never_overwrites(monkeypatch):
    seen = []

    def _exec(sql, params):
        seen.append((sql, params))
        return 0

    monkeypatch.setattr(m, "pg_exec", _exec)
    m.seed_builtin_sources()
    assert len(seen) == len(m.BUILTIN_SOURCES)
    sql, params = seen[-1]
    # 只补缺失：冲突时什么都不做，现场改过的名称/阈值不会被启动覆盖
    assert "ON CONFLICT (tenant, source_key) DO NOTHING" in sql
    assert params[1] == "gaussdb-proxy"
