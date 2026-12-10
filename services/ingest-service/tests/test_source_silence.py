"""数据源静默判定回归测试。

9cc3b5b 引入「数据源静默自监测联动告警」后，低频来源（dashboard /
system-service 这类只在关键动作写日志的服务）被误判为「日志静默」：
低频来源日均不足 1 条/小时，近 1h 必为 0，健康度恒为 0%，
于是刚写过日志的服务也被 health<70 这条判成告警中。
这里固化各分支，防止调整阈值时再回归。
"""
from app import main as m

SETTINGS = dict(m.DEFAULT_SETTINGS)
CFG = {}  # 无人工覆盖


def _stats(count_7d: int, count_1h: int, gap_min: float, count_24h: int = 0) -> dict:
    return {
        "last7dCount": count_7d,
        "last1hCount": count_1h,
        "last24hCount": count_24h,
        "lastReceiveTs": m.now_ms() - int(gap_min * 60000),
    }


def test_low_freq_source_not_false_alarmed_by_1h_health():
    # 看板服务：日均 2.3 条、8 分钟前刚写过 → 应为运行中
    r = m.derive_status(_stats(16, 0, 8), CFG, SETTINGS)
    assert r["status"] == "运行中", r


def test_platform_service_low_freq_gap_within_day_threshold():
    # 平台管理服务：日均 25.7 条（仍属稀疏）、gap 58 分钟 → 天级阈值下运行中
    r = m.derive_status(_stats(180, 0, 58), CFG, SETTINGS)
    assert r["status"] == "运行中", r


def test_high_freq_source_sustained_drop_still_alarms():
    # 高频来源 1h 健康度低且 24h 持续下降 → 真故障，保留告警能力
    r = m.derive_status(_stats(2000, 0, 5, count_24h=30), CFG, SETTINGS)
    assert r["status"] == "告警中", r


def test_1h_dip_with_normal_24h_not_alarms():
    # 平台管理服务：7d=908（日均129），1h=2（37%），但 24h=200 属正常波动 → 运行中
    r = m.derive_status(_stats(908, 2, 2.4, count_24h=200), CFG, SETTINGS)
    assert r["status"] == "运行中", r


def test_low_freq_real_silence_still_detected():
    # 低频但真的超过离线阈值（>72h）仍判异常，避免"低频即豁免"
    r = m.derive_status(_stats(16, 0, 4 * 1440), CFG, SETTINGS)
    assert r["status"] == "异常", r


def test_silence_threshold_scales_with_source_cadence():
    # 日均 4 条（每 6 小时一条）：告警阈值应放大到 24h 级，而不是 15 分钟
    r = m.derive_status(_stats(28, 0, 90, count_24h=4), CFG, SETTINGS)
    assert r["status"] == "运行中", r
    assert r["warnMin"] >= 1000, r
    # 日均 1440 条（每分钟一条）：阈值保持分钟级，真断流能及时发现
    r2 = m.derive_status(_stats(10080, 0, 30, count_24h=1440), CFG, SETTINGS)
    assert r2["status"] == "告警中", r2
    assert r2["warnMin"] < 60, r2


def test_stale_alert_events_are_reconciled():
    from app import source_health

    calls = []

    def _exec(sql, params):
        calls.append((sql, params))

    assert source_health.reconcile_stale(_exec) == 1
    sql, params = calls[0]
    assert "status='已恢复'" in sql
    assert "event_id LIKE 'source:%%'" in sql
    # 收口原因必须写进 detail，避免事件"静默消失"
    assert "自动收口" in params[2]
