"""MQ 写入降级状态：进程内状态 + 平台自监测事件。

背景：MQ 不可用时网关会降级直写 Elasticsearch，保证日志不丢；但响应如果只回
`ok=true`，采集端不会重试、页面也看不出「当前在降级写」，运维会误判链路正常。
这里把降级状态固化成可查询的进程状态，并落一条 `mq:ingest` 平台事件，
MQ 恢复后置「已恢复」，告警中心可见。

边界：事件写入失败不影响写入主链路；同一状态最多 60 秒写一次库。
"""
from __future__ import annotations

import logging
import threading
import time
from datetime import datetime
from typing import Any, Callable, Dict, Optional

log = logging.getLogger("mq.health")

EVENT_ID = "mq:ingest"
MIN_INTERVAL = 60

_LOCK = threading.Lock()
_STATE: Dict[str, Any] = {
    "active": False,
    "backend": "",
    "reason": "",
    "sinceTs": None,
}
_LAST_EVENT_AT = 0.0

_UPSERT = """
INSERT INTO platform_health_events
  (event_id, name, level, source, component, group_name, health_status, detail,
   status, first_seen, last_seen, recovered_at, updated_at)
VALUES (%s, %s, %s, %s, %s, %s, %s, %s, '告警中', %s, %s, NULL, %s)
ON CONFLICT (event_id) DO UPDATE SET
  name = EXCLUDED.name,
  level = EXCLUDED.level,
  health_status = EXCLUDED.health_status,
  detail = EXCLUDED.detail,
  last_seen = EXCLUDED.last_seen,
  updated_at = EXCLUDED.updated_at,
  first_seen = CASE WHEN platform_health_events.status = '已恢复'
                    THEN EXCLUDED.first_seen ELSE platform_health_events.first_seen END,
  status = CASE WHEN platform_health_events.status = '已恢复'
                THEN '告警中' ELSE platform_health_events.status END,
  recovered_at = CASE WHEN platform_health_events.status = '已恢复'
                      THEN NULL ELSE platform_health_events.recovered_at END
"""

_RECOVER = """
UPDATE platform_health_events
   SET status='已恢复', recovered_at=%s, updated_at=%s,
       health_status='ok', detail=%s
 WHERE event_id=%s AND status='告警中'
"""


def snapshot() -> Dict[str, Any]:
    with _LOCK:
        return dict(_STATE)


def is_active() -> bool:
    with _LOCK:
        return bool(_STATE["active"])


def status_fields() -> Dict[str, Any]:
    """接口响应里附带的最小状态，避免调用方把降级写当成正常 MQ 写入。"""
    snap = snapshot()
    return {
        "degraded": bool(snap["active"]),
        "degradation": snap if snap["active"] else None,
    }


def note_failure(backend: str, reason: str, execute: Callable[[str, tuple], None]) -> None:
    """记录一次 MQ 写失败；只在状态变化或 60 秒节流点写事件。"""
    global _LAST_EVENT_AT
    now_ts = time.time()
    with _LOCK:
        prev_active = bool(_STATE["active"])
        if not prev_active:
            _STATE.update({"active": True, "backend": backend,
                           "reason": reason[:300], "sinceTs": now_ts})
        else:
            _STATE.update({"backend": backend, "reason": reason[:300]})
        due = (not prev_active) or (now_ts - _LAST_EVENT_AT >= MIN_INTERVAL)
        if due:
            _LAST_EVENT_AT = now_ts

    if not due:
        return
    now = datetime.now()
    try:
        execute(
            _UPSERT,
            (EVENT_ID, "日志写入链路 MQ 降级", "警告", "采集网关", "mq", "数据接入",
             "warn", f"{backend} 写入失败，已降级直写 Elasticsearch：{reason}"[:500],
             now, now, now),
        )
    except Exception as e:  # noqa: BLE001
        log.warning(
            f"MQ 降级事件写入失败：{type(e).__name__}: {e}",
            extra={"event": "mq.health.write_failed", "status": 500},
        )


def note_success(execute: Callable[[str, tuple], None]) -> None:
    """MQ 写入恢复：先成功落「已恢复」事件，再把进程状态置回正常。"""
    if not is_active():
        return
    now = datetime.now()
    try:
        execute(_RECOVER, (now, now, "已恢复：MQ 写入链路正常", EVENT_ID))
    except Exception as e:  # noqa: BLE001
        # 库写失败时保留 active，下一次成功写入继续补恢复事件
        log.warning(
            f"MQ 恢复事件写入失败：{type(e).__name__}: {e}",
            extra={"event": "mq.health.recover_failed", "status": 500},
        )
        return
    with _LOCK:
        _STATE.update({"active": False, "backend": "", "reason": "", "sinceTs": None})
