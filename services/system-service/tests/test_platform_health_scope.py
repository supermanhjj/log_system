"""平台事件恢复范围：组件事件之外的 source/mq 事件不能被全量扫描误关闭。"""
from datetime import datetime

from app import platform_health


def test_recovery_only_closes_component_health_events(monkeypatch):
    executes = []

    def fake_query(sql, params=()):
        if "SELECT event_id FROM" in sql:
            # 用 SQL 里的 health 前缀模拟数据库过滤：代码一旦退回全量扫描，
            # 这里就会把 source/mq 事件也返回，测试随之失败。
            # 前缀改为绑定参数，避免 psycopg2 把字面量 % 当占位符。
            assert "LIKE %s" in sql
            assert params == ("health:%",)
            return [{"event_id": "health:old"}]
        return []

    def fake_execute(sql, params=()):
        executes.append((sql, params))

    monkeypatch.setattr(platform_health, "_query", fake_query)
    monkeypatch.setattr(platform_health, "_execute", fake_execute)

    platform_health.record_health(
        [{"status": "fail", "id": "postgres", "name": "数据库", "group": "平台"}],
        now=datetime(2026, 12, 8, 10, 0, 0),
    )

    recovered = [params[-1] for sql, params in executes if "SET status='已恢复'" in sql]
    assert recovered == ["health:old"]
