"""自监测契约：租户越权、采集器心跳阈值、链路模式、诊断结论优先级、OS 状态映射。"""
import pytest
from fastapi import HTTPException

from app import monitor

ADMIN = {"id": 1, "name": "管理员", "role_key": "platform_admin", "tenant_code": "log-system"}
OPS = {"id": 2, "name": "值班", "role_key": "ops_duty", "tenant_code": "i6000"}


def _agent(hostname, tenant="i6000", gap=30, override=None, last_seen="2026-11-23 20:00:00"):
    return {"hostname": hostname, "tenant_id": tenant, "version": "1.0",
            "last_seen": last_seen, "status_override": override, "gap_sec": gap}


def _health_map(items):
    return {"items": items,
            "summary": {"total": len(items),
                        "ok": sum(1 for i in items if i["status"] == "ok"),
                        "warn": sum(1 for i in items if i["status"] == "warn"),
                        "fail": sum(1 for i in items if i["status"] == "fail"),
                        "unknown": sum(1 for i in items if i["status"] == "unknown")},
            "status": "fail" if any(i["status"] == "fail" for i in items) else
                      ("warn" if any(i["status"] == "warn" for i in items) else "ok")}


# ---------- 租户作用域 ----------

def test_scope_defaults_to_current_tenant():
    assert monitor._scope(None, OPS) == "i6000"
    assert monitor._scope("", ADMIN) == "log-system"


def test_scope_rejects_viewer_of_other_tenant():
    with pytest.raises(HTTPException) as err:
        monitor._scope("log-system", OPS)
    assert err.value.status_code == 403


@pytest.mark.parametrize("user", [OPS, {"role_key": "auditor", "tenant_code": "log-system"}])
def test_scope_all_requires_platform_admin(user):
    with pytest.raises(HTTPException) as err:
        monitor._scope("all", user)
    assert err.value.status_code == 403


def test_scope_all_denied_when_allow_all_false():
    with pytest.raises(HTTPException) as err:
        monitor._scope("all", ADMIN, allow_all=False)
    assert err.value.status_code == 403


# ---------- 采集器心跳 ----------

def test_agent_without_heartbeat_is_fail(monkeypatch):
    monkeypatch.setattr(monitor, "pg_query", lambda sql, params=(): [_agent("h1", gap=None)])
    items = monitor._agents("i6000")
    assert items[0]["status"] == "fail"
    assert items[0]["reason"] == "从未收到心跳"
    assert items[0]["gapSec"] is None


@pytest.mark.parametrize("gap,status", [(120, "ok"), (121, "warn"), (300, "warn"), (301, "fail")])
def test_agent_gap_thresholds(monkeypatch, gap, status):
    monkeypatch.setattr(monitor, "pg_query", lambda sql, params=(): [_agent("h1", gap=gap)])
    assert monitor._agents("i6000")[0]["status"] == status


def test_agent_manual_override_wins_over_gap(monkeypatch):
    monkeypatch.setattr(monitor, "pg_query",
                        lambda sql, params=(): [_agent("h1", gap=0, override="维护中")])
    item = monitor._agents("i6000")[0]
    assert item["status"] == "warn"
    assert "维护中" in item["reason"]


def test_agent_gap_can_be_derived_from_last_seen_for_mysql(monkeypatch):
    # 真实 MySQL 查询不再返回 gap_sec（MySQL 5.7 没有 PG 的 EXTRACT EPOCH），
    # 必须能从 last_seen 自行算出心跳间隔。
    from datetime import datetime, timedelta, timezone
    row = _agent("h1")
    row.pop("gap_sec")
    row["last_seen"] = datetime.now(timezone.utc) - timedelta(seconds=110)
    monkeypatch.setattr(monitor, "pg_query", lambda sql, params=(): [row])
    item = monitor._agents("i6000")[0]
    assert item["status"] == "ok"
    assert 105 <= item["gapSec"] <= 115


# ---------- 组件探活 ----------

def _probe(ok=True, code=200, payload=None, error=None, latency=5.0):
    return {"ok": ok, "code": code, "payload": payload, "error": error, "latencyMs": latency}


def test_optional_service_failure_dowgrades_to_warn(monkeypatch):
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(ok=False, error="ConnectError: x"))
    ai = monitor._service_item(("ai", "智能服务", "查询层", "http://ai-service:8000/health", "service", False))
    assert ai["status"] == "warn"
    assert ai["reason"].startswith("探活失败")


