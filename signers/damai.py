"""签名插件契约（用户自行填写逆向结果，执行器不实现任何签名算法）。

在策略 JSON 里写：
    "signer": "signers.damai:sign"

执行器每次发请求前会调用：
    sign(meta) -> dict

meta 结构：
    {
      "method": "GET"/"POST",
      "path": "/api/order/create",       # 可能已替换 ${变量}
      "query": {"itemId": "..."} | None,
      "body": "{\"itemId\":\"...\"}" | None,
      "headers": {...},                  # 当前将发送的 headers（含 cookie）
      "strategy": {...}                  # 整个策略 dict，可读自定义配置
    }

返回值：需要合并进请求 headers 的 dict，例如
    {"x-sgext": "...", "x-sign": "...", "x-umt": "..."}

未实现时保持抛 NotImplementedError，避免误发未签名请求。
"""

from __future__ import annotations

from typing import Any


def sign(meta: dict[str, Any]) -> dict[str, str]:
    raise NotImplementedError(
        "请在此实现你的签名逻辑：输入 meta，返回要附加的 headers dict。"
    )
