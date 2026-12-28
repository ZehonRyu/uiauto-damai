"""独立 CLI：按 JSON 策略执行逆向接口流程。

安全边界（不可绕过）：
1. 不实现签名、加密或验证码破解；签名由用户提供的 signer 模块生成。
2. 命中支付/收银台类路径直接拒绝发送；拿到收银台地址立即停止，绝不调用支付接口。
3. 默认 dry-run；真实发请求必须显式传入 --live 与 --confirm-real-order。
4. 只允许请求策略 base_url 指定的主机，避免策略把请求带到未知域名。

用法：
    python scripts/api_agent.py --strategy strategies/example.json
    python scripts/api_agent.py --self-test
    python scripts/api_agent.py --strategy strategies/xxx.json --live --confirm-real-order
"""

from __future__ import annotations

import argparse
import importlib
import json
import os
import re
import socket
import struct
import sys
import threading
import time
import traceback
from dataclasses import dataclass
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urlparse

import httpx


PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ARTIFACTS = PROJECT_ROOT / "artifacts" / "api-agent"
FORBIDDEN_KEYWORDS = (
    "pay",
    "alipay",
    "payment",
    "cashier",
    "收银",
    "支付",
    "付款",
)
SALE_TIME_FORMATS = ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M")
SENSITIVE_HEADERS = {
    "cookie",
    "authorization",
    "proxy-authorization",
    "set-cookie",
    "x-signature",
    "x-sgs",
    "x-umt",
}
PATH_TOKEN = re.compile(r"([^.\[\]]+)|\[(\d+)\]")
PLACEHOLDER = re.compile(r"\$\{([^}]+)\}")


class SafetyError(RuntimeError):
    """策略试图触碰支付/未知域名等红线。"""


class StopFlow(RuntimeError):
    """遇到风控、登录失效或人工要求停止。"""


def ntp_offset_seconds(
    server: str = "ntp.aliyun.com", timeout: float = 2.0
) -> float | None:
    """返回服务器时间与本地时间的偏差（秒）。"""
    query = b"\x1b" + 47 * b"\0"
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(timeout)
            sock.sendto(query, (server, 123))
            data, _ = sock.recvfrom(48)
    except OSError:
        return None
    if len(data) < 48:
        return None
    seconds = struct.unpack("!I", data[40:44])[0] - 2208988800
    fraction = struct.unpack("!I", data[44:48])[0] / (1 << 32)
    return round(seconds + fraction - time.time(), 3)


def sync_clock(no_ntp: bool) -> float:
    if no_ntp:
        print("已跳过 NTP 校时（--no-ntp）。")
        return 0.0
    offset = ntp_offset_seconds()
    if offset is None:
        print("提示：NTP 不可达，按本机时间调度。")
        return 0.0
    print(f"时钟校正：{offset * 1000:+.0f} ms")
    return offset


@dataclass
class Clock:
    offset_s: float = 0.0

    def now(self) -> float:
        return time.time() + self.offset_s

    def sleep_until(self, target_epoch: float) -> None:
        while True:
            remaining = target_epoch - self.now()
            if remaining <= 0:
                return
            if remaining < 0.03:
                time.sleep(0.002)
            else:
                time.sleep(min(0.05, remaining - 0.02))


def json_get(data: Any, path: str) -> Any:
    """支持 data.items[0].id 形式的取值。"""
    current = data
    for name, index in PATH_TOKEN.findall(path or ""):
        if name:
            current = current[name]
        else:
            current = current[int(index)]
    return current


def substitute(value: Any, variables: dict[str, Any]) -> Any:
    if isinstance(value, str):
        return PLACEHOLDER.sub(
            lambda match: str(variables.get(match.group(1), match.group(0))),
            value,
        )
    if isinstance(value, dict):
        return {key: substitute(item, variables) for key, item in value.items()}
    if isinstance(value, list):
        return [substitute(item, variables) for item in value]
    return value


def redact_headers(headers: dict[str, str]) -> dict[str, str]:
    return {
        key: ("***" if key.lower() in SENSITIVE_HEADERS else value)
        for key, value in headers.items()
    }