def test_required_service_failure_is_fail(monkeypatch):
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(ok=False, error="ConnectError: x"))
    auth = monitor._service_item(("auth", "认证服务", "接入层", "http://auth-service:8000/health", "service", True))
    assert auth["status"] == "fail"


def test_service_http_404_is_warn_without_reason_guessing(monkeypatch):
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(code=404, payload=""))
    item = monitor._service_item(("search", "检索服务", "查询层", "http://search-service:8000/health", "service", True))
    assert item["status"] == "warn"
    assert item["detail"] == "HTTP 404"


def test_degraded_payload_is_warn_and_keeps_storage_mode(monkeypatch):
    monkeypatch.setattr(monitor, "_http_json",
                        lambda *a, **k: _probe(payload={"status": "degraded", "storageMode": "kafka"}))
    item = monitor._service_item(("ingest", "接入网关", "接入层", "http://ingest-service:8000/health", "service", True))
    assert item["status"] == "warn"
    assert "degraded" in item["detail"]
    assert "kafka" in item["detail"]


def test_item_reason_only_for_abnormal_status():
    ok = monitor._item("pg", "PostgreSQL", "数据层", "ok", "连接正常", 1.0, "data")
    warn = monitor._item("pg", "PostgreSQL", "数据层", "warn", "连接变慢", 1.0, "data")
    assert ok["reason"] == "" and ok["statusText"] == "正常"
    assert warn["reason"] == "连接变慢" and warn["statusText"] == "警告"


def test_collect_health_summary_and_group_order(monkeypatch):
    monkeypatch.setattr(monitor, "SERVICES", [])
    fake = {
        "_check_pg": lambda: monitor._data_item("pg", "PostgreSQL", "数据层", "fail", "挂了", 1.0),
        "_check_os": lambda: monitor._data_item("es", "Elasticsearch", "数据层", "ok", "正常", 1.0),
        "_check_mq": lambda: monitor._data_item("mq", "Kafka", "数据层", "ok", "可达", 1.0),
        "_check_ch": lambda: monitor._data_item("ch", "ClickHouse", "数据层", "warn", "慢", 1.0),
        "_check_redis": lambda: monitor._data_item("redis", "Redis", "数据层", "ok", "可达", 1.0),
        "_check_flink": lambda: monitor._data_item("flink", "Flink", "计算层", "ok", "1 job", 1.0),
        "_check_compute": lambda: monitor._data_item("compute", "内置计算", "计算层", "ok", "解析管线 active", 1.0),
    }
    for name, fn in fake.items():
        monkeypatch.setattr(monitor, name, fn)
    out = monitor.collect_health()
    assert out["summary"] == {"total": 7, "ok": 5, "warn": 1, "fail": 1, "unknown": 0}
    assert out["status"] == "fail"
    assert [i["group"] for i in out["items"]][:1] == ["数据层"]
    assert [i["group"] for i in out["items"]][-1] == "计算层"


# ---------- Elasticsearch 状态映射 ----------

def test_os_yellow_is_warn_with_replica_reason(monkeypatch):
    payload = {"status": "yellow", "number_of_nodes": 1, "active_primary_shards": 14, "unassigned_shards": 2}
    monkeypatch.setattr(monitor, "_http_json", lambda url, **k: (
        _probe(payload=payload) if "_cluster/health" in url
        else _probe(payload=[{"index": "x", "prirep": "r", "state": "UNASSIGNED",
                             "unassigned.reason": "REPLICA_NOT_ASSIGNED"}])
    ))
    item = monitor._check_os()
    assert item["status"] == "warn"
    assert "2 个副本分片未分配" in item["reason"]
    assert "副本没有可用节点承载" in item["reason"]
    assert item["clusterStatus"] == "yellow"


def test_os_green_and_red_mapping(monkeypatch):
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(
        payload={"status": "green", "number_of_nodes": 1, "active_primary_shards": 14}))
    assert monitor._check_os()["status"] == "ok"

    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(
        payload={"status": "red", "number_of_nodes": 1, "active_primary_shards": 10, "unassigned_shards": 4}))
    red = monitor._check_os()
    assert red["status"] == "fail"
    assert "未分配的主分片" in red["reason"]


def test_index_stats_404_means_not_exists(monkeypatch):
    class R:
        status_code = 404
        def json(self): return []
        def raise_for_status(self): pass
    monkeypatch.setattr(monitor.httpx, "get", lambda *a, **k: R())
    out = monitor._os_index_stats("logs-ghost")
    assert out == {"exists": False, "rows": []}


