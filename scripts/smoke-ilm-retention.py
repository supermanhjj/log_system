#!/usr/bin/env python3
"""保留期（ILM）端到端验证：写策略 → 绑存量 → 到点真删。

用法：
  SEARCH_URL=http://es:9200 python scripts/smoke-ilm-retention.py
  SEARCH_URL=http://es:9201 SEARCH_USER=elastic SEARCH_PASSWORD=xxx \
      python scripts/smoke-ilm-retention.py

验证三件事（不再只看"接口返回成功"）：
1) apply_detail_retention() 写出策略，并把策略绑到所有 logs-*-* 日期索引；
2) 存量索引在 `_ilm/explain` 里确实是 managed=true，策略名对得上；
3) 用一条 0ms 删除策略 + 临时索引，等 ILM 把索引真的删掉（不用等几天）。

注意：第 3 步会临时把集群的 indices.lifecycle.poll_interval 改成 1s，
结束后恢复；只在测试集群执行，不要打到生产。
"""
import json
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "services"))
sys.path.insert(0, os.path.join(ROOT, "services", "system-service"))

from es_gateway import EsClient  # noqa: E402
from app import storage  # noqa: E402

TEST_POLICY = "ruilog-ilm-selftest"


def main() -> int:
    days = int(os.getenv("SMOKE_RETAIN_DAYS", "7"))
    client = EsClient.from_env()
    print(f"[ilm] url={client.url} version={client.version}", flush=True)

    applied = storage.apply_detail_retention(days)
    print(f"[ilm] policy={applied['policy']} bound={applied['boundIndices']} days={days}", flush=True)

    managed = 0
    if applied["boundIndices"]:
        explain = client.transport.perform_request(
            "GET", f"/{storage.DETAIL_INDEX_PATTERN}/_ilm/explain") or {}
        indices = explain.get("indices") or {}
        managed = sum(1 for v in indices.values() if v.get("managed"))
        unmanaged = [k for k, v in indices.items() if not v.get("managed")]
        assert not unmanaged, f"仍有未托管索引：{unmanaged}"
        assert managed, "存量索引一个都没被 ILM 托管"
        print(f"[ilm] 存量托管校验通过：managed={managed}", flush=True)
    else:
        print("[ilm] 当前没有日期索引，跳过存量托管校验", flush=True)

    idx = f"logs-ilmtest-{int(time.time())}"
    client.indices.create(index=idx)
    client.transport.perform_request(
        "PUT", f"/_ilm/policy/{TEST_POLICY}",
        body={"policy": {"phases": {"delete": {"min_age": "0ms",
                                              "actions": {"delete": {}}}}}})
    client.indices.put_settings(idx, {"index": {"lifecycle": {"name": TEST_POLICY}}})
    client.transport.perform_request(
        "PUT", "/_cluster/settings",
        body={"transient": {"indices.lifecycle.poll_interval": "1s"}})
    try:
        deadline = time.time() + 20
        while time.time() < deadline and client.indices.exists(index=idx):
            time.sleep(1)
        assert not client.indices.exists(index=idx), "ILM 没有按策略删除测试索引"
        print("[ilm] 真删验证通过：临时索引已被 ILM 删除", flush=True)
    finally:
        client.transport.perform_request(
            "PUT", "/_cluster/settings",
            body={"transient": {"indices.lifecycle.poll_interval": None}})
        client.indices.delete(index=idx, ignore_unavailable=True)
        client.transport.perform_request("DELETE", f"/_ilm/policy/{TEST_POLICY}")

    print(json.dumps({"version": client.version, "url": client.url, "days": days,
                      "managed": managed, "deleted": True}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa: BLE001
        print(f"[ilm] FAILED: {type(e).__name__}: {e}", flush=True)
        sys.exit(1)