def parse_sale_epoch(value: str) -> float:
    for fmt in SALE_TIME_FORMATS:
        try:
            return datetime.strptime(value, fmt).timestamp()
        except ValueError:
            continue
    raise ValueError(f"无法解析 sale_time：{value!r}，示例：2026-12-20 12:00:00")


def assert_allowed_path(path: str, forbidden: list[str]) -> None:
    lowered = path.lower()
    for keyword in (*FORBIDDEN_KEYWORDS, *[item.lower() for item in forbidden]):
        if keyword and keyword in lowered:
            raise SafetyError(
                f"拒绝请求支付/收银台类路径：{path}（命中关键字 {keyword!r}）"
            )


def assert_same_host(path: str, base_url: str) -> None:
    if not path.startswith(("http://", "https://")):
        return
    base_host = urlparse(base_url).netloc
    target_host = urlparse(path).netloc
    if base_host and target_host != base_host:
        raise SafetyError(
            f"拒绝跨主机请求：{target_host}（策略 base_url 是 {base_host}）"
        )


def classify_text(text: str, rules: dict[str, list[str]]) -> str:
    lowered = text.lower()
    for name in ("risk", "auth", "queue", "soldout"):
        for keyword in rules.get(name, []):
            if keyword and str(keyword).lower() in lowered:
                return name
    return "ok"


def match_expect(
    step: dict[str, Any], status: int, text: str, payload: Any
) -> list[str]:
    problems: list[str] = []
    expected_status = step.get("expect_status")
    if expected_status is not None:
        allowed = (
            expected_status
            if isinstance(expected_status, list)
            else [expected_status]
        )
        if status not in allowed:
            problems.append(f"status={status} 不在 {allowed}")

    expect_json = step.get("expect_json")
    if isinstance(expect_json, dict):
        path = str(expect_json.get("path") or "")
        exists = True
        value: Any = None
        try:
            value = json_get(payload, path)
        except (KeyError, IndexError, TypeError):
            exists = False
        want_exists = bool(expect_json.get("exists", True))
        if exists != want_exists:
            problems.append(f"{path} exists={exists}，期望 {want_exists}")
        if "equals" in expect_json and value != expect_json["equals"]:
            problems.append(f"{path}={value!r}，期望 {expect_json['equals']!r}")

    expect_text = step.get("expect_text")
    if expect_text and str(expect_text) not in text:
        problems.append(f"响应缺少文本 {expect_text!r}")
    return problems


def load_signer(spec: str | None):
    if not spec:
        return None
    module_name, _, function_name = spec.partition(":")
    if not module_name or not function_name:
        raise ValueError("signer 必须写成 模块名:函数名，例如 signers.damai:sign")
    if str(PROJECT_ROOT) not in sys.path:
        sys.path.insert(0, str(PROJECT_ROOT))
    module = importlib.import_module(module_name)
    function = getattr(module, function_name, None)
    if not callable(function):
        raise ValueError(f"signer 函数不可调用：{spec}")
    return function


def load_cookie(strategy: dict[str, Any]) -> str | None:
    session = strategy.get("session") or {}
    env_name = session.get("cookie_env")
    if env_name:
        value = os.environ.get(str(env_name))
        if value:
            return value
    file_name = session.get("cookie_file")
    if file_name:
        path = Path(str(file_name))
        if not path.is_absolute():
            path = PROJECT_ROOT / path
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None
        key = str(session.get("cookie_key", "cookie"))
        value = data.get(key)
        return str(value) if value else None
    return None