# ---------- 拓扑 ----------

def _topology(fake_health, agents, tenants, recent, index_rows):
    monitor.collect_health = fake_health
    monitor._agents = lambda tenant: agents
    monitor._enabled_tenants = lambda tenant: tenants
    monitor._os_recent_counts = lambda index: recent
    monitor._os_index_stats = lambda index: index_rows


def test_flink_without_jobmanager_is_gray_optional(monkeypatch):
    monkeypatch.setattr(monitor, "FLINK_JOBMANAGER", "")
    item = monitor._check_flink()
    assert item["status"] == "unknown"
    assert item["statusText"] == "未部署（未启用）"
    assert item["standby"] is True and item["deployed"] is False and item["optional"] is True


def test_clickhouse_when_agg_engine_os_is_standby_not_ok(monkeypatch):
    monkeypatch.setattr(monitor, "CH_ACTIVE", False)
    monkeypatch.setattr(monitor, "AGG_ENGINE", "os")
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(payload="Ok."))
    item = monitor._check_ch()
    assert item["status"] == "unknown"
    assert item["statusText"] == "未启用（待机）"
    assert item["standby"] is True and item["deployed"] is True


def test_clickhouse_unreachable_when_agg_engine_os_is_gray_not_deployed(monkeypatch):
    monkeypatch.setattr(monitor, "CH_ACTIVE", False)
    monkeypatch.setattr(monitor, "AGG_ENGINE", "os")
    monkeypatch.setattr(monitor, "_http_json", lambda *a, **k: _probe(ok=False, error="ConnectError"))
    item = monitor._check_ch()
    assert item["enabled"] is False
    assert item["status"] == "unknown"
    assert item["statusText"] == "未部署（未启用）"
    assert item.get("standby") is True
    assert item.get("deployed") is False
    assert item.get("optional") is True


