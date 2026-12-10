"""平台组件自监测事件。

自监测总览的组件健康是实时探针，页面上的红/黄状态恢复后就没有历史；
告警中心需要一条可追踪的事件记录，因此这里把探针结果落成
`platform_health_events`，由 alarm-service 与日志规则事件合并展示。

边界：
- 只记录 fail / warn，未部署、未启用、unknown 不产生告警；
- 同一组件使用稳定的 `health:<id>` 作为事件 ID，恢复后保留最后一次告警；
- 首次发生时写 first_seen，持续探测只更新 last_seen / detail；
- 恢复时置为「已恢复」，不删除记录，供再次故障判断与后续审计；
"""
import logging
import threading
import time
import traceback
from datetime import datetime, timezone
from typing import Any, Dict, List

from .db import PG_DSN
from . import dbcompat
from .monitor import collect_health

log = logging.getLogger(__name__)

POLL_SECONDS = 10
_CONN = None
_CONN_LOCK = threading.Lock()


def _conn():
    global _CONN
    with _CONN_LOCK:
        if _CONN is None or getattr(_CONN, "closed", 1):
            _CONN = dbcompat.connect(PG_DSN)
        return _CONN


def _query(sql: str, params=()):
    return dbcompat.query(sql, params, conn=_conn())


def _execute(sql: str, params=()):
    dbcompat.execute(sql, params, conn=_conn())


def event_row(item: Dict[str, Any], now: datetime) -> Dict[str, Any] | None:
    """把单个健康检查项转换成事件行；不构成告警时返回 None。"""
    status = str(item.get("status") or "").lower()
    if status not in ("fail", "warn"):
        return None
    # 待机组、未部署的可选组件不能作为故障告警
    if item.get("enabled") is False and not item.get("standby"):
        return None
    name = str(item.get("name") or item.get("id") or "未知组件")
    group = str(item.get("group") or "平台")
    health_status = status
    event_name = f"{name} 不可达" if status == "fail" else f"{name} 异常"
    return {
        "event_id": f"health:{item.get('id') or name}",
        "name": event_name,
        "level": "严重" if status == "fail" else "警告",
        "source": f"平台自监测 / {group}",
        "component": str(item.get("id") or name),
        "group_name": group,
        "health_status": health_status,
        "detail": str(item.get("detail") or "")[:500],
        "status": "告警中",
        "first_seen": now,
        "last_seen": now,
        "updated_at": now,
    }


def record_health(items: List[Dict[str, Any]], now: datetime | None = None) -> None:
    """把一次健康快照写入事件表，并把本次未出现的活动事件置为已恢复。"""
    if not items:
        return
    now = now or datetime.now(timezone.utc).replace(tzinfo=None)
    active_ids = set()
    for item in items:
        row = event_row(item, now)
        if not row:
            continue
        active_ids.add(row["event_id"])
        existing = _query(
            "SELECT status FROM platform_health_events WHERE event_id=%s",
            (row["event_id"],),
        )
        if existing and existing[0].get("status") == "告警中":
            _execute(
                """
                UPDATE platform_health_events
                SET name=%s, level=%s, source=%s, component=%s, group_name=%s,
                    health_status=%s, detail=%s, last_seen=%s, updated_at=%s
                WHERE event_id=%s
                """,
                (row["name"], row["level"], row["source"], row["component"],
                 row["group_name"], row["health_status"], row["detail"],
                 row["last_seen"], row["updated_at"], row["event_id"]),
            )
        else:
            # 上次已恢复后再次故障：重置 first_seen，形成一次新的告警事件。
            _execute(
                """
                INSERT INTO platform_health_events
                    (event_id, name, level, source, component, group_name,
                     health_status, detail, status, first_seen, last_seen,
                     recovered_at, updated_at)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s,'告警中',%s,%s,NULL,%s)
                ON CONFLICT (event_id) DO UPDATE SET
                    name=EXCLUDED.name, level=EXCLUDED.level,
                    source=EXCLUDED.source, component=EXCLUDED.component,
                    group_name=EXCLUDED.group_name, health_status=EXCLUDED.health_status,
                    detail=EXCLUDED.detail, status='告警中',
                    first_seen=EXCLUDED.first_seen, last_seen=EXCLUDED.last_seen,
                    recovered_at=NULL, updated_at=EXCLUDED.updated_at
                """,
                (row["event_id"], row["name"], row["level"], row["source"],
                 row["component"], row["group_name"], row["health_status"],
                 row["detail"], row["first_seen"], row["last_seen"], row["updated_at"]),
            )

    # 只回收本模块负责的组件事件（health:*）。数据源静默（source:*）与
    # 写入链路降级（mq:*）由各自模块在恢复时关闭，不能被这里的全量扫描误置为已恢复。
    for old in _query(
        "SELECT event_id FROM platform_health_events"
        " WHERE status='告警中' AND event_id LIKE %s",
        ("health:%",),
    ):
        eid = old.get("event_id")
        if not eid or eid in active_ids:
            continue
        _execute(
            """
            UPDATE platform_health_events
            SET status='已恢复', recovered_at=%s, updated_at=%s
            WHERE event_id=%s
            """,
            (now, now, eid),
        )


def loop() -> None:
    """后台采样：每 10 秒采集一次自监测健康并落事件。"""
    # 等服务启动与探针依赖就绪，避免首次全量探针制造一轮假故障。
    time.sleep(5)
    while True:
        try:
            record_health(collect_health().get("items") or [])
        except Exception as e:  # noqa: BLE001
            log.warning(f"平台健康自监测记录失败：{type(e).__name__}: {str(e)[:160]}",
            extra={"event": "system.platform_health.failed", "status": 500})
            traceback.print_exc()
        time.sleep(POLL_SECONDS)