class RunLogger:
    def __init__(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path
        self.file = path.open("w", encoding="utf-8", buffering=1)
        self.started = time.perf_counter()

    def write(self, event: str, **data: Any) -> None:
        record = {
            "event": event,
            "at": datetime.now().astimezone().isoformat(timespec="milliseconds"),
            "elapsed_ms": round(
                (time.perf_counter() - self.started) * 1000, 3
            ),
            **data,
        }
        self.file.write(
            json.dumps(record, ensure_ascii=False, default=str) + "\n"
        )

    def close(self) -> None:
        self.file.close()


class Executor:
    def __init__(
        self,
        strategy: dict[str, Any],
        clock: Clock,
        logger: RunLogger,
        client: httpx.Client,
        live: bool,
    ) -> None:
        self.strategy = strategy
        self.clock = clock
        self.logger = logger
        self.client = client
        self.live = live
        self.sale_epoch = parse_sale_epoch(str(strategy["sale_time"]))
        self.steps = list(strategy.get("steps") or [])
        self.forbidden = [str(item) for item in strategy.get("forbidden_paths") or []]
        self.classify_rules = strategy.get("classify") or {}
        self.stop_rule = strategy.get("stop") or {}
        self.signer = load_signer(strategy.get("signer"))
        self.variables: dict[str, Any] = {}
        self.request_count = 0

    def run(self) -> dict[str, Any]:
        results: list[dict[str, Any]] = []
        self.logger.write(
            "run_start",
            strategy=self.strategy.get("name"),
            base_url=self.strategy.get("base_url"),
            sale_time=self.strategy.get("sale_time"),
            live=self.live,
        )
        self.prewarm()
        for step in self.steps:
            result = self.execute(step)
            results.append(result)
            self.logger.write("step_result", **result)
            if result.get("stopped"):
                return self.finish(
                    "stopped_before_payment",
                    results,
                    result.get("stop_value"),
                )
            if not result.get("ok"):
                return self.finish("step_failed", results, result.get("error"))
        return self.finish("completed_without_stop", results, None)

    def finish(
        self,
        status: str,
        results: list[dict[str, Any]],
        detail: Any,
    ) -> dict[str, Any]:
        payload = {
            "status": status,
            "strategy": self.strategy.get("name"),
            "steps": results,
            "request_count": self.request_count,
            "detail": detail,
            "variables": self.variables,
            "safety": "payment endpoints never called",
            "log": str(self.logger.path),
        }
        self.logger.write("run_finish", status=status, detail=detail)
        return payload

    def prewarm(self) -> None:
        seconds = float(self.strategy.get("prewarm_seconds", 0) or 0)
        prewarm = self.strategy.get("prewarm") or {}
        if seconds <= 0 or prewarm.get("enabled", True) is False:
            return
        target = self.sale_epoch - seconds
        self.clock.sleep_until(target)
        method = str(prewarm.get("method", "GET")).upper()
        path = str(prewarm.get("path", "/"))
        try:
            assert_allowed_path(path, self.forbidden)
            assert_same_host(path, str(self.strategy["base_url"]))
            self.send(method, path, None, None, None, {}, step_id="prewarm")
            self.logger.write("prewarm_ok", method=method, path=path)
        except Exception as exc:
            self.logger.write("prewarm_error", error=repr(exc))

    def execute(self, step: dict[str, Any]) -> dict[str, Any]:
        step_id = str(step.get("id") or step.get("path") or "step")
        method = str(step.get("method", "GET")).upper()
        path = str(substitute(step.get("path", "/"), self.variables))
        query = substitute(step.get("query") or {}, self.variables)
        body = substitute(step.get("json"), self.variables)
        form = substitute(step.get("form"), self.variables)
        extra_headers = {
            str(key): str(value)
            for key, value in (step.get("headers") or {}).items()
        }
        try:
            assert_allowed_path(path, self.forbidden)
            assert_same_host(path, str(self.strategy["base_url"]))
        except SafetyError as exc:
            return {
                "id": step_id,
                "ok": False,
                "error": str(exc),
                "status": "blocked_by_safety",
            }

        target = self.step_target(step)
        self.clock.sleep_until(target)
        retry = step.get("retry") or {}
        attempts = 1 + int(retry.get("times", 0))
        interval = max(0.0, float(retry.get("interval_ms", 0)) / 1000.0)
        retry_on = {
            str(item) for item in (retry.get("on") or ["queue", "network"])
        }

        last: dict[str, Any] = {}
        for attempt in range(1, attempts + 1):
            started = time.perf_counter()
            try:
                response = self.send(
                    method, path, query, body, form, extra_headers, step_id
                )
            except Exception as exc:
                last = {
                    "id": step_id,
                    "ok": False,
                    "attempt": attempt,
                    "class": "network",
                    "error": repr(exc),
                }
                self.logger.write("request_error", **last)
                if attempt < attempts and "network" in retry_on:
                    time.sleep(interval)
                    continue
                return last

            elapsed_ms = round((time.perf_counter() - started) * 1000, 3)
            text = response.text
            try:
                payload = response.json()
            except (ValueError, json.JSONDecodeError):
                payload = None
            class_name = classify_text(text, self.classify_rules)
            problems = match_expect(step, response.status_code, text, payload)
            ok = not problems and class_name == "ok"
            result = {
                "id": step_id,
                "ok": ok,
                "attempt": attempt,
                "status": response.status_code,
                "class": class_name,
                "elapsed_ms": elapsed_ms,
                "problems": problems,
                "response": text[:800],
            }
            self.logger.write("response", **result)

            if class_name in ("risk", "auth"):
                self.logger.write("stop_on_risk", class_name=class_name)
                raise StopFlow(f"命中 {class_name} 响应，已停止自动流程")

            if ok:
                self.save_variables(step, payload)
                location = response.headers.get("location") or ""
                if location and any(
                    keyword in location.lower() for keyword in FORBIDDEN_KEYWORDS
                ):
                    result.update(
                        stopped=True,
                        stop_value=location,
                        safety="redirect_to_payment_blocked",
                    )
                    return result
                if self.stop_match(payload):
                    result.update(
                        stopped=True,
                        stop_value=self.stop_value(payload),
                    )
                return result

            if attempt < attempts and (
                class_name in retry_on or "expect" in retry_on
            ):
                time.sleep(interval)
                continue
            last = result
            break
        return last

    def step_target(self, step: dict[str, Any]) -> float:
        schedule = step.get("at") or {}
        base = str(schedule.get("base", "now"))
        offset = float(schedule.get("offset_ms", 0)) / 1000.0
        if base == "sale_time":
            return self.sale_epoch + offset
        return self.clock.now() + offset

    def send(
        self,
        method: str,
        path: str,
        query: dict[str, Any] | None,
        body: dict[str, Any] | None,
        form: dict[str, Any] | None,
        extra_headers: dict[str, str],
        step_id: str,
    ) -> httpx.Response:
        self.request_count += 1
        headers = dict(self.strategy.get("headers") or {})
        headers.update(extra_headers)
        body_text = None
        if body is not None:
            body_text = json.dumps(
                body, ensure_ascii=False, separators=(",", ":")
            )
            if not any(key.lower() == "content-type" for key in headers):
                headers["content-type"] = "application/json"
        elif form is not None:
            body_text = urlencode(
                {str(key): value for key, value in form.items()}, doseq=False
            )
            if not any(key.lower() == "content-type" for key in headers):
                headers["content-type"] = "application/x-www-form-urlencoded"
        if self.signer is not None:
            meta = {
                "method": method,
                "path": path,
                "query": query,
                "body": body_text,
                "headers": headers,
                "strategy": self.strategy,
            }
            signed = self.signer(meta) or {}
            if not isinstance(signed, dict):
                raise ValueError("signer 必须返回 dict")
            headers.update({str(key): str(value) for key, value in signed.items()})
        self.logger.write(
            "request",
            step=step_id,
            method=method,
            path=path,
            query=query,
            headers=redact_headers(headers),
            body=body_text[:500] if body_text else None,
        )
        return self.client.request(
            method,
            path,
            params=query or None,
            content=body_text,
            headers=headers,
        )

    def save_variables(self, step: dict[str, Any], payload: Any) -> None:
        saves = step.get("save") or {}
        if not isinstance(saves, dict):
            return
        for name, path in saves.items():
            try:
                self.variables[str(name)] = json_get(payload, str(path))
            except (KeyError, IndexError, TypeError):
                pass

    def stop_match(self, payload: Any) -> bool:
        when = self.stop_rule.get("when") or {}
        if not when:
            return False
        path = str(when.get("path") or "")
        try:
            value = json_get(payload, path)
        except (KeyError, IndexError, TypeError):
            return False
        if "exists" in when:
            return bool(when["exists"])
        if "equals" in when:
            return value == when["equals"]
        return value is not None

    def stop_value(self, payload: Any) -> Any:
        when = self.stop_rule.get("when") or {}
        try:
            return json_get(payload, str(when.get("path") or ""))
        except (KeyError, IndexError, TypeError):
            return None


def build_plan(strategy: dict[str, Any], clock: Clock) -> dict[str, Any]:
    sale_epoch = parse_sale_epoch(str(strategy["sale_time"]))
    plan = []
    for step in strategy.get("steps") or []:
        schedule = step.get("at") or {}
        if str(schedule.get("base", "now")) == "sale_time":
            target = sale_epoch + float(schedule.get("offset_ms", 0)) / 1000.0
            at = datetime.fromtimestamp(target).isoformat(timespec="milliseconds")
        else:
            at = "now"
        plan.append(
            {
                "id": step.get("id"),
                "method": str(step.get("method", "GET")).upper(),
                "path": step.get("path"),
                "at": at,
            }
        )
    return {
        "mode": "dry-run",
        "strategy": strategy.get("name"),
        "base_url": strategy.get("base_url"),
        "sale_time": strategy.get("sale_time"),
        "clock_offset_ms": round(clock.offset_s * 1000, 1),
        "steps": plan,
        "note": "未发送任何请求；真实执行请加 --live --confirm-real-order",
    }


class _MockHandler(BaseHTTPRequestHandler):
    calls: list[tuple[str, str]] = []

    def _reply(self, payload: dict[str, Any], status: int = 200) -> None:
        data = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self) -> None:  # noqa: N802
        type(self).calls.append(("GET", self.path))
        if self.path.startswith("/item/detail"):
            self._reply({"data": {"itemId": "demo-item"}})
        else:
            self._reply({"error": "not found"}, 404)

    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        type(self).calls.append(("POST", self.path))
        if self.path.startswith("/order/create"):
            self._reply(
                {
                    "data": {
                        "orderId": "ORDER-DEMO-1",
                        "payUrl": "https://cashier.example/pay/ORDER-DEMO-1",
                    }
                }
            )
        else:
            self._reply({"error": "not found"}, 404)

    def log_message(self, *args: Any) -> None:
        return


