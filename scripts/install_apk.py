"""Install the APK on a device and auto-confirm vivo/OPPO-style install dialogs.

Usage:
    python scripts/install_apk.py <serial> <apk_path>

Runs `adb install -r -t` in a thread; while it runs, polls the UI hierarchy
and taps system install-dialog buttons (e.g. vivo's risk-confirmation and
"continue install") so the user does not have to touch the phone.
"""

import re
import subprocess
import sys
import threading
import time
from pathlib import Path

ADB = str(Path(__file__).resolve().parents[1] / "platform-tools-latest-windows" / "platform-tools" / "adb.exe")

# Buttons to tap, in priority order (vivo install dialog flow).
TAP_TEXTS = [
    "已了解应用的风险检测结果",
    "继续安装",
    "继续",
    "安装",
]


def adb(serial: str, *args: str, timeout: int = 30) -> str:
    p = subprocess.run(
        [ADB, "-s", serial, *args],
        capture_output=True, timeout=timeout
    )
    return (p.stdout or b"").decode("utf-8", errors="ignore") + (p.stderr or b"").decode("utf-8", errors="ignore")


def bounds_center(xml: str, text: str):
    m = re.search(
        r'<node[^>]*text="' + re.escape(text) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
        xml,
    )
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def dump_ui(serial: str) -> str:
    # vivo: `uiautomator dump /dev/tty` does not emit the XML on stdout reliably,
    # so dump to a file and read it back.
    adb(serial, "shell", "uiautomator", "dump", "/sdcard/ia_dump.xml", timeout=30)
    xml = adb(serial, "shell", "cat", "/sdcard/ia_dump.xml", timeout=30)
    adb(serial, "shell", "rm", "/sdcard/ia_dump.xml", timeout=15)
    return xml


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    serial, apk = sys.argv[1], sys.argv[2]

    install_out = {}

    def do_install():
        install_out["text"] = adb(serial, "install", "-r", "-t", apk, timeout=300).strip()

    worker = threading.Thread(target=do_install)
    worker.start()

    deadline = time.time() + 240
    while time.time() < deadline:
        worker.join(timeout=1)
        if not worker.is_alive():
            break
        xml = dump_ui(serial)
        for text in TAP_TEXTS:
            center = bounds_center(xml, text)
            if center:
                adb(serial, "shell", "input", "tap", str(center[0]), str(center[1]))
                print(f"tapped [{text}] at {center}")
                break
        time.sleep(1.5)

    worker.join(timeout=300)
    print("install:", install_out.get("text", "(no output)"))
    return 0 if "Success" in install_out.get("text", "") else 1


if __name__ == "__main__":
    sys.exit(main())
