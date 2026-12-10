"""数据源静默事件的时间口径回归测试。

source_health 与 platform_health 同写 platform_health_events 表，
alarm-service.to_local_ms 会把无 tz 的 datetime 当 UTC 再转 CST 显示。
若 source_health 写本地墙钟时间（datetime.now()），告警页的首次发生
会整体晚 8 小时（看起来像未来时间）。这里锁定写入必须是 UTC naive。
"""
import ast
import pathlib

SRC = pathlib.Path(__file__).resolve().parents[1] / "app" / "source_health.py"


def test_source_health_writes_utc_naive_timestamp():
    tree = ast.parse(SRC.read_text(encoding="utf-8"))
    # 找到 report() 里给 upsert 赋 now 的那条赋值语句
    assigns = [
        n for n in ast.walk(tree)
        if isinstance(n, ast.Assign)
        and any(isinstance(t, ast.Name) and t.id == "now" for t in n.targets)
    ]
    assert assigns, "source_health.report 的 now 赋值不见了"
    src = ast.get_source_segment(SRC.read_text(encoding="utf-8"), assigns[-1]) or ""
    assert "timezone.utc" in src, (
        f"静默事件必须写 UTC naive 时间，实际写的是: {src}"
    )
