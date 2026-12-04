"""Elasticsearch 7 / 8 统一访问层（纯 HTTP，不依赖任何 ES/OS 客户端 SDK）。

为什么不用 SDK
--------------
- elasticsearch-py 8 会校验响应头 `X-Elastic-Product`，ES 7.10.2 不带这个头，直接拒连；
- es_gateway 对 ES 8 的参数与类型语义没有保证。
没有任何一个 SDK 能同时覆盖 7 与 8 两代，因此统一走 REST：
`_bulk`、`_aliases`、`_search`、`_cat`、`_ilm`、`_index_template` 在 7/8 上语义一致，
真正的差异只有两处——安全连接（8 默认 HTTPS+认证，现场是 HTTP+账号密码）
和更严格的参数校验（8 不接受 type）。

配置口径（SEARCH_* 优先，OPENSEARCH_* 仅作旧配置回退）
----------------------------------------------------
  SEARCH_URL            http://es-host:9200 或 https://es-host:9200
  SEARCH_USER/SEARCH_PASSWORD   账号密码（现场 ES8 就是这套）
  SEARCH_API_KEY        API Key（`id:key` 或已编码串）
  SEARCH_CA_CERT        CA 证书路径（https 自签时）
  SEARCH_INSECURE=1     跳过证书校验（仅调试用）
  SEARCH_VERSION=7|8    强制版本；不填则第一次请求时探测 `GET /`
  SEARCH_TIMEOUT=30     单次请求超时秒数
"""
import base64
import json
import logging
import os
import threading
import time
from typing import Any, Dict, Iterable, List, Optional, Tuple

import httpx

log_es = logging.getLogger("es.gateway")

# 明细日志保留策略名：写入侧建索引、管理侧改配置都绑这一个策略。
# 单独放在这里，避免 ingest / system 两个服务各写一份字符串（名字不一致会出现"策略在、索引没绑"）。
DETAIL_RETENTION_POLICY = "ruilog-detail-retention"

_TRANSIENT_EXC_NAMES = {
    "ConnectionError", "ConnectTimeout", "ConnectionTimeout", "ReadTimeout",
    "TransportError", "TimeoutError", "Timeout", "EOFError", "BrokenPipeError",
    "ConnectionResetError", "ConnectionRefusedError", "RemoteProtocolError",
}
_TRANSIENT_MSG_HINTS = (
    "RemoteDisconnected", "Connection aborted", "Connection refused",
    "Max retries exceeded", "timed out", "EOF occurred", "Connection reset",
)


class SearchError(RuntimeError):
    """检索层错误：带上 HTTP 状态码与服务端返回体，便于排障。"""

    def __init__(self, message: str, status: Optional[int] = None, body: Any = None):
        super().__init__(message)
        self.status = status
        self.body = body


def _is_transient(e: Exception) -> bool:
    if type(e).__name__ in _TRANSIENT_EXC_NAMES:
        return True
    msg = str(e)
    return any(h in msg for h in _TRANSIENT_MSG_HINTS)


def _first_env(*names: str, default: str = "") -> str:
    for n in names:
        v = (os.getenv(n) or "").strip()
        if v:
            return v
    return default


def resolve_url() -> str:
    """检索入口：SEARCH_URL 优先，旧配置 OPENSEARCH_* 兼容回退。"""
    url = _first_env("SEARCH_URL", "OPENSEARCH_URL")
    if url:
        return url.rstrip("/")
    scheme = _first_env("SEARCH_SCHEME", "OPENSEARCH_SCHEME", default="http")
    host = _first_env("SEARCH_HOST", "OPENSEARCH_HOST", default="elasticsearch")
    port = _first_env("SEARCH_PORT", "OPENSEARCH_PORT", default="9200")
    return f"{scheme}://{host}:{port}"


def _auth_from_env() -> Tuple[Optional[Tuple[str, str]], Optional[str]]:
    """返回 (basic 账号密码, ApiKey 头值)。ApiKey 优先。"""
    api_key = _first_env("SEARCH_API_KEY")
    if api_key:
        token = api_key
        if ":" in api_key and not api_key.startswith("=="):
            token = base64.b64encode(api_key.encode("utf-8")).decode("ascii")
        return None, token
    user = _first_env("SEARCH_USER", "OPENSEARCH_USER")
    pwd = _first_env("SEARCH_PASSWORD", "OPENSEARCH_PASSWORD")
    if user and pwd:
        return (user, pwd), None
    return None, None


