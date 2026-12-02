#!/usr/bin/env python3
"""ES 7 / ES 8 兼容冒烟：同一套动作在两代引擎上跑通。

覆盖平台真实用到的能力：索引模板、按天索引+读写别名、bulk 写入（含 type 剥离）、
计数/检索、ILM 保留策略。任一环节失败即退出非 0。

用法：
  SEARCH_URL=http://es:9200 python scripts/smoke-es-compat.py
  SEARCH_URL=http://es:9200 SEARCH_USER=elastic SEARCH_PASSWORD=xxx python scripts/smoke-es-compat.py
"""
import json
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "services"))
sys.path.insert(0, os.path.join(ROOT, "services", "ingest-service"))

from es_gateway import EsClient, bulk  # noqa: E402
from app import index_manager  # noqa: E402

TENANT = os.getenv("SMOKE_TENANT", "smoke")
TEMPLATE_PATH = os.path.join(ROOT, "deploy", "shared", "elasticsearch",
                             "index-templates", "logs-template.json")
STEPS = []


def step(name, fn):
    t0 = time.time()
    try:
        detail = fn() or ""
        STEPS.append({"step": name, "ok": True, "ms": round((time.time() - t0) * 1000), "detail": detail})
    except Exception as e:  # noqa: BLE001
        STEPS.append({"step": name, "ok": False, "ms": round((time.time() - t0) * 1000), "error": str(e)[:300]})
        raise


def main() -> int:
    client = EsClient.from_env()
    print(f"[smoke] url={client.url} version={client.version}", flush=True)

    def _info():
        info = client.info()
        return f"version={info['version']['number']} cluster={info['cluster_name']}"

    step("info", _info)

    def _template():
        body = json.load(open(TEMPLATE_PATH, encoding="utf-8"))
        client._send("PUT", "/_index_template/ruilog-logs", body=body)
        return "logs-* template applied"

    step("index_template(_index_template)", _template)

    index_manager.forget(TENANT)
    today = index_manager.index_date()

    def _alias():
        target = index_manager.ensure_write_target(client, TENANT)
        assert target == f"logs-{TENANT}-write", target
        aliases = client.indices.get_alias(name=f"logs-{TENANT}")
        assert f"logs-{TENANT}-{today}" in aliases, aliases
        return target

    step("index+read/write alias", _alias)

    def _bulk():
        docs = [
            # 第一条带 _type：ES8 会拒绝，网关必须剥掉
            {"_index": f"logs-{TENANT}-write", "_id": "smoke-1", "_type": "_doc",
             "_source": {"event_id": "smoke-1", "tenant_id": TENANT,
                         "@timestamp": "2026-12-01T02:00:00Z", "message": "hello es", "level": "INFO"}},
            {"_index": f"logs-{TENANT}-write", "_id": "smoke-2",
             "_source": {"event_id": "smoke-2", "tenant_id": TENANT,
                         "@timestamp": "2026-12-01T02:01:00Z", "message": "second", "level": "WARN"}},
            {"_op_type": "update", "_index": f"logs-{TENANT}-write", "_id": "smoke-2", "doc": {"level": "ERROR"}},
        ]
        ok, errors = bulk(client, docs, raise_on_error=False)
        assert not errors, errors
        return f"written={ok}"

    step("bulk(index/update,no _type)", _bulk)

    def _count():
        # 默认 refresh_interval=1s，刚写完立刻 count 可能还是 0，这里按真实近实时语义等一小会
        deadline = time.time() + 3
        n = 0
        while True:
            n = client.count(index=f"logs-{TENANT}-write")["count"]
            if n == 2 or time.time() > deadline:
                break
            time.sleep(0.3)
        assert n == 2, n
        return f"count={n}"

    step("count(alias)", _count)

    def _search():
        res = client.search(index=f"logs-{TENANT}", body={"query": {"match": {"message": "hello"}}})
        hits = res["hits"]["hits"]
        assert len(hits) == 1, len(hits)
        return f"hits={len(hits)} total={res['hits']['total']}"

    step("search(read alias)", _search)

    def _ilm():
        body = {"policy": {"phases": {
            "hot": {"min_age": "0ms", "actions": {"set_priority": {"priority": 100}}},
            "delete": {"min_age": "1d", "actions": {"delete": {}}},
        }}}
        client.transport.perform_request("PUT", "/_ilm/policy/ruilog-detail-retention", body=body)
        got = client.transport.perform_request("GET", "/_ilm/policy/ruilog-detail-retention")
        assert got["ruilog-detail-retention"]["policy"]["phases"], got
        return "ILM policy upserted"

    step("ilm_policy", _ilm)

    def _cleanup():
        client.indices.delete(index=f"logs-{TENANT}-{today}", ignore_unavailable=True)
        return "smoke index removed"

    step("cleanup", _cleanup)

    print(json.dumps({"version": client.version, "url": client.url, "steps": STEPS},
                     ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:  # noqa: BLE001
        print(json.dumps({"url": os.getenv("SEARCH_URL"), "steps": STEPS}, ensure_ascii=False, indent=2))
        sys.exit(1)
