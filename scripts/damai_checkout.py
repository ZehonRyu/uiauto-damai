from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime, timedelta
import json
from pathlib import Path
import re
import socket
import struct
import subprocess
import sys
import time
from typing import Callable
import xml.etree.ElementTree as ET

from PIL import Image
import uiautomator2 as u2


DAMAI_PACKAGE = "cn.damai"
ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
# 逆向对象：damai20261208.apk（versionName 9.0.40，versionCode 109004000）。
# 该版本代码由阿里聚安全壳加密（libcn.damai_shell_alijtca_plus.so），
# 但 resources.arsc、res/layout 与 assets/dinamic 模板可读，下列 ID 均已核对存在。
SUPPORTED_DAMAI_VERSION = "9.0.40"
PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ADB = PROJECT_ROOT / "platform-tools-latest-windows" / "platform-tools" / "adb.exe"

PURCHASE_RESOURCE = "cn.damai:id/trade_project_detail_purchase_status_bar_container_fl"
SKU_RESOURCE = "cn.damai:id/sku_contanier"
SESSION_ITEM_RESOURCE = "cn.damai:id/ll_perform_item"
PRICE_LAYOUT_RESOURCE = "cn.damai:id/project_detail_perform_price_flowlayout"
CONFIRM_RESOURCE = "cn.damai:id/btn_buy_view"
ORDER_TITLE_RESOURCE = "cn.damai:id/order_activity_title"
RETRY_RESOURCE = "cn.damai:id/damai_theme_dialog_confirm_btn"
SALE_TIME_RESOURCE = "cn.damai:id/id_project_count_sell_time"
# 9.0.40 逆向确认：下单页 activity_ultron.xml 内 a_fast_click_blocker
# 是全屏防连点遮罩，页面就绪后随容器一起隐藏。
FAST_CLICK_BLOCKER_RESOURCE = "cn.damai:id/a_fast_click_blocker"
# 票档页 fragment_sku_ncov_bottom.xml：右=付款候补，左=缺货登记。
# 两者是并排等宽控件，容器中心正好落在交界处，绝不能点容器中心。
WAITLIST_CONTAINER_RESOURCE = "cn.damai:id/btn_buy_waiting"
WAITLIST_PAY_RESOURCE = "cn.damai:id/btnbolck_waiting_right"
# 9.0.40 新增的票档页底栏容器，用于区分“页面已就绪”和“按钮可点击”。
SKU_BOTTOM_BAR_RESOURCE = "cn.damai:id/id_sku_bottom_bar_container"
# 提交按钮在 9.0.35 起改为 DinamicX 动态渲染（assets/dinamic/buy_submit.xml）：
# 文案来自服务端 fields.payBtn.title（整个 9.0.40 资源里搜不到“立即提交”），
# 但模板同时设置了 dAccessibilityText，因此 text 为空时仍可按 content-desc 命中。
SUBMIT_CANDIDATE_TEXTS = ("立即提交", "提交订单", "提交")
# 9.0.40 限流真实文案（string/common_ticket_Limit_tip）：
# “亲，大麦门口被挤爆啦，您已进入排队\n序列，请稍后重试”
# 注意“排队”和“序列”之间有换行，不能依赖“排队序列”连续匹配。
QUEUE_KEYS = (
    "挤爆",
    "进入排队",
    "排队序列",
    "排队中",
    "正在排队",
    "前方拥挤",
    "拥堵",
    "太火爆",
    "系统繁忙",
    "人太多",
)
# 命中这些 Activity 说明触发了阿里风控/人机验证；继续盲点坐标可能误操作，
# 必须停下让用户手动处理。
SECURITY_ACTIVITY_MARKERS = (
    "com.alibaba.wireless.security.open.middletier.fc",
    "com.alibaba.security.realidentity",
    "com.alibaba.security.wukong",
    "com.alibaba.verificationsdk",
)
PURCHASE_RETRY_INTERVAL_S = 0.1
# 提交按钮还在、防连点遮罩已消失，说明上一次提交点击被动画/遮罩吞掉了。
# 按这个间隔限频重点，避免空等 queue_timeout，也避免真的重复下单。
SUBMIT_RETRY_INTERVAL_S = 0.6

SALE_TIME_PATTERN = re.compile(
    r"^\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]\s*"
    r"(\d{1,2})\s*[:：]\s*(\d{2})\s*开(?:抢|售)\s*$"
)

MODE_NAMES = {
    1: "reserved_price_available",
    2: "reserved_price_reselect",
    3: "unreserved_select_session_and_price",
}


def parse_page_sale_time(text: str) -> tuple[int, int, int, int] | None:
    match = SALE_TIME_PATTERN.fullmatch(text)
    if match is None:
        return None
    month, day, hour, minute = (int(value) for value in match.groups())
    try:
        datetime(2000, month, day, hour, minute)
    except ValueError as exc:
        raise ValueError(f"页面开售时间无效：{text!r}") from exc
    return month, day, hour, minute


def validate_page_sale_time(text: str, expected: datetime) -> bool:
    """核对页面开售时间；页面文案格式变化时只告警，不阻断抢票。"""
    actual = parse_page_sale_time(text)
    if actual is None:
        print(
            f"提示：无法识别页面开售时间 {text!r}（9.0.40 可能下发新格式），"
            "将完全以 --sale-time 为准继续。"
        )
        return False
    wanted = (expected.month, expected.day, expected.hour, expected.minute)
    if actual != wanted:
        actual_text = f"{actual[0]:02d}-{actual[1]:02d} {actual[2]:02d}:{actual[3]:02d}"
        wanted_text = (
            f"{wanted[0]:02d}-{wanted[1]:02d} {wanted[2]:02d}:{wanted[3]:02d}"
        )
        raise ValueError(
            f"页面开售时间为 {actual_text}，与 --sale-time 的 {wanted_text} 不一致"
        )
    return True


def seconds_until_timer(seconds_to_sale: float, fallback_delay: float) -> float:
    """Return zero when the sale-time fallback deadline has already passed."""
    return max(0.0, seconds_to_sale + fallback_delay)


@dataclass
class CountdownSignalGate:
    confirm_count: int
    armed: bool = True
    false_streak: int = 0
    rearm_count: int = 0
    missing_started_at: float | None = None

    def disarm(self) -> None:
        self.armed = False
        self.false_streak = 0
        self.missing_started_at = None

    def observe(self, present: bool, now: float, signal_allowed: bool) -> bool:
        if present:
            if not self.armed:
                self.armed = True
                self.rearm_count += 1
            self.false_streak = 0
            self.missing_started_at = None
            return False
        if not self.armed or not signal_allowed:
            return False
        if self.false_streak == 0:
            self.missing_started_at = now
        self.false_streak += 1
        return self.false_streak >= self.confirm_count


def query_ntp_offset_ms(
    server: str = "ntp.aliyun.com", timeout: float = 2.0
) -> float | None:
    """Return (server_time - local_time) in ms, or None when unreachable."""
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
    return round((seconds + fraction - time.time()) * 1000, 1)