def _verify_from_env() -> Any:
    if _first_env("SEARCH_INSECURE").lower() in ("1", "true", "yes", "on"):
        return False
    ca = _first_env("SEARCH_CA_CERT")
    if ca:
        return ca
    # 未显式配置时默认校验证书；只有内网自签才需要 SEARCH_CA_CERT/SEARCH_INSECURE。
    return True


def _timeout_from_env() -> httpx.Timeout:
    total = float(_first_env("SEARCH_TIMEOUT", default="30") or 30)
    return httpx.Timeout(total, connect=min(5.0, total))


class _Indices:
    """`client.indices` 子集：只保留平台实际用到的索引/别名元数据操作。"""

    def __init__(self, client: "EsClient"):
        self._c = client

    def exists(self, index: Any, **kw) -> bool:
        path = f"/{_join(index)}"
        status, _ = self._c._send("HEAD", path, ignore=(404,), head_only=True)
        return status == 200

    def exists_alias(self, name: str, **kw) -> bool:
        status, _ = self._c._send("HEAD", f"/_alias/{name}", ignore=(404,), head_only=True)
        return status == 200

    def create(self, index: str, body: Optional[Dict[str, Any]] = None, **kw) -> Dict[str, Any]:
        return self._c._send("PUT", f"/{index}", body=body)[1]

    def delete(self, index: Any, ignore_unavailable: bool = False, **kw) -> Dict[str, Any]:
        params = {"ignore_unavailable": "true"} if ignore_unavailable else None
        return self._c._send("DELETE", f"/{_join(index)}", params=params, ignore=(404,))[1]

    def get_mapping(self, index: Any = "_all", **kw) -> Dict[str, Any]:
        return self._c._send("GET", f"/{_join(index)}/_mapping")[1]

    def get_alias(self, name: Optional[str] = None, ignore: Optional[int] = None, **kw) -> Dict[str, Any]:
        path = f"/_alias/{name}" if name else "/_alias"
        ignore_codes = (404,) if ignore == 404 else ()
        status, data = self._c._send("GET", path, ignore=ignore_codes)
        return data or {}

    def get(self, index: Any, ignore: Optional[int] = None, **kw) -> Dict[str, Any]:
        ignore_codes = (404,) if ignore == 404 else ()
        status, data = self._c._send("GET", f"/{_join(index)}", ignore=ignore_codes)
        return data or {}

    def update_aliases(self, body: Dict[str, Any], **kw) -> Dict[str, Any]:
        return self._c._send("POST", "/_aliases", body=body)[1]

    def put_settings(self, index: Any, body: Dict[str, Any],
                     ignore_missing: bool = True, **kw) -> Dict[str, Any]:
        """PUT /{index}/_settings；index 可带通配符。

        `ignore_missing=True` 时，通配符没有匹配到任何索引按成功处理
        （ES 返回 404 index_not_found），保留期绑定不需要为此报错。
        """
        status, data = self._c._send(
            "PUT", f"/{_join(index)}/_settings", body=body,
            ignore=(404,) if ignore_missing else ())
        return data


class _Cat:
    """`_cat/*` 兼容层：默认 JSON，等价于 SDK 的 `client.cat.indices(...)`。"""

    def __init__(self, client: "EsClient"):
        self._c = client

    def _json(self, path: str, params: Optional[Dict[str, Any]]) -> Any:
        clean = {k: v for k, v in (params or {}).items() if v is not None}
        clean.setdefault("format", "json")
        return self._c._send("GET", path, params=clean)[1]

    def indices(self, **params) -> Any:
        return self._json("/_cat/indices", params)

    def aliases(self, **params) -> Any:
        return self._json("/_cat/aliases", params)


class _Cluster:
    def __init__(self, client: "EsClient"):
        self._c = client

    def stats(self, **params) -> Dict[str, Any]:
        clean = {k: v for k, v in params.items() if v is not None}
        return self._c._send("GET", "/_cluster/stats", params=clean or None)[1]

    def health(self, **params) -> Dict[str, Any]:
        return self._c.cluster_health(**params)


