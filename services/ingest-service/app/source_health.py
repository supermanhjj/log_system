"""数据源静默状态 → 平台自监测事件。

数据源列表的「告警中 / 异常」是按日志静默时长推导出来的，之前只停留在页面
状态，告警中心看不到、也无法消缺。这里把同一份判定结果落到
`platform_health_events`（与 system-service 的组件自监测同表、同一展示口径），
让「数据源状态」和「告警中心事件」同源：

- 进入告警中 / 异常：按 event_id=`source:<tenant>:<key>` 写或更新事件；
- 恢复运行：置「已恢复」并记录恢复时间，保留历史；
- 同一来源 60 秒内只处理一次，避免每次列表刷新都写库。
"""
from __future__ import annotations

import logging
import threading
import time
from datetime import datetime
from typing import Any, Callable, Dict, Optional

log = logging.getLogger("source.silence")

_LOCK = threading.Lock()
_LAST: Dict[tuple, tuple] = {}
MIN_INTERVAL = 60

_LABEL_ALARM = ("告警中", "异常")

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


def report(tenant: str, item: Dict[str, Any], warn_min: int, offline_min: int,
           execute: Callable[[str, tuple], None]) -> None:
    """把单个数据源的状态落成平台事件。execute 由调用方注入（避免循环导入）。"""
    status = str(item.get("status") or "")
    key = str(item.get("sourceKey") or "")
    if not key:
        return
    event_id = f"source:{tenant}:{key}"
    now_ts = time.time()
    with _LOCK:
        prev = _LAST.get((tenant, key))
        prev_status = prev[0] if prev else None
        changed = prev is None or prev_status != status
        # 状态没变时只按 5 分钟节奏刷事件时间，且不重复记日志
        if not changed and now_ts - prev[1] < MIN_INTERVAL * 5:
            return
        _LAST[(tenant, key)] = (status, now_ts)

    now = datetime.now()
    name = f"{item.get('name') or key} 日志静默"
    detail = str(item.get("statusReason") or "")[:500]

    try:
        if status in _LABEL_ALARM:
            level = "严重" if status == "异常" else "警告"
            execute(_UPSERT, (event_id, name, level, "数据源监测", key[:64], "数据源",
                              "fail" if status == "异常" else "warn", detail,
                              now, now, now))
            if changed:
                log.warning(
                    f"告警产生：数据源 {item.get('name') or key}（{key}）日志静默告警，{detail}",
                    extra={"event": "source.silence.fired", "status": 503, "tenant": tenant,
                           "source": key, "level": level},
                )
        elif (status == "运行中" and prev_status in _LABEL_ALARM
              and (item.get("gapMin") is None or item.get("gapMin") <= warn_min * 0.5)):
            # 只有静默时间回落到告警阈值一半以内才算真正恢复，
            # 避免采集抖动时事件在「告警中 / 已恢复」之间反复开关。
            execute(_RECOVER, (now, now, f"已恢复：{detail}", event_id))
            log.info(
                f"告警恢复：数据源 {item.get('name') or key}（{key}）日志写入恢复，{detail}",
                extra={"event": "source.silence.recovered", "status": 200, "tenant": tenant,
                       "source": key},
            )
    except Exception as e:  # noqa: BLE001
        # 表未建、关系库抖动都不能影响数据源列表本身
        log.warning(
            f"数据源静默事件写入失败：{type(e).__name__}: {e}",
            extra={"event": "source.silence.write_failed", "status": 500, "tenant": tenant},
        )
