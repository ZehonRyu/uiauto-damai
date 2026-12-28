from __future__ import annotations

import json
import subprocess
import sys
from datetime import datetime
from pathlib import Path


PROJECT_ROOT = Path(__file__).resolve().parent.parent
ADB = PROJECT_ROOT / "platform-tools-latest-windows" / "platform-tools" / "adb.exe"
SCRIPT = PROJECT_ROOT / "scripts" / "damai_checkout.py"
PROFILES_DIR = PROJECT_ROOT / "profiles"

SALE_TIME_FORMATS = ("%Y-%m-%d %H:%M", "%Y-%m-%d %H:%M:%S")


def ask(prompt: str, default: str = "") -> str:
    suffix = f"（回车={default}）" if default else ""
    try:
        value = input(f"{prompt}{suffix}: ").strip()
    except EOFError:
        raise KeyboardInterrupt from None
    return value or default


def load_concert_profiles() -> list[tuple[Path, dict]]:
    profiles: list[tuple[Path, dict]] = []
    for path in sorted(PROFILES_DIR.glob("*.json")):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        if isinstance(data, dict) and "artist" in data and "calibrated_points" in data:
            profiles.append((path, data))
    return profiles


def run_adb(*arguments: str, timeout: int = 15) -> str:
    result = subprocess.run(
        [str(ADB), *arguments],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="backslashreplace",
        timeout=timeout,
    )
    return (result.stdout or "") + (result.stderr or "")


def list_ready_devices() -> list[str]:
    output = run_adb("devices")
    serials = []
    for line in output.splitlines():
        parts = line.strip().split("\t")
        if len(parts) == 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def choose_device() -> str:
    while True:
        serials = list_ready_devices()
        if len(serials) == 1:
            print(f"已检测到手机：{serials[0]}")
            return serials[0]
        if len(serials) > 1:
            print("检测到多台手机：")
            for index, serial in enumerate(serials, 1):
                print(f"  {index}. {serial}")
            choice = ask("选择第几台", "1")
            if choice.isdigit() and 1 <= int(choice) <= len(serials):
                return serials[int(choice) - 1]
            print("输入无效，请重试。")
            continue

        print()
        print("未检测到手机。请选择连接方式：")
        print("  1. 手机用 USB 线连上电脑（打开 USB 调试），然后回车重试")
        print("  2. WiFi 连接：手机与电脑同一 WiFi，开发者选项里打开「无线调试」")
        mode = ask("输入 1 重试 USB，或输入无线调试页显示的 IP:端口 直接连接")
        if mode == "1":
            continue
        if ":" in mode:
            print(f"正在连接 {mode} ...")
            output = run_adb("connect", mode)
            print(" " + output.strip().replace("\n", "\n "))
            if "connected" in output.lower():
                continue
            pair_info = ask(
                "连接失败。如首次配对，请输入「无线调试→配对码」页的 IP:端口"
            )
            if ":" in pair_info:
                code = ask("输入 6 位配对码")
                output = run_adb("pair", pair_info, code)
                print(" " + output.strip().replace("\n", "\n "))
        else:
            print("输入无法识别，请重试。")


def choose_profile() -> Path:
    profiles = load_concert_profiles()
    if not profiles:
        raise SystemExit("profiles 目录下没有可用的演唱会配置（含 artist 字段的 JSON）。")
    print()
    print("请选择演唱会：")
    for index, (path, data) in enumerate(profiles, 1):
        size = data.get("screen_size", ["?", "?"])
        print(
            f"  {index}. {path.name}  {data.get('artist', '?')} "
            f"{data.get('event_keyword', '')} 模式{data.get('selection_mode', '?')} "
            f"票价{data.get('target_price', '?')} 分辨率{size[0]}x{size[1]}"
        )
    while True:
        choice = ask("选择第几个", "1")
        if choice.isdigit() and 1 <= int(choice) <= len(profiles):
            return profiles[int(choice) - 1][0]
        print("输入无效，请重试。")


def ask_sale_time() -> datetime | None:
    print()
    print("开售时间（例如 2026-09-10 13:00）。")
    print("留空表示不走倒计时等待，直接尝试进入票档（适合已开售或演练）。")
    while True:
        text = ask("开售时间")
        if not text:
            return None
        for fmt in SALE_TIME_FORMATS:
            try:
                value = datetime.strptime(text, fmt)
            except ValueError:
                continue
            if value <= datetime.now():
                print("该时间已经过去，将按「直接进入票档」处理。")
                return None
            return value
        print("格式不对，请按 2026-09-10 13:00 这样的格式输入。")


def choose_run_mode() -> bool:
    print()
    print("运行方式：")
    print("  1. 演练（推荐）：走到「确认购买页」就停，不提交订单，不碰支付")
    print("  2. 正式抢票：真实提交订单，直到支付宝收银台（程序绝不点付款）")
    while True:
        choice = ask("输入 1 或 2", "1")
        if choice == "1":
            return True
        if choice == "2":
            confirm = ask("正式抢票会真实下单！确认请输入：确认")
            if confirm == "确认":
                return False
            print("未收到「确认」，返回重新选择。")
            continue
        print("输入无效，请重试。")


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    if not ADB.is_file():
        raise SystemExit(f"找不到 adb：{ADB}")
    if not SCRIPT.is_file():
        raise SystemExit(f"找不到主脚本：{SCRIPT}")

    print("=" * 46)
    print(" 大麦抢票一键助手")
    print(" 程序只到大麦流程，绝不点击支付宝「付款」")
    print("=" * 46)

    serial = choose_device()
    profile_path = choose_profile()
    sale_time = ask_sale_time()
    stop_before_submit = choose_run_mode()

    command = [
        sys.executable,
        str(SCRIPT),
        "--profile",
        str(profile_path),
        "--serial",
        serial,
        "--selection-mode",
        "1",
    ]
    if sale_time is not None:
        command += [
            "--wait-for-sale",
            "--fast",
            "--sale-time",
            sale_time.strftime("%Y-%m-%d %H:%M:%S"),
        ]
    if stop_before_submit:
        command.append("--stop-before-submit")

    print()
    print("即将执行：")
    print("  " + subprocess.list2cmdline(command))
    print()
    input("请确认手机已停在大麦目标演唱会详情页，然后按回车开始 ...")

    try:
        completed = subprocess.run(command)
    except KeyboardInterrupt:
        print("\n已手动停止。")
        return

    print()
    if completed.returncode == 0:
        print("运行结束。请查看上方 JSON 结果：sale_trigger 表示开抢触发方式（signal/timer）。")
    else:
        print("运行失败（退出码非 0）。常见原因：")
        print("  - 手机没停在演唱会详情页 → 停好页面后重跑")
        print("  - 分辨率不匹配 → 该 profile 需要按当前手机重新校准（calibrate_profile.py）")
        print("  - 手机断连 → 重新插 USB 或重新 WiFi 连接")
    print("提醒：无论何种情况，程序都不会点击支付宝的「付款」按钮。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n已退出。")