class _Transport:
    """兼容少量直接调用 REST 的旧代码（如 ILM 策略 PUT）。"""

    def __init__(self, client: "EsClient"):
        self._c = client

    def perform_request(self, method: str, path: str, body: Optional[Dict[str, Any]] = None,
                        params: Optional[Dict[str, Any]] = None, **kw) -> Any:
        return self._c._send(method, path if path.startswith("/") else f"/{path}",
                             body=body, params=params)[1]


class EsClient:
    """ES 7/8 的最小客户端，接口命名与旧 es_gateway 调用保持一致。"""

    def __init__(self, url: Optional[str] = None, user: Optional[str] = None,
                 password: Optional[str] = None, api_key: Optional[str] = None,
                 verify: Any = None, timeout: Optional[httpx.Timeout] = None,
                 retries: int = 2):
        self.url = (url or resolve_url()).rstrip("/")
        basic, key = _auth_from_env()
        if user and password:
            basic, key = (user, password), None
        if api_key:
            basic, key = None, api_key
        self._basic = basic
        self._api_key = key
        self._retries = max(1, retries)
        self.indices = _Indices(self)
        self.transport = _Transport(self)
        self.cat = _Cat(self)
        self.cluster = _Cluster(self)
        self._version: Optional[str] = None
        self._version_lock = threading.Lock()
        self._announced = False
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if self._api_key:
            headers["Authorization"] = f"ApiKey {self._api_key}"
        self._http = httpx.Client(base_url=self.url, timeout=timeout or _timeout_from_env(),
                                  verify=_verify_from_env() if verify is None else verify,
                                  auth=self._basic, headers=headers)

    # -- 构造 ---------------------------------------------------------------
    @classmethod
    def from_env(cls) -> "EsClient":
        return cls()

    # -- 基础请求 -----------------------------------------------------------
    def _send(self, method: str, path: str, body: Optional[Any] = None,
              params: Optional[Dict[str, Any]] = None, ignore: Tuple[int, ...] = (),
              content: Optional[str] = None, head_only: bool = False) -> Tuple[int, Any]:
        last: Optional[Exception] = None
        for attempt in range(self._retries + 1):
            try:
                kwargs: Dict[str, Any] = {}
                if params:
                    kwargs["params"] = params
                if content is not None:
                    kwargs["content"] = content
                    kwargs["headers"] = {"Content-Type": "application/x-ndjson"}
                elif body is not None:
                    kwargs["json"] = body
                resp = self._http.request(method, path, **kwargs)
                if resp.status_code in ignore:
                    return resp.status_code, {}
                if resp.status_code >= 400:
                    try:
                        payload = resp.json()
                    except Exception:  # noqa: BLE001
                        payload = resp.text[:500]
                    raise SearchError(
                        f"{method} {path} -> HTTP {resp.status_code}: {json.dumps(payload, ensure_ascii=False)[:400]}",
                        status=resp.status_code, body=payload)
                if head_only:
                    return resp.status_code, {}
                if not resp.content:
                    return resp.status_code, {}
                return resp.status_code, resp.json()
            except SearchError:
                raise
            except Exception as e:  # noqa: BLE001
                last = e
                if not _is_transient(e) or attempt >= self._retries:
                    raise SearchError(f"{method} {path} 请求失败: {e}") from e
                time.sleep(min(0.5 * (2 ** attempt), 3.0))
        raise SearchError(str(last))

    # -- 兼容旧接口 ---------------------------------------------------------
    def ping(self) -> bool:
        try:
            self._send("GET", "/", ignore=())
            return True
        except Exception:  # noqa: BLE001
            return False

    def info(self) -> Dict[str, Any]:
        return self._send("GET", "/")[1]

    def search(self, index: Any = "_all", body: Optional[Dict[str, Any]] = None, **params) -> Dict[str, Any]:
        clean = {k: v for k, v in params.items() if v is not None and k not in ("headers",)}
        return self._send("POST", f"/{_join(index)}/_search", body=body or {}, params=clean or None)[1]

    def count(self, index: Any = "_all", body: Optional[Dict[str, Any]] = None, **params) -> Dict[str, Any]:
        clean = {k: v for k, v in params.items() if v is not None}
        return self._send("POST", f"/{_join(index)}/_count", body=body or {}, params=clean or None)[1]

    def get(self, index: Any, id: str, **params) -> Dict[str, Any]:  # noqa: A002 - 兼容 SDK 形参名
        clean = {k: v for k, v in params.items() if v is not None}
        return self._send("GET", f"/{_join(index)}/_doc/{id}", params=clean or None)[1]

    def cluster_health(self, **params) -> Dict[str, Any]:
        clean = {k: v for k, v in params.items() if v is not None}
        return self._send("GET", "/_cluster/health", params=clean or None)[1]

    # -- 版本探测 -----------------------------------------------------------
    @property
    def version(self) -> str:
        """返回 `7` 或 `8`；探测失败时不阻断业务，按 7 处理并提示。"""
        if self._version:
            return self._version
        with self._version_lock:
            if self._version:
                return self._version
            forced = _first_env("SEARCH_VERSION")
            if forced:
                self._version = forced.split(".")[0]
            else:
                try:
                    info = self.info()
                    self._version = str((info.get("version") or {}).get("number", "unknown")).split(".")[0]
                except Exception as e:  # noqa: BLE001
                    # 探测失败不能假装是 7：认证错/未就绪时如实标 unknown，让日志一眼看出问题
                    self._version = "unknown"
                    log_es.warning(
                        f"Elasticsearch 版本探测失败：{type(e).__name__}: {str(e)[:160]}",
                        extra={"event": "es.version.probe_failed", "status": 503},
                    )
            if not self._announced:
                self._announced = True
                log_es.info(
                    f"已连接 Elasticsearch：版本 {self._version}，地址 {self.url}，"
                    f"认证 {'apikey' if self._api_key else ('basic' if self._basic else 'none')}",
                    extra={"event": "es.connect.ok", "status": 200,
                           "version": self._version, "endpoint": self.url},
                )
            return self._version


