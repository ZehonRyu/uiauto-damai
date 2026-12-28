"""把本地 Frida 签名桥接入 api_agent 的 signer 插件。

策略 JSON 里写：
    "signer": "signers.bridge:sign"

可选字段（不填则从请求本身推断）：
    "sign_api": "mtop.trade.order.create",
    "sign_version": "1.0",
    "sign_appkey": "...",
    "sign_authcode": "..."

签名桥地址默认 http://127.0.0.1:8777/sign，可用环境变量 SIGN_BRIDGE_URL 覆盖。
"""

from __future__ import annotations

import json
import os
from typing import Any
from urllib.parse import parse_qs

import httpx

DEFAULT_URL = "http://127.0.0.1:8777/sign"


def _first(value: Any) -> Any:
    if isinstance(value, list):
        return value[0] if value else None
    return value


def _extract(meta: dict[str, Any]) -> tuple[str, str, str, str | None, str | None]:
    strategy = meta.get("strategy") or {}
    query = meta.get("query") or {}
    body = meta.get("body")
    path = str(meta.get("path") or "")

    api = strategy.get("sign_api") or _first(query.get("api"))
    version = strategy.get("sign_version") or _first(query.get("v")) or "1.0"
    data = _first(query.get("data"))

    if not api and path.startswith("/h5/"):
        parts = [part for part in path.split("/") if part]
        if len(parts) >= 3 and parts[0] == "h5":
            api = parts[1]
            version = parts[2]

    if body:
        try:
            payload = json.loads(body)
        except (ValueError, json.JSONDecodeError):
            payload = None
        if isinstance(payload, dict):
            api = api or payload.get("api")
            version = payload.get("v") or version
            data = data if data is not None else payload.get("data")
        if data is None:
            form = parse_qs(body)
            api = api or _first(form.get("api"))
            version = _first(form.get("v")) or version
            data = _first(form.get("data"))

    if isinstance(data, (dict, list)):
        data = json.dumps(data, ensure_ascii=False, separators=(",", ":"))

    if not api:
        raise RuntimeError(
            "signers.bridge 无法从请求中推断 mtop api，请在策略里设置 sign_api"
        )
    return (
        str(api),
        str(version),
        str(data or ""),
        strategy.get("sign_appkey") or os.environ.get("DAMAI_APPKEY"),
        strategy.get("sign_authcode") or os.environ.get("DAMAI_AUTHCODE"),
    )


def sign(meta: dict[str, Any]) -> dict[str, str]:
    api, version, data, app_key, auth_code = _extract(meta)
    url = os.environ.get("SIGN_BRIDGE_URL", DEFAULT_URL)
    try:
        response = httpx.post(
            url,
            json={
                "api": api,
                "v": version,
                "data": data,
                "appKey": app_key,
                "authCode": auth_code,
            },
            timeout=httpx.Timeout(3.0),
            trust_env=False,
        )
    except httpx.HTTPError as exc:
        raise RuntimeError(
            f"签名桥不可用（{url}）：{exc}。请先运行 scripts/frida_bridge.py --serve"
        ) from exc
    if response.status_code != 200:
        raise RuntimeError(f"签名桥返回 HTTP {response.status_code}: {response.text[:300]}")
    payload = response.json()
    if not payload.get("ok"):
        raise RuntimeError(f"签名失败：{payload.get('error')}")
    headers = payload.get("headers") or {}
    if not isinstance(headers, dict) or not headers:
        raise RuntimeError(f"签名桥没有返回 headers：{payload}")
    return {str(key): str(value) for key, value in headers.items()}