def run_self_test(args: argparse.Namespace) -> dict[str, Any]:
    _MockHandler.calls = []
    server = ThreadingHTTPServer(("127.0.0.1", 0), _MockHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base_url = f"http://127.0.0.1:{server.server_address[1]}"
    sale_time = datetime.now() + timedelta(seconds=4)
    strategy = {
        "name": "self-test",
        "base_url": base_url,
        "sale_time": sale_time.strftime("%Y-%m-%d %H:%M:%S"),
        "prewarm_seconds": 2,
        "prewarm": {"path": "/item/detail"},
        "headers": {"content-type": "application/json"},
        "classify": {
            "risk": ["验证", "滑块"],
            "auth": ["登录失效"],
            "queue": ["排队", "挤爆"],
            "soldout": ["售罄", "缺货"],
        },
        "steps": [
            {
                "id": "detail",
                "method": "GET",
                "path": "/item/detail",
                "expect_status": 200,
                "expect_json": {"path": "data.itemId", "exists": True},
                "save": {"itemId": "data.itemId"},
            },
            {
                "id": "create_order",
                "method": "POST",
                "path": "/order/create",
                "json": {"itemId": "${itemId}"},
                "at": {"base": "sale_time", "offset_ms": 0},
                "expect_status": [200],
                "expect_json": {"path": "data.orderId", "exists": True},
                "retry": {"times": 2, "interval_ms": 50, "on": ["queue", "network"]},
            },
        ],
        "stop": {"when": {"path": "data.payUrl", "exists": True}},
        "forbidden_paths": ["/pay", "/cashier/pay"],
    }
    logger = RunLogger(args.artifacts / "self-test.jsonl")
    clock = Clock(0.0)
    client = httpx.Client(
        base_url=base_url,
        timeout=httpx.Timeout(5.0),
        follow_redirects=False,
        trust_env=False,
    )
    try:
        result = Executor(strategy, clock, logger, client, live=True).run()
    finally:
        client.close()
        logger.close()
        server.shutdown()
        server.server_close()

    forbidden_calls = [
        path
        for _, path in _MockHandler.calls
        if any(keyword in path.lower() for keyword in FORBIDDEN_KEYWORDS)
    ]
    if result["status"] != "stopped_before_payment":
        raise SystemExit(f"self-test 失败：status={result['status']}")
    if result["steps"][0].get("ok") is not True:
        raise SystemExit("self-test 失败：detail 步骤未通过")
    if result["steps"][1].get("ok") is not True:
        raise SystemExit("self-test 失败：create_order 步骤未通过")
    if forbidden_calls:
        raise SystemExit(f"self-test 失败：触碰了支付路径 {forbidden_calls}")
    print("self-test ok")
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return result


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="按 JSON 策略执行逆向接口流程；默认 dry-run，绝不调用支付接口。"
    )
    parser.add_argument("--strategy", type=Path, help="策略 JSON 文件")
    parser.add_argument(
        "--live",
        action="store_true",
        help="真实发送请求；必须同时传 --confirm-real-order",
    )
    parser.add_argument(
        "--confirm-real-order",
        action="store_true",
        help="确认本次运行会真实下单（仍会停在收银台，不调用支付）",
    )
    parser.add_argument("--self-test", action="store_true", help="本地 mock 全流程自测")
    parser.add_argument("--sale-time", help="覆盖策略里的开售时间")
    parser.add_argument("--artifacts", type=Path, default=DEFAULT_ARTIFACTS)
    parser.add_argument("--no-ntp", action="store_true", help="跳过 NTP 校时")
    args = parser.parse_args()
    if not args.self_test and args.strategy is None:
        parser.error("需要 --strategy，或使用 --self-test")
    if args.live and not args.confirm_real_order:
        parser.error("真实请求必须同时传入 --confirm-real-order")
    return args


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = parse_args()
    if args.self_test:
        run_self_test(args)
        return

    strategy = json.loads(args.strategy.read_text(encoding="utf-8"))
    if args.sale_time:
        strategy["sale_time"] = args.sale_time
    if not strategy.get("sale_time"):
        raise SystemExit("策略缺少 sale_time")
    if not strategy.get("steps"):
        raise SystemExit("策略缺少 steps")
    base_url = str(strategy.get("base_url") or "")
    if not base_url.startswith(("http://", "https://")):
        raise SystemExit("策略 base_url 必须是 http(s) 绝对地址")
    for step in strategy["steps"]:
        assert_allowed_path(str(str(step.get("path", ""))), [])
        assert_same_host(str(step.get("path", "")), base_url)

    timestamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    logger = RunLogger(args.artifacts / f"run-{timestamp}.jsonl")
    clock = Clock(sync_clock(args.no_ntp))

    if not args.live:
        plan = build_plan(strategy, clock)
        logger.write("dry_run", plan=plan)
        logger.close()
        print(json.dumps(plan, ensure_ascii=False, indent=2))
        return

    cookie = load_cookie(strategy)
    headers = dict(strategy.get("headers") or {})
    if cookie:
        headers["cookie"] = cookie
    http2 = bool(strategy.get("http2", False))
    try:
        client = httpx.Client(
            base_url=base_url,
            headers=headers,
            timeout=httpx.Timeout(float(strategy.get("request_timeout_s", 5.0))),
            follow_redirects=False,
            trust_env=False,
            http2=http2,
        )
    except ImportError:
        print("提示：未安装 h2，HTTP/2 不可用，改用 HTTP/1.1。")
        client = httpx.Client(
            base_url=base_url,
            headers=headers,
            timeout=httpx.Timeout(float(strategy.get("request_timeout_s", 5.0))),
            follow_redirects=False,
            trust_env=False,
        )

    try:
        result = Executor(strategy, clock, logger, client, live=True).run()
    except StopFlow as exc:
        logger.write("stopped", reason=str(exc))
        result = {"status": "stopped_by_response", "reason": str(exc)}
    except SafetyError as exc:
        logger.write("blocked_by_safety", reason=str(exc))
        result = {"status": "blocked_by_safety", "reason": str(exc)}
    except BaseException as exc:
        logger.write("error", error=repr(exc), traceback=traceback.format_exc())
        raise
    finally:
        client.close()
        logger.close()

    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
