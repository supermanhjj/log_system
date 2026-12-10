#!/usr/bin/env python3
"""Nacos 2.x YAML 配置加载器。

仅用于 CONFIG_SOURCE=nacos 的启动路径；默认 env 模式完全不经过这里。
Nacos 配置约定：
  common:                 所有服务共享
  services.<service>:     当前服务专属，优先级高于 common
值建议直接使用现有环境变量名（如 MYSQL_HOST），启动时拍平为环境变量。
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import sys
from typing import Any
from urllib.parse import urlparse

import httpx
import yaml

PROTECTED = {
    "CONFIG_SOURCE",
    "SERVICE_NAME",
    "POD_NAMESPACE",
    "NACOS_SERVER_ADDR",
    "NACOS_CONTEXT_PATH",
    "NACOS_NAMESPACE",
    "NACOS_GROUP",
    "NACOS_DATA_ID",
    "NACOS_USERNAME",
    "NACOS_PASSWORD",
    "NACOS_AUTH_ENABLED",
    "NACOS_TENANT",
    "NACOS_TIMEOUT",
    "NACOS_TLS_VERIFY",
}


def log(msg: str) -> None:
    print(f"[nacos] {msg}", file=sys.stderr)


def _bases() -> list[str]:
    raw = (os.getenv("NACOS_SERVER_ADDR") or "").strip()
    if not raw:
        raise RuntimeError("NACOS_SERVER_ADDR 未设置")
    bases = []
    for item in raw.split(","):
        item = item.strip().rstrip("/")
        if not item:
            continue
        parsed = urlparse(item)
        if not parsed.scheme:
            item = "http://" + item
        if not urlparse(item).path or urlparse(item).path == "/":
            item = item.rstrip("/") + "/nacos"
        bases.append(item.rstrip("/"))
    if not bases:
        raise RuntimeError("NACOS_SERVER_ADDR 为空")
    return bases


def _timeout() -> float:
    try:
        return max(1.0, float(os.getenv("NACOS_TIMEOUT", "10")))
    except ValueError:
        return 10.0


def _verify() -> bool:
    return (os.getenv("NACOS_TLS_VERIFY", "true").lower() not in {"0", "false", "no"})


def _login(base: str, user: str, password: str) -> str:
    url = base + "/v1/auth/login"
    resp = httpx.post(url, data={"username": user, "password": password}, timeout=_timeout(), verify=_verify())
    resp.raise_for_status()
    data = resp.json()
    token = data.get("accessToken") or data.get("token") or ""
    if not token:
        raise RuntimeError("Nacos 登录成功但未返回 accessToken")
    return token


def _fetch_text(base: str, token: str | None, config: dict[str, str]) -> str:
    url = base + "/v1/cs/configs"
    params = dict(config)
    if token:
        params["accessToken"] = token
    resp = httpx.get(url, params=params, timeout=_timeout(), verify=_verify())
    if resp.status_code in (401, 403) and not token:
        # 部分自建 Nacos 允许用户名/密码直接带在配置查询上
        user = os.getenv("NACOS_USERNAME", "")
        password = os.getenv("NACOS_PASSWORD", "")
        if user and password:
            params["username"] = user
            params["password"] = password
            resp = httpx.get(url, params=params, timeout=_timeout(), verify=_verify())
    resp.raise_for_status()
    text = resp.text
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return text
    if isinstance(payload, dict) and isinstance(payload.get("content"), str):
        return payload["content"]
    return text


def _load_yaml(text: str) -> dict[str, Any]:
    try:
        data = yaml.safe_load(text)
    except yaml.YAMLError as exc:
        raise RuntimeError(f"Nacos 配置不是合法 YAML：{exc}") from exc
    if not isinstance(data, dict):
        raise RuntimeError("Nacos YAML 顶层必须是 map")
    return data


def _stringify(value: Any, key: str) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    if value is None:
        return ""
    if isinstance(value, (str, int, float)):
        return str(value)
    raise RuntimeError(f"Nacos 配置 {key} 必须是标量，不能是 map/list")


def _merge_env(config: dict[str, Any], service: str) -> dict[str, str]:
 common = config.get("common") or {}
 services = config.get("services") or {}
 if not isinstance(common, dict) or not isinstance(services, dict):
    raise RuntimeError("Nacos YAML 需要 common 和 services 两个 map")
 specific = services.get(service) or {}
 if not isinstance(specific, dict):
    raise RuntimeError(f"services.{service} 必须是 map")
 result: dict[str, str] = {}
 for source in (common, specific):
  for key, value in source.items():
   key = str(key)
   if key in PROTECTED:
    continue
   result[key] = _stringify(value, key)
 return result


def fetch() -> dict[str, str]:
    service = (os.getenv("SERVICE_NAME") or "").strip()
    if not service:
        raise RuntimeError("Nacos 模式必须设置 SERVICE_NAME")
    namespace = (os.getenv("NACOS_NAMESPACE") or "").strip()
    config = {
        "dataId": os.getenv("NACOS_DATA_ID", "ruilog-application"),
        "group": os.getenv("NACOS_GROUP", "DEFAULT_GROUP"),
        # namespaceId 是控制台/部分网关的口径，v1 配置接口不认，保留只为兼容
        "namespaceId": namespace or "public",
    }
    # v1 /cs/configs 的命名空间参数名为 tenant（历史叫法），缺省即 public。
    # 现场按 NACOS_TENANT 显式指定；未指定时回落到 NACOS_NAMESPACE，
    # 这样老清单只填 NACOS_NAMESPACE 也能读到非 public 命名空间的配置。
    tenant = (os.getenv("NACOS_TENANT") or namespace or "").strip()
    if tenant and tenant != "public":
        config["tenant"] = tenant

    user = (os.getenv("NACOS_USERNAME") or "").strip()
    password = (os.getenv("NACOS_PASSWORD") or "").strip()
    auth = (os.getenv("NACOS_AUTH_ENABLED", "1" if user else "0").lower() not in {"0", "false", "no"})

    last_error: Exception | None = None
    for base in _bases():
        try:
            token = _login(base, user, password) if auth and user else None
            text = _fetch_text(base, token, config)
            data = _load_yaml(text)
            env = _merge_env(data, service)
            log(f"从 {base} 读取 {config['dataId']}/{config['group']}/{config['namespaceId']}，服务 {service}，{len(env)} 项")
            return env
        except Exception as exc:  # noqa: BLE001 - 多地址时继续尝试下一个
            last_error = exc
            log(f"连接 {base} 失败：{exc}")
    raise RuntimeError(f"Nacos 配置读取失败：{last_error}")


def write_env(path: str, env: dict[str, str]) -> None:
    with open(path, "w", encoding="utf-8") as f:
        for key, value in env.items():
            f.write(f"export {key}={shlex.quote(value)}\n")
    os.chmod(path, 0o600)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--service", default=os.getenv("SERVICE_NAME", ""))
    parser.add_argument("--export-env", default="")
    args = parser.parse_args()
    if args.service:
        os.environ["SERVICE_NAME"] = args.service
    env = fetch()
    if args.export_env:
        write_env(args.export_env, env)
    else:
        os.environ.update(env)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:  # noqa: BLE001
        log(f"错误：{exc}")
        raise SystemExit(1)