def check_clock(sale_time_value: datetime | None = None) -> float:
    """校验电脑时钟，并返回 NTP 校正量（秒）；0 表示不校正。

    定时兜底比较的是电脑本地时间。若电脑时钟偏慢，开抢会整体推迟；
    因此把 NTP 偏差直接用于开售时间比较，而不只是打印警告。
    """
    if sale_time_value is not None:
        seconds_to_sale = (sale_time_value - datetime.now()).total_seconds()
        if seconds_to_sale < 60:
            return 0.0
    offset = query_ntp_offset_ms()
    if offset is None:
        print("提示：无法访问 NTP 服务器，跳过电脑时钟校验。")
        return 0.0
    if abs(offset) <= 100:
        print(f"电脑时钟校验通过（偏差 {offset:+.0f} ms）")
    elif abs(offset) <= 300:
        print(f"警告：电脑时钟偏差 {offset:+.0f} ms，将在开售比较中自动校正。")
    else:
        print(
            f"严重警告：电脑时钟偏差 {offset:+.0f} ms！已自动校正，"
            "但仍建议在系统设置里同步时间。"
        )
    return round(offset / 1000, 3)


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Damai detail-page-to-Alipay checkout; never clicks Alipay Pay."
    )
    parser.add_argument("--profile", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--selection-mode", type=int, choices=(1, 2, 3))
    parser.add_argument("--target-price", type=float)
    parser.add_argument("--timeout", type=float)
    parser.add_argument("--queue-timeout", type=float)
    parser.add_argument("--artifacts", type=Path)
    parser.add_argument(
        "--wait-for-sale",
        action="store_true",
        help="Wait on the detail page, refreshing until the purchase entry is actionable.",
    )
    parser.add_argument(
        "--fast",
        action="store_true",
        help=(
            "Use selector-based countdown detection with --wait-for-sale; "
            "the configured sale time provides a bounded timer fallback."
        ),
    )
    parser.add_argument(
        "--sale-time",
        help=(
            "Local sale time, required with --fast; "
            "for example: 2026-08-15 15:00:00."
        ),
    )
    parser.add_argument("--sale-wait-timeout", type=float)
    parser.add_argument("--refresh-interval", type=float)
    parser.add_argument(
        "--stop-before-submit",
        action="store_true",
        help="Stop on Damai's order page without clicking Immediate Submit.",
    )
    parser.add_argument(
        "--auto-purchase-point",
        action="store_true",
        help=(
            "按详情页真实控件自动定位购票入口，替代死坐标；"
            "适合换机型或分辨率与 profile 不同时使用。"
        ),
    )
    parser.add_argument(
        "--enable-waitlist",
        action="store_true",
        help=(
            "售罄且出现官方候补区时，自动点「付款候补」（平台有票时代下单）。"
            "必须显式开启；不点「缺货登记」。"
        ),
    )
    parser.add_argument(
        "--restock-watch-seconds",
        type=float,
        default=None,
        help=(
            "进入支付宝前的常规重试超时后，留在原页面继续监控回流票的秒数；"
            "0 或缺省表示不监控。监控期只重走当前页确认/提交链路，不返回、不搜索。"
        ),
    )
    # Compatibility flags accepted by earlier commands. The refactored script
    # is always the calibrated fast path and submits unless --stop-before-submit.
    parser.add_argument("--ultra-fast", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--commit-order", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument(
        "--allow-duplicate-order", action="store_true", help=argparse.SUPPRESS
    )
    args = parser.parse_args()
    if args.fast and not args.wait_for_sale:
        parser.error("--fast 需要与 --wait-for-sale 一起使用")
    if args.fast and not args.sale_time:
        parser.error("--fast 必须提供 --sale-time 作为定时器兜底")

    profile = json.loads(args.profile.read_text(encoding="utf-8"))
    args.profile_data = profile
    if args.selection_mode is None:
        args.selection_mode = int(profile.get("selection_mode", 1))
    if args.target_price is None:
        args.target_price = float(profile.get("target_price", 880))
    if args.timeout is None:
        args.timeout = float(profile.get("timeout", 8))
    if args.queue_timeout is None:
        args.queue_timeout = float(profile.get("queue_timeout", 60))
    if args.artifacts is None:
        args.artifacts = Path(profile.get("artifacts", "artifacts/checkout"))
    if args.restock_watch_seconds is None:
        args.restock_watch_seconds = float(profile.get("restock_watch_seconds", 0))
    if not args.enable_waitlist:
        args.enable_waitlist = bool(profile.get("enable_waitlist", False))
    args.submit_texts = tuple(
        profile.get("submit_texts", SUBMIT_CANDIDATE_TEXTS)
    ) or SUBMIT_CANDIDATE_TEXTS
    submit_point = profile.get("calibrated_points", {}).get("submit")
    if isinstance(submit_point, list) and len(submit_point) == 2:
        args.submit_point = (int(submit_point[0]), int(submit_point[1]))
    else:
        args.submit_point = None
    sale_wait = profile.get("sale_wait", {})
    if args.sale_wait_timeout is None:
        args.sale_wait_timeout = float(sale_wait.get("timeout", 1800))
    if args.refresh_interval is None:
        args.refresh_interval = float(sale_wait.get("refresh_interval", 0.5))
    args.sale_time_value = (
        datetime.fromisoformat(args.sale_time) if args.sale_time else None
    )
    if args.sale_time_value is not None and args.sale_time_value.tzinfo is not None:
        # All runtime comparisons use the computer's local wall clock.
        args.sale_time_value = args.sale_time_value.astimezone().replace(tzinfo=None)
    return args


class CheckoutFlow:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.profile = args.profile_data
        self.points: dict[str, object] = self.profile["calibrated_points"]
        self.delays: dict[str, float] = self.points.get("delays", {})
        self.target_price = float(args.target_price)
        self.price_key = f"{self.target_price:g}"
        # self.adb_path = Path(self.profile.get("adb_path", DEFAULT_ADB))
        base_dir = Path(__file__).resolve().parent.parent
        self.adb_path = base_dir / "platform-tools-latest-windows" / "platform-tools" / "adb.exe"
        if not self.adb_path.is_file():
            raise FileNotFoundError(f"ADB 不存在：{self.adb_path}")
        self.clock_offset_s = float(getattr(args, "clock_offset_s", 0.0))
        self.app_version = self.read_installed_version()
        self.validate_configuration()
        self.purchase_point = self.point("purchase")
        self.device = u2.connect(args.serial)
        self.read_device_identity()
        expected_size = tuple(self.profile.get("screen_size", [1440, 3200]))
        actual_size = tuple(self.device.window_size())
        self.device_screen = actual_size
        if actual_size != expected_size:
            matches = self.matching_profiles(actual_size)
            hint = (
                "分辨率匹配的配置：" + "、".join(matches)
                if matches
                else "profiles/ 下没有与该分辨率匹配的配置"
            )
            raise RuntimeError(
                f"手机是 {self.device_label()}，分辨率 "
                f"{actual_size[0]}×{actual_size[1]}，"
                f"但坐标按 {expected_size[0]}×{expected_size[1]} 校准；"
                f"{hint}。请换用匹配的 profile；新机型可加 "
                f"--auto-purchase-point 按页面控件自动定位购票入口。"
            )
        print(
            f"设备识别：{self.device_label()}，"
            f"{actual_size[0]}×{actual_size[1]}，"
            f"大麦 {self.app_version or '未知'}"
        )
        args.artifacts.mkdir(parents=True, exist_ok=True)
        self.shell = subprocess.Popen(
            [str(self.adb_path), "-s", args.serial, "shell"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            bufsize=1,
        )
        if self.shell.stdin is None or self.shell.stdout is None:
            raise RuntimeError("无法创建持久 ADB shell")
        self.shell_marker = 0
        self.started = 0.0
        self.timings: dict[str, float] = {}
        self.event_times: dict[str, float] = {}
        self.refresh_count = 0
        self.sale_ready_mask: set[int] | None = None
        self.sale_trigger: str | None = None
        self.sale_to_purchase_dispatch_ms: float | None = None
        self.sale_to_purchase_complete_ms: float | None = None
        self.countdown_rearm_count = 0
        self.countdown_last_seen_to_sale_ms: float | None = None
        self.countdown_missing_duration_ms: float | None = None
        self.last_refresh_to_sale_ms: float | None = None
        self.countdown_armed_at_trigger: bool | None = None
        self.submit_attempts = 0
        self.retry_attempts = 0
        self.queue_hits = 0
        self.restock_loops = 0
        self.submit_strategy: str | None = None
        self.structure_fallbacks = 0
        self.last_submit_click_at = 0.0
        self.waitlist_clicked = False
        self.waitlist_full_seen = False
        self.security_prompt_seen = False
        self.warn_device_tuning()

    def read_installed_version(self) -> str | None:
        """读取手机端已安装的大麦版本，避免 APK 升级后选择器静默失效。"""
        try:
            output = subprocess.run(
                [
                    str(self.adb_path),
                    "-s",
                    self.args.serial,
                    "shell",
                    "dumpsys",
                    "package",
                    DAMAI_PACKAGE,
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="backslashreplace",
                timeout=8,
            ).stdout
        except (subprocess.SubprocessError, OSError):
            print("提示：无法读取手机端大麦版本，跳过版本校验。")
            return None
        match = re.search(r"versionName=([^\s]+)", output)
        if match is None:
            print("提示：手机端未安装大麦，或版本信息不可读。")
            return None
        version = match.group(1).strip()
        if version == SUPPORTED_DAMAI_VERSION:
            print(f"大麦版本校验通过：{version}")
        else:
            print(
                f"警告：手机上的大麦版本是 {version}，本脚本按 "
                f"{SUPPORTED_DAMAI_VERSION} 逆向校准；若页面找不到控件请先核对版本。"
            )
        return version

    def read_device_identity(self) -> None:
        """读取机型/系统信息，适配不同手机并写进失败记录。"""
        try:
            info = self.device.device_info or {}
        except Exception:
            info = {}
        self.device_brand = str(info.get("brand") or "")
        self.device_model = str(info.get("model") or "未知机型")
        # uiautomator2 的 device_info 用 sdk / version 两个键。
        self.device_sdk = info.get("sdk") or info.get("sdkInt")
        self.android_version = str(
            info.get("version") or self.device_sdk or "?"
        )

    def device_label(self) -> str:
        name = " ".join(
            part for part in (self.device_brand, self.device_model) if part
        )
        return f"{name}（Android {self.android_version}）"

    @staticmethod
    def matching_profiles(size: tuple[int, int]) -> list[str]:
        """列出与当前分辨率匹配的 profile，避免选错配置。"""
        matches: list[str] = []
        profiles_dir = PROJECT_ROOT / "profiles"
        if not profiles_dir.is_dir():
            return matches
        for path in sorted(profiles_dir.glob("*.json")):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError):
                continue
            if tuple(data.get("screen_size", [])) == size:
                matches.append(path.name)
        return matches

    def resolve_purchase_point(self) -> None:
        """按页面真实控件校正购票入口，不靠缩放坐标猜测。

        默认只在 profile 的校准点落在容器外时校正；加
        --auto-purchase-point 则每次都按当前页面重新定位。
        """
        node = self.device(resourceId=PURCHASE_RESOURCE)
        if not node.exists(timeout=0):
            return
        try:
            bounds = (node.info or {})["bounds"]
            left = int(bounds["left"])
            top = int(bounds["top"])
            right = int(bounds["right"])
            bottom = int(bounds["bottom"])
        except (KeyError, TypeError, ValueError):
            return
        if right <= left or bottom <= top:
            return
        x, y = self.purchase_point
        inside = left <= x <= right and top <= y <= bottom
        if inside and not self.args.auto_purchase_point:
            return
        center = None
        try:
            center = self.largest_clickable_center(
                self.device.dump_hierarchy(),
                (left, top, right, bottom),
            )
        except Exception:
            center = None
        if center is None:
            center = ((left + right) // 2, (top + bottom) // 2)
        self.purchase_point = center
        reason = "自动识别" if self.args.auto_purchase_point else "校准点在容器外，已校正"
        print(
            f"购票入口{reason}：{center}，"
            f"容器 [{left},{top}][{right},{bottom}]"
        )

    @staticmethod
    def largest_clickable_center(
        xml: str, container: tuple[int, int, int, int]
    ) -> tuple[int, int] | None:
        """在购票容器内找面积最大的可点击控件，返回其中心。

        要求控件宽度不小于容器 35%、高度不小于容器 50%，避免误选
        客服/收藏等小图标；找不到时返回 None，由调用方退回容器中心。
        """
        left, top, right, bottom = container
        min_width = max(80, int((right - left) * 0.35))
        min_height = max(40, int((bottom - top) * 0.5))
        try:
            root = ET.fromstring(xml)
        except ET.ParseError:
            return None
        best: tuple[int, int] | None = None
        best_area = 0
        for element in root.iter("node"):
            if element.get("clickable") != "true":
                continue
            if element.get("resource-id") == PURCHASE_RESOURCE:
                continue
            package = element.get("package") or ""
            if package and not package.startswith(DAMAI_PACKAGE):
                continue
            match = re.fullmatch(
                r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",
                element.get("bounds") or "",
            )
            if match is None:
                continue
            node_left, node_top, node_right, node_bottom = (
                int(value) for value in match.groups()
            )
            if (
                node_left < left
                or node_top < top
                or node_right > right
                or node_bottom > bottom
            ):
                continue
            width = node_right - node_left
            height = node_bottom - node_top
            if width < min_width or height < min_height:
                continue
            area = width * height
            if area > best_area:
                best_area = area
                best = (
                    (node_left + node_right) // 2,
                    (node_top + node_bottom) // 2,
                )
        return best

    def now(self) -> datetime:
        """本地时间 + NTP 校正量，用于与官方开售时间对齐。"""
        if self.clock_offset_s:
            return datetime.now() + timedelta(seconds=self.clock_offset_s)
        return datetime.now()

    def seconds_to_sale(self) -> float:
        return (self.args.sale_time_value - self.now()).total_seconds()

    @staticmethod
    def valid_point(value: object) -> bool:
        return (
            isinstance(value, list)
            and len(value) == 2
            and all(isinstance(item, (int, float)) for item in value)
        )

    def require_point(self, group: str, price_key: str | None = None) -> None:
        if group not in self.points:
            raise ValueError(f"配置缺少坐标组：{group}")
        value = self.points[group]
        label = group
        if price_key is not None:
            if not isinstance(value, dict) or price_key not in value:
                raise ValueError(f"配置缺少 {group}.{price_key} 坐标")
            value = value[price_key]
            label = f"{group}.{price_key}"
        if not self.valid_point(value):
            raise ValueError(f"无效坐标：{label}={value!r}")

    def validate_configuration(self) -> None:
        if self.args.selection_mode not in MODE_NAMES:
            raise ValueError("selection_mode 只能是 1、2 或 3")
        if self.target_price <= 0:
            raise ValueError("target_price 必须大于 0")
        self.require_point("purchase")
        for name, value in self.delays.items():
            if not isinstance(value, (int, float)) or value < 0:
                raise ValueError(f"延迟必须是非负数：{name}={value!r}")
        if self.args.selection_mode == 2:
            self.require_point("confirm")
            if not any(
                isinstance(self.points.get(group), dict)
                and self.price_key in self.points[group]
                and self.valid_point(self.points[group][self.price_key])
                for group in ("replacement_prices", "expanded_prices", "prices")
            ):
                raise ValueError(f"模式 2 缺少 {self.price_key} 元替代票价坐标")
        if self.args.selection_mode == 3:
            self.require_point("confirm")
            self.require_point("session")
            self.require_point("moving_prices", self.price_key)

    def mark(self, name: str) -> None:
        now = time.perf_counter()
        self.event_times[name] = now
        self.timings[name] = round(now - self.started, 3)

    def wait_for(
        self,
        predicate: Callable[[], bool],
        description: str,
        timeout: float | None = None,
    ) -> None:
        deadline = time.perf_counter() + (timeout or self.args.timeout)
        while time.perf_counter() < deadline:
            if predicate():
                return
            time.sleep(0.003)
        raise TimeoutError(f"等待超时：{description}")

    def adb_taps(
        self,
        *tap_points: tuple[int, int],
        initial_delay: float = 0.0,
        between_delay: float | tuple[float, ...] = 0.0,
    ) -> None:
        commands: list[str] = []
        if initial_delay > 0:
            commands.append(f"sleep {initial_delay:g}")
        for index, (x, y) in enumerate(tap_points):
            if index:
                delay = (
                    between_delay[index - 1]
                    if isinstance(between_delay, tuple)
                    else between_delay
                )
                if delay > 0:
                    commands.append(f"sleep {delay:g}")
            commands.append(f"input tap {int(x)} {int(y)}")
        if self.shell.poll() is not None:
            raise RuntimeError("持久 ADB shell 已意外结束")
        assert self.shell.stdin is not None
        assert self.shell.stdout is not None
        self.shell_marker += 1
        marker = f"__DAMAI_TAP_{self.shell_marker}_DONE__"
        self.shell.stdin.write("; ".join(commands) + f"; echo {marker}\n")
        self.shell.stdin.flush()
        deadline = time.perf_counter() + 4
        while time.perf_counter() < deadline:
            line = self.shell.stdout.readline()
            if not line:
                raise RuntimeError("持久 ADB shell 在点击完成前结束")
            if line.strip() == marker:
                return
        raise TimeoutError("持久 ADB shell 点击执行超时")

    def adb_swipe(
        self,
        start: tuple[int, int],
        end: tuple[int, int],
        duration_ms: int,
    ) -> None:
        if self.shell.poll() is not None:
            raise RuntimeError("持久 ADB shell 已意外结束")
        assert self.shell.stdin is not None
        assert self.shell.stdout is not None
        self.shell_marker += 1
        marker = f"__DAMAI_SWIPE_{self.shell_marker}_DONE__"
        command = (
            f"input swipe {int(start[0])} {int(start[1])} "
            f"{int(end[0])} {int(end[1])} {int(duration_ms)}"
        )
        self.shell.stdin.write(f"{command}; echo {marker}\n")
        self.shell.stdin.flush()
        for line in self.shell.stdout:
            if line.strip() == marker:
                return
        raise RuntimeError("持久 ADB shell 在刷新完成前结束")

    def adb_click_node(self, node: object) -> None:
        """Tap a located uiautomator2 node through the persistent ADB shell.

        node.info() costs one IPC round trip, but the tap itself then runs on
        the pre-warmed adb shell instead of the slower u2 JSONRPC click path.
        """
        bounds = node.info["bounds"]
        center = (
            (int(bounds["left"]) + int(bounds["right"])) // 2,
            (int(bounds["top"]) + int(bounds["bottom"])) // 2,
        )
        self.adb_taps(center)

    # --- 9.0.35 DinamicX 提交按钮 / 遮罩 / 排队 / 候补 适配 ---

    def warn_device_tuning(self) -> None:
        """动画缩放非 0 时每次页面转场多耗 100~300ms；仅警告，不代改设置。"""
        settings = (
            ("window_animation_scale", "窗口动画"),
            ("transition_animation_scale", "过渡动画"),
            ("animator_duration_scale", "动画程序时长"),
        )
        try:
            for key, label in settings:
                out = subprocess.run(
                    [str(self.adb_path), "-s", self.args.serial, "shell",
                     "settings", "get", "global", key],
                    capture_output=True, text=True, timeout=3,
                ).stdout.strip()
                if out not in ("0", "0.0", "null"):
                    print(
                        f"提示：{label}缩放为 {out}，建议在开发者选项中全部关闭，"
                        "每次页面跳转可省 100~300ms。"
                    )
                    break
        except (subprocess.SubprocessError, OSError):
            pass

    def fast_click_blocked(self) -> bool:
        """a_fast_click_blocker 全屏遮罩可见时点击会被吞掉。"""
        blocker = self.device(resourceId=FAST_CLICK_BLOCKER_RESOURCE)
        try:
            return bool(
                blocker.exists(timeout=0)
                and blocker.info.get("clickable")
            )
        except (KeyError, TypeError):
            return False

    def queue_page_visible(self) -> bool:
        """只认真实排队限流文案；排队页上禁止任何点击/返回/刷新。

        9.0.40 的文案在“排队”与“序列”之间带换行，因此启用 DOTALL，
        让“排队序列”这类跨行关键字也能命中。
        """
        pattern = "(?s).*(" + "|".join(QUEUE_KEYS) + ").*"
        try:
            return bool(self.device(textMatches=pattern).exists(timeout=0))
        except Exception:
            return False

    @staticmethod
    def is_security_activity(activity: str | None) -> bool:
        if not activity:
            return False
        return any(marker in activity for marker in SECURITY_ACTIVITY_MARKERS)

    def guard_security_prompt(self, current: dict[str, object]) -> None:
        """风控/人机验证页面上不盲点坐标，直接停下让用户处理。"""
        activity = str(current.get("activity") or "")
        if not self.is_security_activity(activity):
            return
        self.security_prompt_seen = True
        raise RuntimeError(
            f"检测到大麦人机验证/风控页面（{activity}），"
            "已停止自动点击，请手动完成验证后重跑。"
        )

    def waitlist_container(self):
        node = self.device(resourceId=WAITLIST_CONTAINER_RESOURCE)
        return node if node.exists(timeout=0) else None

    def find_submit_node(self):
        """按候选词查找提交节点：先文本，再 content-desc（DinamicX 兜底）。

        9.0.40 的提交按钮由 DinamicX 渲染，文案来自服务端 fields.payBtn.title，
        模板同时把同一字段绑定到 dAccessibilityText（content-desc）。因此文本
        匹配失败时，用 descriptionContains 再找一轮。
        最短词「提交」只认屏幕底部 40% 区域，避免命中帮助文案。
        """
        screen_height = int(self.profile.get("screen_size", [1440, 3200])[1])
        bottom_line = int(screen_height * 0.6)
        for attribute in ("textContains", "descriptionContains"):
            for index, text in enumerate(self.args.submit_texts):
                selector = self.device(
                    packageName=DAMAI_PACKAGE, **{attribute: text}
                )
                if not selector.exists(timeout=0):
                    continue
                try:
                    info = selector.info
                except Exception:
                    continue
                bounds = info.get("bounds") or {}
                # 仅对最短候选词做底部区域约束，避免命中帮助文案等。
                if index == len(self.args.submit_texts) - 1 and len(text) <= 2:
                    if int(bounds.get("top", 0)) < bottom_line:
                        continue
                return selector
        return None

    def find_submit_center_by_structure(self) -> tuple[int, int] | None:
        """结构兜底：dump 一次层级，在屏幕右下角找最底部的可点击按钮中心。

        只在文本和 content-desc 都点不动时使用。约束刻意收紧：必须是大麦、
        enabled、clickable，位于屏幕最底部 18% 区域且底边接近屏幕下沿，
        高度 2.5%~9% 屏高、宽度 20%~95% 屏宽，避免误点标题栏或列表行。
        同一操作条上有多层可点击节点时取面积最小（最内层）的那个。
        """
        width, height = (
            int(value) for value in self.profile.get("screen_size", [1440, 3200])
        )
        try:
            root = ET.fromstring(self.device.dump_hierarchy())
        except Exception:
            return None
        candidates: list[tuple[int, int, int, int, int, int]] = []
        for elem in root.iter("node"):
            attrs = elem.attrib
            if attrs.get("package") != DAMAI_PACKAGE:
                continue
            if attrs.get("clickable") != "true":
                continue
            if attrs.get("enabled") == "false":
                continue
            match = re.match(
                r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",
                attrs.get("bounds", ""),
            )
            if match is None:
                continue
            left, top, right, bottom = (int(value) for value in match.groups())
            box_width = right - left
            box_height = bottom - top
            if not (width * 0.2 <= box_width <= width * 0.95):
                continue
            if not (height * 0.025 <= box_height <= height * 0.09):
                continue
            if top < height * 0.82 or bottom < height * 0.95:
                continue
            if right < width * 0.85:
                continue
            candidates.append((bottom, box_width * box_height, left, top, box_width, box_height))
        if not candidates:
            return None
        lowest_bottom = max(item[0] for item in candidates)
        near_bottom = [
            item for item in candidates if item[0] >= lowest_bottom - 40
        ]
        _, _, left, top, box_width, box_height = min(
            near_bottom, key=lambda item: item[1]
        )
        return left + box_width // 2, top + box_height // 2

    def _ancestor_clickable_center(
        self, target_bounds: dict[str, int]
    ) -> tuple[int, int] | None:
        """Dump 一次视图层级，沿父链找第一个 clickable 祖先的中心坐标。"""
        needle = "[{left},{top}][{right},{bottom}]".format(**target_bounds)
        try:
            hierarchy = self.device.dump_hierarchy()
            root = ET.fromstring(hierarchy)
        except Exception:
            return None
        target = None
        for elem in root.iter("node"):
            if elem.attrib.get("bounds") == needle:
                target = elem
                break
        parent_map = {child: parent for parent in root.iter() for child in parent}
        node = target
        while node is not None:
            node = parent_map.get(node)
            if node is None:
                return None
            if node.attrib.get("clickable") == "true":
                match = re.match(
                    r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",
                    node.attrib.get("bounds", ""),
                )
                if match:
                    l, t, r, b = (int(v) for v in match.groups())
                    if r > l and b > t:
                        return (l + r) // 2, (t + b) // 2

    def click_submit(self, node) -> str:
        """四级降级点击，返回实际生效策略。

        1. 节点自身 clickable：直接点（旧版大麦路径，零额外开销）；
        2. 点文本节点中心：坐标 tap 通常冒泡到 clickable 父布局（DinamicX）；
        3. 点完仍在原按钮上：dump 层级找 clickable 祖先点中心；
        4. 最后用 calibrated_points.submit 校准坐标；没有校准坐标时改用
           右下角结构兜底（最多 3 次，防止盲目连点）。
        """
        info = node.info
        if info.get("clickable"):
            self.adb_click_node(node)
            return "self_clickable"

        self.adb_click_node(node)
        time.sleep(0.25)
        if self.device.app_current().get("package") == ALIPAY_PACKAGE:
            return "text_center"
        if not self.fast_click_blocked() and self.find_submit_node() is None:
            return "text_center"

        ancestor = self._ancestor_clickable_center(info["bounds"])
        if ancestor is not None:
            self.adb_taps(ancestor)
            time.sleep(0.25)
            if self.find_submit_node() is None:
                return "ancestor"

        if self.args.submit_point is not None:
            self.adb_taps(self.args.submit_point)
            return "calibrated_point"

        if self.structure_fallbacks < 3:
            structure = self.find_submit_center_by_structure()
            if structure is not None:
                self.structure_fallbacks += 1
                self.adb_taps(structure)
                return "structure"
        # 没有兜底坐标时祖先点击已是最后手段；如实汇报由上层重试。
        return "ancestor" if ancestor is not None else "text_center"

    def close(self) -> None:
        if self.shell.poll() is None:
            self.shell.terminate()
            try:
                self.shell.wait(timeout=1)
            except subprocess.TimeoutExpired:
                self.shell.kill()

    def dump_failure(self, exc: BaseException) -> None:
        """把失败现场写入 artifacts，便于复盘“为什么没抢到”。

        只在本机保存，artifacts/ 已被 .gitignore 忽略；不点击、不上传任何数据。
        """
        payload = {
            "error": f"{type(exc).__name__}: {exc}",
            "timings": self.timings,
            "sale_trigger": self.sale_trigger,
            "refresh_count": self.refresh_count,
            "submit_attempts": self.submit_attempts,
            "retry_attempts": self.retry_attempts,
            "submit_strategy": self.submit_strategy,
            "queue_hits": self.queue_hits,
            "waitlist_full_seen": self.waitlist_full_seen,
            "security_prompt_seen": self.security_prompt_seen,
            "damai_version": self.app_version,
            "device_model": self.device_model,
            "device_screen": list(self.device_screen),
            "android_sdk": self.device_sdk,
            "purchase_point": list(self.purchase_point),
            "clock_offset_ms": round(self.clock_offset_s * 1000, 1),
        }
        try:
            self.args.artifacts.mkdir(parents=True, exist_ok=True)
            (self.args.artifacts / "failure.json").write_text(
                json.dumps(payload, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
        except OSError:
            return
        print(f"失败现场已保存：{self.args.artifacts.resolve()}", file=sys.stderr)
        try:
            self.device.screenshot(str(self.args.artifacts / "failure.png"))
        except Exception:
            pass
        try:
            (self.args.artifacts / "failure.xml").write_text(
                self.device.dump_hierarchy(), encoding="utf-8"
            )
        except Exception:
            pass

    def point(self, group: str, price_key: str | None = None) -> tuple[int, int]:
        value = self.points[group]
        if price_key is not None:
            value = value[price_key]
        return int(value[0]), int(value[1])

    def sale_ready_selector(self) -> object:
        if self.args.selection_mode == 1:
            return self.device(resourceId=CONFIRM_RESOURCE, clickable=True)
        if self.args.selection_mode == 2:
            return self.device(resourceId=PRICE_LAYOUT_RESOURCE)
        return self.device(resourceId=SKU_RESOURCE)

    @staticmethod
    def white_text_mask(image: Image.Image) -> set[int]:
        """Return near-white pixels used by the fixed bottom-button label."""
        pixels = image.convert("RGB").get_flattened_data()
        return {
            index
            for index, (red, green, blue) in enumerate(pixels)
            if min(red, green, blue) > 215
            and max(red, green, blue) - min(red, green, blue) < 32
        }

    def sale_button_similarity(self, sale_wait: dict[str, object]) -> float:
        roi_value = sale_wait.get("button_text_roi", [620, 3000, 1290, 3165])
        roi = tuple(int(value) for value in roi_value)
        if len(roi) != 4:
            raise ValueError("sale_wait.button_text_roi 必须包含 4 个整数")

        if self.sale_ready_mask is None:
            reference_path = Path(
                str(
                    sale_wait.get(
                        "ready_reference",
                        "artifacts/li-ronghao-1080-retest/01-detail.png",
                    )
                )
            )
            if not reference_path.is_file():
                raise FileNotFoundError(f"开售按钮参考图不存在：{reference_path}")
            with Image.open(reference_path) as reference:
                self.sale_ready_mask = self.white_text_mask(reference.crop(roi))

        current = self.device.screenshot().crop(roi)
        current_mask = self.white_text_mask(current)
        union = current_mask | self.sale_ready_mask
        if not union:
            return 0.0
        return len(current_mask & self.sale_ready_mask) / len(union)

    def wait_for_sale(self) -> str:
        """Refresh the detail page until the purchase entry actually opens."""
        purchase = self.device(resourceId=PURCHASE_RESOURCE)
        if not purchase.exists(timeout=0.2):
            raise RuntimeError("请先停在目标演唱会详情页")
        self.resolve_purchase_point()

        sale_wait = self.profile.get("sale_wait", {})
        pre_poll_seconds = float(sale_wait.get("pre_poll_seconds", 5.0))
        refresh_settle = float(sale_wait.get("refresh_settle", 0.25))
        probe_timeout = float(sale_wait.get("purchase_probe_timeout", 0.3))
        refresh_start_value = sale_wait.get("refresh_start", [720, 500])
        refresh_end_value = sale_wait.get("refresh_end", [720, 1800])
        refresh_start = (int(refresh_start_value[0]), int(refresh_start_value[1]))
        refresh_end = (int(refresh_end_value[0]), int(refresh_end_value[1]))
        refresh_duration_ms = int(sale_wait.get("refresh_duration_ms", 180))
        ready_threshold = float(sale_wait.get("ready_similarity_threshold", 0.55))

        deadline = time.perf_counter() + self.args.sale_wait_timeout
        ready = self.sale_ready_selector()
        while time.perf_counter() < deadline:
            if self.args.sale_time_value is not None:
                seconds_to_sale = self.seconds_to_sale()
                if seconds_to_sale > pre_poll_seconds:
                    time.sleep(min(1.0, seconds_to_sale - pre_poll_seconds))
                    continue

            # The visible label is canvas-rendered and absent from the UI tree.
            # Match only its fixed bottom-button text region against a known
            # on-sale reference, then make the successful detection's first tap
            # the real purchase tap.
            similarity = self.sale_button_similarity(sale_wait)
            if similarity >= ready_threshold:
                self.mark("sale_opened")
                self.adb_taps(self.purchase_point)
                self.mark("detail_clicked")
                if ready.exists(timeout=probe_timeout):
                    self.mark("ticket_panel")
                    return "sku"
                raise TimeoutError(
                    "已识别到立即预订，但点击后票档页未就绪"
                )

            self.adb_swipe(refresh_start, refresh_end, refresh_duration_ms)
            self.refresh_count += 1
            time.sleep(max(refresh_settle, self.args.refresh_interval))

        raise TimeoutError(
            f"等待开售超时：已刷新 {self.refresh_count} 次"
        )

    def wait_for_sale_fast(self) -> str:
        """Wait for the countdown node to disappear, with debounce and timer fallback."""
        purchase = self.device(resourceId=PURCHASE_RESOURCE)
        if not purchase.exists(timeout=0.2):
            raise RuntimeError("请先停在目标演唱会详情页")
        self.resolve_purchase_point()
        if self.args.sale_time_value is None:
            raise ValueError("--fast 必须提供 --sale-time 作为定时器兜底")

        page_sale_time = self.device(resourceId=SALE_TIME_RESOURCE)
        if not page_sale_time.exists(timeout=min(1.0, self.args.timeout)):
            raise RuntimeError("未检测到页面开售时间，请确认停在预约倒计时详情页")
        page_sale_time_text = str(page_sale_time.get_text() or "").strip()
        validate_page_sale_time(page_sale_time_text, self.args.sale_time_value)

        sale_wait = self.profile.get("sale_wait", {})
        selector = sale_wait.get("selector", {})
        if not isinstance(selector, dict):
            raise ValueError("sale_wait.selector 必须是 JSON 对象")
        resource_id = str(
            selector.get("resource_id", "cn.damai:id/id_project_count_down_layout")
        )
        confirm_count = max(1, min(5, int(selector.get("confirm_count", 2))))
        poll_interval = max(0.01, float(selector.get("poll_interval_s", 0.06)))
        refresh_interval = max(0.1, float(selector.get("refresh_interval_s", 10.0)))
        refresh_stop_at = max(0.0, float(selector.get("refresh_stop_at_s", 2.0)))
        fallback_delay = max(0, int(selector.get("t_fallback_ms", 300))) / 1000.0
        # Ignore transient selector misses well before the known sale time.
        # The countdown view can briefly unmount during its own redraw.
        signal_accept_before = 0.0
        refresh_settle = max(0.0, float(sale_wait.get("refresh_settle", 0.25)))
        refresh_start_value = sale_wait.get("refresh_start", [720, 500])
        refresh_end_value = sale_wait.get("refresh_end", [720, 1800])
        refresh_start = (int(refresh_start_value[0]), int(refresh_start_value[1]))
        refresh_end = (int(refresh_end_value[0]), int(refresh_end_value[1]))
        refresh_duration_ms = int(sale_wait.get("refresh_duration_ms", 180))

        count_down = self.device(resourceId=resource_id)

        # Establish the not-yet-on-sale baseline first. Without this transition,
        # an incorrect or half-rendered page would look exactly like "sale open".
        baseline_hits = 0
        baseline_deadline = time.perf_counter() + min(3.0, self.args.timeout)
        while time.perf_counter() < baseline_deadline:
            if count_down.exists(timeout=0):
                self.countdown_last_seen_to_sale_ms = round(
                    self.seconds_to_sale() * 1000,
                    3,
                )
                baseline_hits += 1
                if baseline_hits >= 3:
                    break
            else:
                baseline_hits = 0
            time.sleep(poll_interval)
        else:
            raise RuntimeError("未检测到倒计时区域（可能已开售或不在倒计时页）")

        seconds_to_sale = self.seconds_to_sale()
        fallback_at = time.perf_counter() + seconds_until_timer(
            seconds_to_sale,
            fallback_delay,
        )

        gate = CountdownSignalGate(confirm_count=confirm_count)
        trigger: str | None = None
        last_refresh = time.perf_counter()
        refresh_cooldown_until = 0.0
        deadline = time.perf_counter() + self.args.sale_wait_timeout
        while time.perf_counter() < deadline:
            now = time.perf_counter()
            seconds_to_sale = self.seconds_to_sale()
            # The timer is intentionally authoritative. At its deadline, click
            # immediately without waiting for another selector probe.
            if now >= fallback_at:
                trigger = "timer"
                break

            signal_allowed = (
                seconds_to_sale <= signal_accept_before
            )
            should_probe = (
                now >= refresh_cooldown_until
                and (not gate.armed or signal_allowed)
            )
            if should_probe:
                count_down_present = count_down.exists(timeout=0)
                # A selector IPC call may straddle the timer deadline. The
                # timer still wins and no additional signal confirmation runs.
                if time.perf_counter() >= fallback_at:
                    trigger = "timer"
                    break
                if count_down_present:
                    self.countdown_last_seen_to_sale_ms = round(
                        seconds_to_sale * 1000,
                        3,
                    )
                if gate.observe(count_down_present, now, signal_allowed):
                    trigger = "signal"
                    break

            should_refresh = now - last_refresh >= refresh_interval
            should_refresh = should_refresh and seconds_to_sale > refresh_stop_at
            if should_refresh and now >= refresh_cooldown_until:
                self.adb_swipe(refresh_start, refresh_end, refresh_duration_ms)
                self.refresh_count += 1
                gate.disarm()
                # A pull-to-refresh temporarily unmounts the node; exclude that window.
                refresh_cooldown_until = time.perf_counter() + refresh_settle
                last_refresh = time.perf_counter()
                self.last_refresh_to_sale_ms = round(
                    self.seconds_to_sale() * 1000,
                    3,
                )

            time.sleep(poll_interval)
        else:
            raise TimeoutError(f"等待开售超时：已刷新 {self.refresh_count} 次")

        trigger_at = time.perf_counter()
        self.sale_trigger = trigger
        self.countdown_rearm_count = gate.rearm_count
        self.countdown_armed_at_trigger = gate.armed
        if gate.missing_started_at is not None:
            self.countdown_missing_duration_ms = round(
                (trigger_at - gate.missing_started_at) * 1000,
                3,
            )
        self.mark("sale_opened")
        if self.args.sale_time_value is not None:
            self.sale_to_purchase_dispatch_ms = round(
                (self.now() - self.args.sale_time_value).total_seconds() * 1000,
                3,
            )
        self.adb_taps(self.purchase_point)
        if self.args.sale_time_value is not None:
            self.sale_to_purchase_complete_ms = round(
                (self.now() - self.args.sale_time_value).total_seconds() * 1000,
                3,
            )
        self.mark("detail_clicked")
        ready = self.sale_ready_selector()
        ready_deadline = time.perf_counter() + self.args.timeout
        next_purchase_retry = time.perf_counter() + PURCHASE_RETRY_INTERVAL_S
        while time.perf_counter() < ready_deadline:
            if ready.exists(timeout=0):
                self.mark("ticket_panel")
                return "sku"
            now = time.perf_counter()
            if now >= next_purchase_retry and purchase.exists(timeout=0):
                self.adb_taps(self.purchase_point)
                next_purchase_retry = (
                    time.perf_counter() + PURCHASE_RETRY_INTERVAL_S
                )
            time.sleep(0.003)
        raise TimeoutError(
            f"开售触发后票档页未就绪（trigger={self.sale_trigger}）"
        )

    def open_ticket_panel(self) -> str:
        purchase = self.device(resourceId=PURCHASE_RESOURCE)
        if not purchase.exists(timeout=0.15):
            raise RuntimeError("请先停在目标演唱会详情页")
        self.resolve_purchase_point()
        self.adb_taps(self.purchase_point)
        self.mark("detail_clicked")

        # In mode 1 the reserved session and price are already selected. The
        # Confirm button is the only readiness signal needed before continuing.
        if self.args.selection_mode == 1:
            self.wait_for_confirm_button()
            self.mark("ticket_panel")
            return "sku"

        # In mode 2 the replacement price grid and Confirm button mount
        # together. Use the price layout as the single readiness signal and
        # avoid the generic SKU/order checks on this latency-critical path.
        if self.args.selection_mode == 2:
            self.wait_for(
                lambda: self.device(resourceId=PRICE_LAYOUT_RESOURCE).exists(
                    timeout=0
                ),
                "预约场次的替代票价列表",
                timeout=2,
            )
            self.mark("ticket_panel")
            return "sku"

        self.wait_for(
            lambda: self.device(resourceId=SKU_RESOURCE).exists(timeout=0)
            or self.device(resourceId=ORDER_TITLE_RESOURCE).exists(timeout=0),
            "票档页或确认购买页",
        )
        if self.device(resourceId=ORDER_TITLE_RESOURCE).exists(timeout=0):
            self.mark("order_page_direct")
            self.mark("order_page")
            return "order"
        self.mark("ticket_panel")
        return "sku"

    def wait_for_confirm_button(self) -> None:
        confirm = self.device(resourceId=CONFIRM_RESOURCE, clickable=True)
        self.wait_for(
            lambda: confirm.exists(timeout=0),
            "可点击的票档确认按钮",
        )

    def select_mode_1(self) -> str | None:
        """Reservation exists and its saved price is still available.

        返回 None 表示已点「确认」进入下单页；返回 "waitlist_clicked" 表示
        票档页售罄且已按授权点了官方「付款候补」。
        """
        deadline = time.perf_counter() + self.args.timeout
        confirm = self.device(resourceId=CONFIRM_RESOURCE, clickable=True)
        while time.perf_counter() < deadline:
            if confirm.exists(timeout=0):
                self.adb_click_node(confirm)
                self.mark("confirm_clicked")
                return None
            if self.waitlist_container() is not None and self.handle_waitlist():
                return "waitlist_clicked"
            time.sleep(0.005)
        raise TimeoutError("可点击的票档确认按钮（或官方候补入口）")

    def replacement_price_point(self) -> tuple[int, int]:
        for group in ("replacement_prices", "expanded_prices", "prices"):
            values = self.points.get(group, {})
            if self.price_key in values:
                return int(values[self.price_key][0]), int(values[self.price_key][1])
        raise ValueError(f"模式 2 没有 {self.price_key} 元替代票价坐标")

    def select_mode_2(self) -> None:
        """Reservation exists, but its saved price sold out; choose replacement."""
        # The container and Confirm button may be exposed before the replacement
        # price grid has finished its entrance layout. Treat price_layout_settle
        # as a minimum detail-click-to-price-tap time instead of blindly sleeping
        # the full value after the UI probes, so time already spent waiting for
        # the controls counts toward stabilization.
        detail_clicked_at = self.event_times.get("detail_clicked")
        if detail_clicked_at is None:
            raise RuntimeError("缺少购票入口点击时间")
        earliest_price_tap = detail_clicked_at + float(
            self.delays.get("price_layout_settle", 0.0)
        )
        remaining = earliest_price_tap - time.perf_counter()
        if remaining > 0:
            time.sleep(remaining)

        self.adb_taps(
            self.replacement_price_point(),
            self.point("confirm"),
            between_delay=float(self.delays.get("replacement_price_to_confirm", 0.1)),
        )
        self.mark("replacement_price_and_confirm_clicked")

    def select_mode_3(self) -> None:
        """No reservation; select the configured session and moving price."""
        session_index = int(self.profile.get("session_index", 1))
        session_item = self.device(
            resourceId=SESSION_ITEM_RESOURCE, instance=session_index
        )
        self.wait_for(
            lambda: session_item.exists(timeout=0),
            "第二场控件",
            timeout=2,
        )
        # Match the proven standalone path. This count call confirms that the
        # complete session collection has mounted before the calibrated tap.
        session_count = self.device(resourceId=SESSION_ITEM_RESOURCE).count
        if session_count <= session_index:
            raise RuntimeError(
                f"页面只有 {session_count} 个场次，无法选择第 {session_index + 1} 场"
            )
        time.sleep(float(self.delays.get("session_control_settle", 0.02)))
        self.adb_taps(self.point("session"))
        session_done = time.perf_counter()
        self.mark("session_clicked")

        session_to_price = float(
            self.delays.get("session_to_moving_price", 0.15)
        )
        remaining = session_done + session_to_price - time.perf_counter()
        if remaining > 0:
            time.sleep(remaining)
        self.adb_taps(
            self.point("moving_prices", self.price_key),
            self.point("confirm"),
            between_delay=float(self.delays.get("price_to_confirm", 0.1)),
        )
        self.mark("fixed_price_and_confirm_clicked")

    def enter_order_page(self) -> None:
        self.wait_for(
            lambda: self.device(resourceId=ORDER_TITLE_RESOURCE).exists(timeout=0),
            "确认购买页",
        )
        self.mark("order_page")

    def handle_waitlist(self) -> bool:
        """点击官方「付款候补」入口。仅在 --enable-waitlist 显式授权时执行，
        全程只点一次；可能出现的候补协议确认弹窗属于登记流程（非支付）。

        9.0.40 的候补容器内并排放着「缺货登记」和「付款候补」，容器中心正好
        落在两者交界。只有右侧「付款候补」真实存在时才点击；只剩容器时说明
        该场次连候补都满了，只记录状态，绝不盲点容器中心。
        """
        if not self.args.enable_waitlist or self.waitlist_clicked:
            return False
        pay = self.device(resourceId=WAITLIST_PAY_RESOURCE)
        if not pay.exists(timeout=0):
            if self.waitlist_container() is not None:
                self.waitlist_full_seen = True
            return False
        self.adb_click_node(pay)
        time.sleep(0.6)
        agreement = self.device(resourceId=RETRY_RESOURCE, clickable=True)
        if agreement.exists(timeout=0):
            self.adb_click_node(agreement)
        self.waitlist_clicked = True
        self.mark("waitlist_clicked")
        return True

    def submit_order(self) -> None:
        def submit_ready() -> bool:
            # 防连点遮罩可见时点击会被吞，等它随页面就绪一起消失。
            if self.fast_click_blocked():
                return False
            return self.find_submit_node() is not None

        self.wait_for(submit_ready, "提交按钮（DinamicX 动态节点）")
        node = self.find_submit_node()
        if node is None:
            raise TimeoutError("提交按钮在就绪后消失")
        self.submit_strategy = self.click_submit(node)
        self.submit_attempts += 1
        self.last_submit_click_at = time.perf_counter()
        self.mark("submitted")

    def waitlist_result(
        self, clicked: bool, unavailable: bool = False
    ) -> dict[str, object]:
        self.mark("waitlist")
        return {
            "status": (
                "waitlist_unavailable_no_pay_button"
                if unavailable
                else "waitlist_registered_no_payment"
                if clicked
                else "waitlist_available_not_authorized"
            ),
            "selection_mode": self.args.selection_mode,
            "selection_mode_name": MODE_NAMES[self.args.selection_mode],
            "elapsed_to_waitlist_seconds": self.timings.get("waitlist", 0),
            "timings": self.timings,
            "refresh_count": self.refresh_count,
            "sale_trigger": self.sale_trigger,
            "queue_hits": self.queue_hits,
            "restock_loops": self.restock_loops,
            "waitlist_clicked": clicked,
            "waitlist_full_seen": self.waitlist_full_seen,
            "damai_version": self.app_version,
            "device_model": self.device_model,
            "device_screen": list(self.device_screen),
            "android_sdk": self.device_sdk,
            "purchase_point": list(self.purchase_point),
            "clock_offset_ms": round(self.clock_offset_s * 1000, 1),
            "security_prompt_seen": self.security_prompt_seen,
            "artifacts": str(self.args.artifacts.resolve()),
            "safety": "official waitlist only; alipay pay button not clicked",
        }

    def payment_result(self) -> dict[str, object]:
        self.mark("payment_page")
        sale_detection_to_purchase_complete_ms = None
        if "sale_opened" in self.event_times and "detail_clicked" in self.event_times:
            sale_detection_to_purchase_complete_ms = round(
                (
                    self.event_times["detail_clicked"]
                    - self.event_times["sale_opened"]
                )
                * 1000,
                3,
            )
        return {
            "status": "payment_page_reached_no_payment_clicked",
            "selection_mode": self.args.selection_mode,
            "selection_mode_name": MODE_NAMES[self.args.selection_mode],
            "elapsed_to_payment_seconds": self.timings["payment_page"],
            "timings": self.timings,
            "refresh_count": self.refresh_count,
            "sale_trigger": self.sale_trigger,
            "sale_to_purchase_dispatch_ms": self.sale_to_purchase_dispatch_ms,
            "sale_to_purchase_complete_ms": self.sale_to_purchase_complete_ms,
            "countdown_rearm_count": self.countdown_rearm_count,
            "countdown_last_seen_to_sale_ms": self.countdown_last_seen_to_sale_ms,
            "countdown_missing_duration_ms": self.countdown_missing_duration_ms,
            "last_refresh_to_sale_ms": self.last_refresh_to_sale_ms,
            "countdown_armed_at_trigger": self.countdown_armed_at_trigger,
            "sale_detection_to_purchase_complete_ms": (
                sale_detection_to_purchase_complete_ms
            ),
            "submit_attempts": self.submit_attempts,
            "retry_attempts": self.retry_attempts,
            "submit_strategy": self.submit_strategy,
            "structure_fallbacks": self.structure_fallbacks,
            "queue_hits": self.queue_hits,
            "restock_loops": self.restock_loops,
            "waitlist_clicked": self.waitlist_clicked,
            "waitlist_full_seen": self.waitlist_full_seen,
            "damai_version": self.app_version,
            "device_model": self.device_model,
            "device_screen": list(self.device_screen),
            "android_sdk": self.device_sdk,
            "purchase_point": list(self.purchase_point),
            "clock_offset_ms": round(self.clock_offset_s * 1000, 1),
            "security_prompt_seen": self.security_prompt_seen,
            "artifacts": str(self.args.artifacts.resolve()),
            "safety": "alipay_pay_button_not_clicked",
        }

    def wait_for_alipay_mode_1(self) -> dict[str, object]:
        """Continue → Submit 重试直到支付宝前台；排队页只等不操作。

        queue_timeout 后若开启回流监控，则继续留在原地循环：被踢回票档页
        就重点「确认」，下单页重新出现提交按钮就重点——不返回、不搜索。
        售罄出现官方候补区时按 --enable-waitlist 决定是否点「付款候补」。
        提交按钮点击被遮罩/动画吞掉时，会按 SUBMIT_RETRY_INTERVAL_S 限频重点。
        """
        deadline = time.perf_counter() + self.args.queue_timeout
        restock_deadline = deadline + max(0.0, self.args.restock_watch_seconds)
        retry = self.device(resourceId=RETRY_RESOURCE, clickable=True)
        pending = self.device(packageName=DAMAI_PACKAGE, text="去支付")
        confirm = self.device(resourceId=CONFIRM_RESOURCE, clickable=True)
        phase = "await_result"
        in_restock = False
        waitlist_seen_at_end = False

        while True:
            now = time.perf_counter()
            if not in_restock and now >= deadline:
                if self.args.restock_watch_seconds > 0:
                    in_restock = True
                    self.mark("restock_watch_start")
                else:
                    break
            if in_restock and now >= restock_deadline:
                break

            current = self.device.app_current()
            self.guard_security_prompt(current)
            if current.get("package") == ALIPAY_PACKAGE:
                return self.payment_result()

            # 排队限流页最高优先级：只等待，任何点击都可能把队列弄丢。
            if self.queue_page_visible():
                self.queue_hits += 1
                time.sleep(0.1)
                continue

            # 候补区出现（票档页售罄态）：授权则登记付款候补；否则继续等回流。
            if self.waitlist_container() is not None:
                waitlist_seen_at_end = True
                if self.handle_waitlist():
                    return self.waitlist_result(True)
                time.sleep(0.1)
                continue

            retry_visible = retry.exists(timeout=0)
            if retry_visible:
                if phase == "await_result":
                    self.adb_click_node(retry)
                    self.retry_attempts += 1
                    phase = "wait_retry_close"
                time.sleep(0.003)
                continue

            if phase == "wait_retry_close":
                phase = "ready_to_submit"

            # 回流/被踢回票档页：重点确认重新进入下单页，并武装提交。
            if confirm.exists(timeout=0):
                self.adb_click_node(confirm)
                self.restock_loops += 1
                phase = "ready_to_submit"
                time.sleep(0.05)
                continue

            # 提交按钮还在、防连点遮罩已消失，说明上一次提交点击被动画或
            # 遮罩吞掉了；按限频重点，而不是在 await_result 里空等到超时。
            if (
                not self.fast_click_blocked()
                and time.perf_counter() - self.last_submit_click_at
                >= SUBMIT_RETRY_INTERVAL_S
            ):
                node = self.find_submit_node()
                if node is not None:
                    self.submit_strategy = self.click_submit(node)
                    self.submit_attempts += 1
                    self.last_submit_click_at = time.perf_counter()
                    if in_restock:
                        self.restock_loops += 1
                    phase = "await_result"
                    continue

            if pending.exists(timeout=0):
                self.adb_click_node(pending)
            time.sleep(0.003)

        if self.waitlist_full_seen:
            return self.waitlist_result(False, unavailable=True)
        if waitlist_seen_at_end:
            return self.waitlist_result(False)
        raise TimeoutError(
            "模式 1 重试后未在限定时间内到达支付宝收银台："
            f"提交 {self.submit_attempts} 次，继续尝试 {self.retry_attempts} 次，"
            f"排队命中 {self.queue_hits} 次，回流动作 {self.restock_loops} 次"
        )

    def wait_for_alipay(self) -> dict[str, object]:
        if self.args.selection_mode == 1:
            return self.wait_for_alipay_mode_1()

        deadline = time.perf_counter() + self.args.queue_timeout
        restock_deadline = deadline + max(0.0, self.args.restock_watch_seconds)
        in_restock = False
        while True:
            now = time.perf_counter()
            if not in_restock and now >= deadline:
                if self.args.restock_watch_seconds > 0:
                    in_restock = True
                    self.mark("restock_watch_start")
                else:
                    break
            if in_restock and now >= restock_deadline:
                break
            current = self.device.app_current()
            self.guard_security_prompt(current)
            if current.get("package") == ALIPAY_PACKAGE:
                return self.payment_result()
            if self.queue_page_visible():
                self.queue_hits += 1
                time.sleep(0.1)
                continue
            if self.waitlist_container() is not None and self.handle_waitlist():
                return self.waitlist_result(True)
            retry = self.device(resourceId=RETRY_RESOURCE)
            if retry.exists(timeout=0):
                self.adb_click_node(retry)
                time.sleep(0.05)
                continue
            confirm = self.device(resourceId=CONFIRM_RESOURCE, clickable=True)
            if confirm.exists(timeout=0):
                self.adb_click_node(confirm)
                self.restock_loops += 1
                time.sleep(0.05)
                continue
            # 与模式 1 一致：提交按钮还在且遮罩已消失时，按限频重点。
            if (
                not self.fast_click_blocked()
                and time.perf_counter() - self.last_submit_click_at
                >= SUBMIT_RETRY_INTERVAL_S
            ):
                node = self.find_submit_node()
                if node is not None:
                    self.submit_strategy = self.click_submit(node)
                    self.submit_attempts += 1
                    self.last_submit_click_at = time.perf_counter()
                    continue
            pending = self.device(packageName=DAMAI_PACKAGE, text="去支付")
            if pending.exists(timeout=0):
                self.adb_click_node(pending)
            time.sleep(0.01)
        raise TimeoutError(
            "立即提交后未在限定时间内到达支付宝收银台："
            f"排队命中 {self.queue_hits} 次，回流动作 {self.restock_loops} 次"
        )

    def run(self) -> dict[str, object]:
        self.started = time.perf_counter()
        try:
            state = (
                self.wait_for_sale_fast()
                if self.args.fast
                else self.wait_for_sale()
                if self.args.wait_for_sale
                else self.open_ticket_panel()
            )
            if state != "order":
                if self.args.selection_mode == 1:
                    if self.select_mode_1() == "waitlist_clicked":
                        return self.waitlist_result(True)
                elif self.args.selection_mode == 2:
                    self.select_mode_2()
                else:
                    self.select_mode_3()
                self.enter_order_page()

            if self.args.stop_before_submit:
                return {
                    "status": "stopped_on_order_page_before_submit",
                    "selection_mode": self.args.selection_mode,
                    "selection_mode_name": MODE_NAMES[self.args.selection_mode],
                    "target_price": self.target_price,
                    "elapsed_to_order_page_seconds": self.timings.get("order_page", 0),
                    "timings": self.timings,
                    "refresh_count": self.refresh_count,
                    "sale_trigger": self.sale_trigger,
                    "countdown_rearm_count": self.countdown_rearm_count,
                    "countdown_last_seen_to_sale_ms": (
                        self.countdown_last_seen_to_sale_ms
                    ),
                    "countdown_missing_duration_ms": (
                        self.countdown_missing_duration_ms
                    ),
                    "last_refresh_to_sale_ms": self.last_refresh_to_sale_ms,
                    "countdown_armed_at_trigger": self.countdown_armed_at_trigger,
                    "queue_hits": self.queue_hits,
                    "artifacts": str(self.args.artifacts.resolve()),
                    "safety": "immediate_submit_not_clicked; alipay_not_opened",
                }

            self.submit_order()
            return self.wait_for_alipay()
        finally:
            self.close()


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = parse_args()
    # NTP 偏差直接参与开售比较，避免电脑时钟偏慢导致整体推迟。
    args.clock_offset_s = check_clock(getattr(args, "sale_time_value", None))
    flow = None
    try:
        flow = CheckoutFlow(args)
        result = flow.run()
    except BaseException as exc:
        if flow is not None:
            flow.dump_failure(exc)
        raise
    try:
        (args.artifacts / "result.json").write_text(
            json.dumps(result, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
    except OSError:
        pass
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
