"""Frida 桥：把大麦 App 自己的签名能力暴露成本地 HTTP 服务。

前置条件（详见 PHONE_DEBUG.md / 聊天里的步骤）：
1. 一台已 root（Magisk）的 arm64 安卓手机，装好大麦并登录；
2. 手机开启 USB 调试或无线调试，电脑能 adb 连接；
3. 手机上的 frida-server 版本与本机 `pip show frida` 完全一致；
4. 大麦 App 停留在详情页/订单确认页，保持前台。

常用命令：
    # 检查环境 / 推送并启动 frida-server（需要 root）
    python scripts/frida_bridge.py --device <手机IP>:<adb端口> --push-server <frida-server 文件路径>

    # 侦察：在手机上手动进入订单确认页，收集 API 名和签名调用
    python scripts/frida_bridge.py --device <手机IP>:<adb端口> --probe

    # 启动签名服务（默认 127.0.0.1:8777）
    python scripts/frida_bridge.py --device <手机IP>:<adb端口> --serve

    # 导出登录 cookie（写入 artifacts/api-agent/cookies-*.json）
    python scripts/frida_bridge.py --device <手机IP>:<adb端口> --dump-cookies

之后在策略 JSON 里写 "signer": "signers.bridge:sign"，执行：
    python scripts/api_agent.py --strategy strategies/local-xxx.json --live --confirm-real-order
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import threading
import time
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

PROJECT_ROOT = Path(__file__).resolve().parent.parent
FRIDA_DIR = PROJECT_ROOT / "scripts" / "frida"
ARTIFACTS = PROJECT_ROOT / "artifacts" / "api-agent"
ADB = PROJECT_ROOT / "platform-tools-latest-windows" / "platform-tools" / "adb.exe"
PACKAGE = "cn.damai"
REMOTE_PORT = 27042


def log(message: str) -> None:
    print(message, flush=True)


def adb(serial: str | None, *args: str, timeout: float = 30.0) -> subprocess.CompletedProcess:
    command = [str(ADB)]
    if serial:
        command.extend(["-s", serial])
    command.extend(args)
    return subprocess.run(
        command,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )


def first_device() -> str:
    result = adb(None, "devices")
    for line in result.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1] == "device":
            return parts[0]
    raise SystemExit("没有找到已授权的 adb 设备，请先连接手机并允许调试。")


def ensure_forward(serial: str) -> None:
    result = adb(serial, "forward", f"tcp:{REMOTE_PORT}", f"tcp:{REMOTE_PORT}")
    if result.returncode != 0:
        raise SystemExit(f"adb forward 失败：{result.stderr.strip()}")


def is_root(serial: str) -> bool:
    result = adb(serial, "shell", "id")
    if result.returncode == 0 and "uid=0" in result.stdout:
        return True
    result = adb(serial, "shell", "su -c id")
    return result.returncode == 0 and "uid=0" in result.stdout


def start_frida_server(serial: str, binary: str | None) -> None:
    if binary:
        source = Path(binary)
        if not source.exists():
            raise SystemExit(f"找不到 frida-server 文件：{source}")
        log(f"推送 {source.name} 到 /data/local/tmp/frida-server ...")
        push = adb(serial, "push", str(source), "/data/local/tmp/frida-server", timeout=180)
        if push.returncode != 0:
            raise SystemExit(f"推送失败：{push.stderr.strip()}")
        adb(serial, "shell", "chmod 755 /data/local/tmp/frida-server")

    if not is_root(serial):
        raise SystemExit(
            "手机没有 root：frida-server 无法注入其他 App。\n"
            "请换一台可 root 的手机（Magisk），或用 `adb root` 可用的 userdebug 设备。"
        )

    check = adb(serial, "shell", "su -c 'pidof frida-server'")
    if check.stdout.strip():
        log("frida-server 已在运行，先停止旧的 ...")
        adb(serial, "shell", "su -c 'killall frida-server'")
        time.sleep(0.5)

    log("以 root 启动 frida-server ...")
    adb(
        serial,
        "shell",
        "su -c 'nohup /data/local/tmp/frida-server -D >/dev/null 2>&1 &'",
    )
    time.sleep(1.5)
    ensure_forward(serial)
    log(f"frida-server 已启动，adb forward tcp:{REMOTE_PORT} 就绪。")


def load_frida():
    try:
        import frida  # noqa: PLC0415
    except ImportError:
        raise SystemExit(
            "未安装 frida。请先执行：\n"
            ".\\\\.venv-phone\\\\Scripts\\\\python.exe -m pip install frida==16.7.19"
        )
    return frida


def connect_device(frida, serial: str):
    ensure_forward(serial)
    device = frida.get_device_manager().add_remote_device(f"127.0.0.1:{REMOTE_PORT}")
    try:
        device.enumerate_processes()
    except Exception as exc:
        raise SystemExit(
            f"连接 frida-server 失败：{exc}\n"
            "请确认 frida-server 正在运行，且版本与 pip 里的 frida 完全一致。"
        )
    return device


def attach(device, package: str, spawn: bool):
    try:
        return device.attach(package)
    except Exception as exc:
        if not spawn:
            raise SystemExit(
                f"附加到 {package} 失败：{exc}\n"
                "请先手动打开大麦 App 并保持前台，或加 --spawn 让脚本启动它。"
            )
        log(f"{package} 未运行，尝试启动 ...")
        pid = device.spawn([package])
        session = device.attach(pid)
        device.resume(pid)
        return session


class Recorder:
    def __init__(self) -> None:
        ARTIFACTS.mkdir(parents=True, exist_ok=True)
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        self.path = ARTIFACTS / f"frida-{stamp}.jsonl"
        self.file = self.path.open("w", encoding="utf-8", buffering=1)

    def write(self, payload: dict[str, Any]) -> None:
        record = {"at": datetime.now().isoformat(timespec="milliseconds"), **payload}
        self.file.write(json.dumps(record, ensure_ascii=False, default=str) + "\n")

    def close(self) -> None:
        self.file.close()


def make_message_handler(recorder: Recorder, verbose: bool):
    def handle(message: dict[str, Any], data: Any) -> None:
        if message.get("type") == "error":
            log(f"[frida error] {message.get('description')}")
            recorder.write({"type": "error", **message})
            return
        payload = message.get("payload") or {}
        recorder.write(payload)
        if not verbose:
            return
        kind = payload.get("type")
        if kind == "call":
            args = payload.get("args") or []
            text = ", ".join(str(item) for item in args)
            log(f"[{payload.get('tag')}] {payload.get('cls')}.{payload.get('method')}({text[:240]})")
        elif kind in ("captured_sign", "signed", "hooked", "ready", "hook_error", "error"):
            log(json.dumps(payload, ensure_ascii=False)[:400])

    return handle


def run_probe(args, frida, device) -> None:
    recorder = Recorder()
    session = attach(device, args.app, args.spawn)
    source = (FRIDA_DIR / "discover.js").read_text(encoding="utf-8")
    script = session.create_script(source)
    script.on("message", make_message_handler(recorder, verbose=True))
    script.load()
    result = script.exports_sync.hook()
    log(f"已挂载 {result} 个 hook；现在请在手机上进入订单确认页。")
    log(f"日志：{recorder.path}  （Ctrl+C 结束）")
    try:
        while True:
            time.sleep(0.5)
    except KeyboardInterrupt:
        log("结束侦察。")
    finally:
        recorder.close()
        session.detach()


def run_dump_cookies(args, frida, device) -> None:
    recorder = Recorder()
    session = attach(device, args.app, args.spawn)
    source = (FRIDA_DIR / "sign_oracle.js").read_text(encoding="utf-8")
    script = session.create_script(source)
    script.on("message", make_message_handler(recorder, verbose=False))
    script.load()
    script.exports_sync.init({})
    payload = {
        "cookies": script.exports_sync.cookies(),
        "prefs": script.exports_sync.prefs(),
    }
    output = ARTIFACTS / f"cookies-{datetime.now().strftime('%Y%m%d-%H%M%S')}.json"
    output.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    log(f"已写出：{output}")
    recorder.close()
    session.detach()


class Bridge:
    def __init__(self, script, session, recorder: Recorder) -> None:
        self.script = script
        self.session = session
        self.recorder = recorder
        self.lock = threading.Lock()

    def sign(
        self,
        api: str,
        version: str,
        data: str,
        app_key: str | None,
        auth_code: str | None,
    ) -> dict[str, Any]:
        with self.lock:
            result = self.script.exports_sync.sign(
                api, version, data, app_key or None, auth_code or None
            )
        self.recorder.write({"type": "http_sign", "api": api, "result": result})
        return result

    def state(self) -> dict[str, Any]:
        with self.lock:
            return self.script.exports_sync.state()

    def cookies(self) -> dict[str, Any]:
        with self.lock:
            cookies = self.script.exports_sync.cookies()
            prefs = self.script.exports_sync.prefs()
        return {"cookies": cookies, "prefs": prefs}


def make_handler(bridge: Bridge):
    class Handler(BaseHTTPRequestHandler):
        def _reply(self, payload: Any, status: int = 200) -> None:
            body = json.dumps(payload, ensure_ascii=False, default=str).encode("utf-8")
            self.send_response(status)
            self.send_header("content-type", "application/json; charset=utf-8")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:  # noqa: N802
            if self.path.startswith("/health"):
                try:
                    self._reply({"ok": True, "state": bridge.state()})
                except Exception as exc:
                    self._reply({"ok": False, "error": str(exc)}, 500)
            elif self.path.startswith("/cookies"):
                try:
                    self._reply(bridge.cookies())
                except Exception as exc:
                    self._reply({"ok": False, "error": str(exc)}, 500)
            else:
                self._reply({"error": "not found"}, 404)

        def do_POST(self) -> None:  # noqa: N802
            if not self.path.startswith("/sign"):
                self._reply({"error": "not found"}, 404)
                return
            length = int(self.headers.get("content-length") or 0)
            try:
                payload = json.loads(self.rfile.read(length) or b"{}")
            except json.JSONDecodeError as exc:
                self._reply({"ok": False, "error": f"bad json: {exc}"}, 400)
                return
            try:
                result = bridge.sign(
                    str(payload.get("api") or ""),
                    str(payload.get("v") or "1.0"),
                    str(payload.get("data") or ""),
                    payload.get("appKey"),
                    payload.get("authCode"),
                )
                self._reply(result)
            except Exception as exc:
                self._reply({"ok": False, "error": str(exc)}, 500)

        def log_message(self, *args: Any) -> None:
            return

    return Handler


def run_serve(args, frida, device) -> None:
    recorder = Recorder()
    session = attach(device, args.app, args.spawn)
    source = (FRIDA_DIR / "sign_oracle.js").read_text(encoding="utf-8")
    script = session.create_script(source)
    script.on("message", make_message_handler(recorder, verbose=True))
    script.load()
    init = script.exports_sync.init({})
    log(f"签名 hook 已就绪：{init}")
    log("如果 captured=false，请先在手机上进入一次订单确认页（不要提交）。")
    bridge = Bridge(script, session, recorder)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(bridge))
    log(f"签名服务：http://127.0.0.1:{args.port}/sign （Ctrl+C 结束）")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        log("结束服务。")
    finally:
        server.shutdown()
        server.server_close()
        recorder.close()
        session.detach()


def build_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="大麦签名桥（Frida）")
    parser.add_argument("--device", help="adb 序列号或 IP:端口；默认取第一台已授权设备")
    parser.add_argument("--app", default=PACKAGE, help="目标包名，默认 cn.damai")
    parser.add_argument("--spawn", action="store_true", help="App 未运行时自动启动")
    parser.add_argument("--probe", action="store_true", help="侦察模式：收集 API/签名调用")
    parser.add_argument("--serve", action="store_true", help="启动本地签名 HTTP 服务")
    parser.add_argument("--dump-cookies", action="store_true", help="导出 cookie 与 shared_prefs")
    parser.add_argument("--port", type=int, default=8777, help="签名服务端口，默认 8777")
    parser.add_argument("--push-server", help="推送并启动指定 frida-server 文件（需要 root）")
    return parser.parse_args()


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = build_args()
    serial = args.device or first_device()

    if args.push_server or args.serve or args.probe or args.dump_cookies:
        if args.push_server:
            start_frida_server(serial, args.push_server)
        else:
            ensure_forward(serial)

    if not (args.probe or args.serve or args.dump_cookies):
        log("没有指定动作：--probe / --serve / --dump-cookies / --push-server")
        return

    frida = load_frida()
    log(f"frida Python 版本：{frida.__version__}")
    device = connect_device(frida, serial)

    if args.probe:
        run_probe(args, frida, device)
    elif args.dump_cookies:
        run_dump_cookies(args, frida, device)
    elif args.serve:
        run_serve(args, frida, device)


if __name__ == "__main__":
    main()
