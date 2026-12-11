"""清单回归：代理 Deployment 必须保持“单副本 + tcpSocket 探针 + 够用的 CPU”。

这几条是现场事故的直接防线，任何一条被改回老写法都要在 CI 里立刻暴露：
- python+TLS 探针在认证慢时会超时被杀，反过来制造 CrashLoop；
- 单副本用默认 maxUnavailable（25%≈1）等于先杀后建，发版期间没有数据库入口；
- 50m 的 requests 对 PBKDF2 这种单线程密码学计算等于没给 CPU。
"""
from __future__ import annotations

from pathlib import Path

import pytest
import yaml

REPO = Path(__file__).resolve().parents[2]
MANIFESTS = [
    REPO / "deploy/manifests/ruilog-managed.template.yaml",
    REPO / "deploy/manifests/ruilog-huawei-nacos-startup.yaml",
]


def _proxy_deployment(path: Path) -> dict:
    for doc in yaml.safe_load_all(path.read_text(encoding="utf-8")):
        if not doc or doc.get("kind") != "Deployment":
            continue
        if doc.get("metadata", {}).get("name") == "ruilog-gaussdb-proxy":
            return doc
    raise AssertionError(f"{path} 里找不到代理 Deployment")


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_single_replica_with_safe_rollout(path):
    spec = _proxy_deployment(path)["spec"]
    assert spec["replicas"] == 1
    rolling = spec["strategy"]["rollingUpdate"]
    assert rolling["maxUnavailable"] == 0
    assert rolling["maxSurge"] == 1


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_probes_are_tcp_socket(path):
    container = _proxy_deployment(path)["spec"]["template"]["spec"]["containers"][0]
    for probe in ("readinessProbe", "livenessProbe"):
        assert "exec" not in container[probe], f"{probe} 又改回 exec 探针了"
        assert container[probe]["tcpSocket"]["port"] == 36543
        assert container[probe]["timeoutSeconds"] <= 3


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_resources_fit_crypto_workload(path):
    res = _proxy_deployment(path)["spec"]["template"]["spec"]["containers"][0]["resources"]
    assert res["requests"]["cpu"] in ("500m", 0.5)
    assert str(res["limits"]["cpu"]) in ("1", "1000m")


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_proxy_env_switches_present(path):
    container = _proxy_deployment(path)["spec"]["template"]["spec"]["containers"][0]
    names = {item["name"] for item in container.get("env", [])}
    assert "GAUSSDB_PROXY_CONNECT_TIMEOUT" in names
    assert "GAUSSDB_PROXY_MAX_CONN" in names


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_no_pointless_anti_affinity(path):
    pod = _proxy_deployment(path)["spec"]["template"]["spec"]
    assert "affinity" not in pod, "单副本下 podAntiAffinity 没有意义，别留着误导维护者"


@pytest.mark.parametrize("path", MANIFESTS, ids=lambda p: p.name)
def test_prestop_present(path):
    container = _proxy_deployment(path)["spec"]["template"]["spec"]["containers"][0]
    assert "sleep" in " ".join(container["lifecycle"]["preStop"]["exec"]["command"])