def _join(index: Any) -> str:
    if isinstance(index, (list, tuple, set)):
        return ",".join(str(i) for i in index)
    return str(index)


def bulk(client: EsClient, actions: Iterable[Dict[str, Any]], raise_on_error: bool = True,
         **kw) -> Tuple[int, List[Dict[str, Any]]]:
    """替代 es_gateway 的 helpers.bulk：只走 `_bulk`，不传 type（ES8 会拒绝）。"""
    actions = list(actions)
    if not actions:
        return 0, []
    lines: List[str] = []
    for a in actions:
        op = str(a.get("_op_type") or "").lower()
        meta = {k: a[k] for k in ("_index", "_id", "routing") if k in a}
        if op == "delete":
            lines.append(json.dumps({"delete": meta}, ensure_ascii=False))
        elif op == "update":
            lines.append(json.dumps({"update": meta}, ensure_ascii=False))
            payload: Dict[str, Any] = {}
            if "doc" in a:
                payload["doc"] = a["doc"]
            if "upsert" in a:
                payload["upsert"] = a["upsert"]
            if "script" in a:
                payload["script"] = a["script"]
            if "doc_as_upsert" in a:
                payload["doc_as_upsert"] = a["doc_as_upsert"]
            lines.append(json.dumps(payload, ensure_ascii=False))
        else:
            op_key = "create" if op == "create" else "index"
            lines.append(json.dumps({op_key: meta}, ensure_ascii=False))
            lines.append(json.dumps(a.get("_source") or {}, ensure_ascii=False))
    data = client._send("POST", "/_bulk", content="\n".join(lines) + "\n")[1]
    items = data.get("items") or []
    errors: List[Dict[str, Any]] = []
    for it in items:
        for _op, res in (it or {}).items():
            if int(res.get("status", 200)) >= 300:
                errors.append({"index": res.get("_index"), "id": res.get("_id"),
                               "status": res.get("status"),
                               "error": (res.get("error") or {}).get("reason") if isinstance(res.get("error"), dict) else res.get("error")})
    if errors and raise_on_error:
        raise SearchError(f"bulk 部分失败 {len(errors)}/{len(items)}: {errors[0]}",
                          status=errors[0].get("status"), body=errors[:5])
    return len(items) - len(errors), errors
