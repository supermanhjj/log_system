#!/usr/bin/env python3
"""Nacos 模式 web initContainer：读取 Nacos web 段并用内置模板渲染 nginx。"""
from __future__ import annotations

import os
import re
import sys
from pathlib import Path

TEMPLATE = Path(os.getenv("NGINX_TEMPLATE", "/app/config/nginx-k8s.conf"))
OUTPUT = Path(os.getenv("NGINX_OUTPUT", "/etc/nginx/conf.d/default.conf"))


def resolver() -> str:
    explicit = (os.getenv("NGINX_RESOLVER") or "").strip()
    if explicit:
        return explicit
    try:
        for line in Path("/etc/resolv.conf").read_text(encoding="utf-8").splitlines():
            if line.startswith("nameserver"):
                value = line.split()[1]
                if value:
                    return value
    except Exception:
        pass
    raise RuntimeError("Nacos web 段未提供 NGINX_RESOLVER，且 /etc/resolv.conf 没有 nameserver")


def main() -> int:
    if not TEMPLATE.exists():
        raise RuntimeError(f"nginx 模板不存在：{TEMPLATE}")
    namespace = (os.getenv("POD_NAMESPACE") or "").strip()
    if not namespace:
        raise RuntimeError("POD_NAMESPACE 为空")
    text = TEMPLATE.read_text(encoding="utf-8")
    text = text.replace("__RESOLVER__", resolver()).replace("__NAMESPACE__", namespace)
    unresolved = re.findall(r"__[A-Z][A-Z0-9_]*__", text)
    if unresolved:
        raise RuntimeError(f"nginx 模板仍有未替换占位符：{unresolved}")
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(text, encoding="utf-8")
    print(f"[web] rendered {OUTPUT} resolver={resolver()} namespace={namespace}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:  # noqa: BLE001
        print(f"[web] 错误：{exc}", file=sys.stderr)
        raise SystemExit(1)