def test_topology_uses_kafka_chain_when_ingest_reports_kafka(monkeypatch):
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "kafka")
    monkeypatch.setattr(monitor, "FLINK_JOBMANAGER", "flink:8081")
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 kafka", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "mq", "name": "Kafka", "status": "ok", "statusText": "正常",
         "detail": "可达", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "flink", "name": "Flink", "status": "ok", "statusText": "正常",
         "detail": "1", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
    ])
    _topology(lambda: health, [], [], {"total": 42, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": True, "rows": []})
    topo = monitor.build_topology("all")
    labels = {(e["source"], e["target"], e["label"]) for e in topo["edges"]}
    assert ("ingest", "mq", "写入缓冲") in labels
    assert ("mq", "flink", "流式解析") in labels
    assert ("flink", "es", "写入索引") in labels
    assert ("ingest", "es", "直接写入") not in labels


def test_topology_uses_direct_chain_when_ingest_reports_direct(monkeypatch):
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 direct", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "compute", "name": "内置计算", "status": "ok", "statusText": "正常",
         "detail": "解析管线 active，规则 2 条，累计处理 7 条", "reason": "", "latencyMs": 1,
         "kind": "data", "mode": "active", "rules": 2, "processed": 7, "matched": 7},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
    ])
    _topology(lambda: health, [], [], {"total": 7, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": True, "rows": []})
    topo = monitor.build_topology("all")
    ids = {n["id"] for n in topo["nodes"]}
    pairs = {(e["source"], e["target"], e["label"]) for e in topo["edges"]}
    assert "compute" in ids
    assert ("ingest", "compute", "解析/归一") in pairs
    assert ("compute", "es", "明细直写") in pairs
    assert ("ingest", "es", "明细直写") not in pairs
    assert ("ingest", "kafka") not in pairs
    by_id = {n["id"]: n for n in topo["nodes"]}
    assert by_id["flink"]["status"] == "unknown"
    assert by_id["flink"]["statusText"] == "未部署（未启用）"
    assert not any(e["source"] == "flink" or e["target"] == "flink" for e in topo["edges"])


def test_topology_keeps_flink_as_gray_optional_node_without_jobmanager(monkeypatch):
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "direct")
    monkeypatch.setattr(monitor, "FLINK_JOBMANAGER", "")
    monkeypatch.setattr(monitor, "CH_ACTIVE", False)
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 direct", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "compute", "name": "内置计算", "status": "ok", "statusText": "正常",
         "detail": "解析管线 active", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "flink", "name": "Flink 解析", "status": "unknown", "statusText": "未部署（未启用）",
         "detail": "未部署（未启用）", "reason": "", "latencyMs": 0, "kind": "data",
         "enabled": False, "standby": True, "deployed": False, "optional": True},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
    ])
    _topology(lambda: health, [], [], {"total": 7, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": True, "rows": []})
    topo = monitor.build_topology("all")
    flinks = [n for n in topo["nodes"] if n["id"] == "flink"]
    assert len(flinks) == 1
    assert flinks[0]["layer"] == "compute"
    assert flinks[0]["status"] == "unknown"
    assert flinks[0]["meta"]["active"] is False
    assert flinks[0]["meta"]["deployed"] is False


def test_topology_keeps_clickhouse_as_gray_optional_node_when_not_deployed(monkeypatch):
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "direct")
    monkeypatch.setattr(monitor, "FLINK_JOBMANAGER", "")
    monkeypatch.setattr(monitor, "CH_ACTIVE", False)
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 direct", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "ch", "name": "ClickHouse", "status": "unknown", "statusText": "未部署（未启用）",
         "detail": "未部署（AGG_ENGINE=os，聚合走 ES）", "reason": "", "latencyMs": 0,
         "kind": "data", "enabled": False, "standby": True, "deployed": False, "optional": True},
    ])
    _topology(lambda: health, [], [], {"total": 7, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": True, "rows": []})
    topo = monitor.build_topology("all")
    by_id = {n["id"]: n for n in topo["nodes"]}
    assert "ch" in by_id
    ch = by_id["ch"]
    assert ch["layer"] == "storage"
    assert ch["status"] == "unknown"
    assert ch["label"] == "ClickHouse（未部署）"
    assert ch["meta"]["active"] is False
    assert ch["meta"]["deployed"] is False
    assert ch["meta"]["optional"] is True
    assert "flink" in by_id
    assert "consumer" not in by_id
    assert not any(e["source"] == "ch" or e["target"] == "ch" for e in topo["edges"])


def test_topology_keeps_unhealthy_flink_visible_instead_of_fallback_consumer(monkeypatch):
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "kafka")
    monkeypatch.setattr(monitor, "FLINK_JOBMANAGER", "flink:8081")
    monkeypatch.setattr(monitor, "CH_ACTIVE", False)
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 kafka", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "mq", "name": "Kafka", "status": "ok", "statusText": "正常",
         "detail": "可达", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "flink", "name": "Flink JobManager", "status": "warn", "statusText": "警告",
         "detail": "探活失败", "reason": "连接拒绝", "latencyMs": 1, "kind": "data"},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
    ])
    _topology(lambda: health, [], [], {"total": 7, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": True, "rows": []})
    topo = monitor.build_topology("all")
    ids = {n["id"] for n in topo["nodes"]}
    pairs = {(e["source"], e["target"]) for e in topo["edges"]}
    assert "flink" in ids
    assert "consumer" not in ids
    assert ("mq", "flink") in pairs


def test_topology_marks_missing_and_yellow_index(monkeypatch):
    health = _health_map([])
    tenants = [{"code": "i6000", "name": "i6000 业务"}, {"code": "log-system", "name": "平台"}]

    def stats(index):
        if index == "logs-i6000":
            return {"exists": True, "rows": [{"index": "logs-i6000", "docs.count": "120",
                                              "health": "yellow", "status": "open"}]}
        return {"exists": True, "rows": []}

    _topology(lambda: health, [], tenants, {"total": 0, "hosts": {}, "tenants": {}, "windowMinutes": 15},
              {"exists": False, "rows": []})
    monitor._os_index_stats = stats
    topo = monitor.build_topology("all")
    by_id = {n["id"]: n for n in topo["nodes"]}
    assert by_id["tenant:i6000"]["status"] == "warn"
    assert by_id["index:i6000"]["statusText"] == "yellow"
    assert by_id["index:i6000"]["meta"]["docs"] == 120
    assert by_id["tenant:log-system"]["status"] == "fail"
    assert by_id["tenant:log-system"]["statusText"] == "索引不存在"


# ---------- 诊断 ----------

def _diagnose_env(monkeypatch, agents, recent=None, creds=1, ns=("i6000-01",), hosts=1, search_status=200):
    recent = recent or {"total": 5, "hosts": {}, "tenants": {}, "windowMinutes": 15}
    health = _health_map([
        {"id": "ingest", "name": "接入网关", "status": "ok", "statusText": "正常",
         "detail": "服务运行中；写入模式 kafka", "reason": "", "latencyMs": 1, "kind": "service"},
        {"id": "kafka", "name": "Kafka", "status": "ok", "statusText": "正常",
         "detail": "可达", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "es", "name": "Elasticsearch", "status": "ok", "statusText": "正常",
         "detail": "green", "reason": "", "latencyMs": 1, "kind": "data"},
        {"id": "web", "name": "Web", "status": "ok", "statusText": "正常",
         "detail": "运行中", "reason": "", "latencyMs": 1, "kind": "service"},
    ])
    monkeypatch.setattr(monitor, "collect_health", lambda: health)
    monkeypatch.setattr(monitor, "_agents", lambda tenant: agents)
    monkeypatch.setattr(monitor, "pg_scalar", lambda sql, params=(): creds)
    monkeypatch.setattr(monitor, "pg_query",
                        lambda sql, params=(): [{"namespace": n} for n in ns] if "namespace_tenant" in sql
                        else [{"x": 1}] * hosts)
    monkeypatch.setattr(monitor, "_os_index_stats", lambda index: {"exists": True, "rows": []})
    monkeypatch.setattr(monitor, "_os_recent_counts", lambda index: recent)

    class Resp:
        status_code = search_status
        def json(self): return {"total": 3, "index": "logs-i6000"}
    monkeypatch.setattr(monitor.httpx, "post", lambda *a, **k: Resp())


def test_diagnose_without_collector_fails_and_skips_heartbeat(monkeypatch):
    _diagnose_env(monkeypatch, [], {"total": 5, "hosts": {}, "tenants": {}, "windowMinutes": 15})
    out = monitor.run_diagnose("i6000", None, "Bearer x")
    checks = {c["key"]: c for c in out["checks"]}
    assert checks["collector_registered"]["status"] == "fail"
    assert checks["collector_heartbeat"]["status"] == "skip"
    assert out["overall"] == "fail"


def test_diagnose_no_recent_write_is_fail(monkeypatch):
    _diagnose_env(monkeypatch, [{"hostname": "h1", "tenant": "i6000", "version": "1.0",
                                 "lastSeen": "—", "gapSec": 10.0, "status": "ok",
                                 "reason": "10 秒前收到心跳"}],
                  {"total": 0, "hosts": {}, "tenants": {}, "windowMinutes": 15})
    out = monitor.run_diagnose("i6000", None, "Bearer x")
    checks = {c["key"]: c for c in out["checks"]}
    assert checks["recent_write"]["status"] == "fail"
    assert "没有新日志写入" in checks["recent_write"]["detail"]
    assert out["overall"] == "fail"


def test_diagnose_os_aggregation_error_degrades_to_warn(monkeypatch):
    _diagnose_env(monkeypatch, [{"hostname": "h1", "tenant": "i6000", "version": "1.0",
                                 "lastSeen": "—", "gapSec": 10.0, "status": "ok",
                                 "reason": "10 秒前收到心跳"}],
                  {"total": 0, "hosts": {}, "tenants": {}, "windowMinutes": 15, "error": "boom"})
    out = monitor.run_diagnose("i6000", None, "Bearer x")
    checks = {c["key"]: c for c in out["checks"]}
    assert checks["recent_write"]["status"] == "warn"
    assert out["overall"] == "warn"


def test_diagnose_missing_namespace_mapping_is_warn(monkeypatch):
    _diagnose_env(monkeypatch, [{"hostname": "h1", "tenant": "i6000", "version": "1.0",
                                 "lastSeen": "—", "gapSec": 10.0, "status": "ok",
                                 "reason": "10 秒前收到心跳"}], ns=())
    out = monitor.run_diagnose("i6000", None, "Bearer x")
    checks = {c["key"]: c for c in out["checks"]}
    assert checks["namespace_mapping"]["status"] == "warn"
    assert "未配置 Namespace 映射" in checks["namespace_mapping"]["detail"]


def test_diagnose_skips_query_readback_without_token(monkeypatch):
    _diagnose_env(monkeypatch, [{"hostname": "h1", "tenant": "i6000", "version": "1.0",
                                 "lastSeen": "—", "gapSec": 10.0, "status": "ok",
                                 "reason": "10 秒前收到心跳"}])
    called = []
    monkeypatch.setattr(monitor.httpx, "post", lambda *a, **k: called.append(1))
    out = monitor.run_diagnose("i6000", None, None)
    checks = {c["key"]: c for c in out["checks"]}
    assert checks["query_readback"]["status"] == "warn"
    assert called == []
