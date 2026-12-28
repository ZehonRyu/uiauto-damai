from __future__ import annotations

import argparse
import json
import re
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

import uiautomator2 as u2


PURCHASE_RESOURCE = "cn.damai:id/trade_project_detail_purchase_status_bar_container_fl"
COUNTDOWN_RESOURCE = "cn.damai:id/id_project_count_down_layout"

PROFILE_NAME_PATTERN = re.compile(
    r"^[a-z]+(?:_[a-z]+)*_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}_mode[123]\.json$"
)

# Coordinate groups scaled by screen ratio; purchase is probed live instead.
SCALED_POINT_KEYS = ("confirm", "session")
SCALED_PRICE_GROUPS = ("replacement_prices", "expanded_prices", "prices", "moving_prices")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Calibrate a Damai profile for the connected device: probe the "
            "purchase entry live and scale the remaining coordinates."
        )
    )
    parser.add_argument("--serial", required=True, help="ADB device serial")
    parser.add_argument("--base", type=Path, required=True, help="Source profile JSON")
    parser.add_argument("--output", type=Path, required=True, help="New profile JSON")
    parser.add_argument(
        "--artifacts",
        type=Path,
        default=Path("artifacts"),
        help="Directory for the verification screenshot and hierarchy",
    )
    return parser.parse_args()


def node_center(bounds: str) -> tuple[int, int]:
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds.strip())
    if match is None:
        raise ValueError(f"无法解析节点 bounds：{bounds!r}")
    left, top, right, bottom = (int(value) for value in match.groups())
    return (left + right) // 2, (top + bottom) // 2


def find_node_center(hierarchy: str, resource_id: str) -> tuple[int, int] | None:
    for node in ET.fromstring(hierarchy).iter("node"):
        if node.attrib.get("resource-id", "").strip() == resource_id:
            return node_center(node.attrib.get("bounds", ""))
    return None


def scale_value(value: object, ratio_x: float, ratio_y: float) -> object:
    if isinstance(value, (list, tuple)) and len(value) == 2:
        return [round(value[0] * ratio_x), round(value[1] * ratio_y)]
    if isinstance(value, (list, tuple)) and len(value) == 4:
        return [round(value[i] * (ratio_x if i % 2 == 0 else ratio_y)) for i in range(4)]
    if isinstance(value, dict):
        return {key: scale_value(item, ratio_x, ratio_y) for key, item in value.items()}
    return value


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")

    args = parse_args()
    if PROFILE_NAME_PATTERN.fullmatch(args.output.name) is None:
        raise ValueError(
            "输出 profile 必须遵循命名规则："
            "{城市拼音}_{艺人拼音}_{YYYY-MM-DD}_{HH-MM}_mode{N}.json"
        )

    base = json.loads(args.base.read_text(encoding="utf-8"))
    base_size = tuple(base.get("screen_size", [1440, 3200]))

    device = u2.connect(args.serial)
    width, height = device.window_size()
    current = device.app_current()
    if current.get("package") != "cn.damai":
        raise RuntimeError(
            f"当前前台 App 是 {current.get('package')!r}，"
            "请先手动把手机停在大麦目标演唱会详情页"
        )

    args.artifacts.mkdir(parents=True, exist_ok=True)
    screenshot_path = args.artifacts / "calibrate-screen.png"
    hierarchy_path = args.artifacts / "calibrate-hierarchy.xml"
    device.screenshot(str(screenshot_path))
    hierarchy = device.dump_hierarchy(compressed=False, pretty=True)
    hierarchy_path.write_text(hierarchy, encoding="utf-8")

    purchase = find_node_center(hierarchy, PURCHASE_RESOURCE)
    if purchase is None:
        raise RuntimeError(
            "页面上未找到购票入口节点 "
            f"{PURCHASE_RESOURCE}，请确认停在演唱会详情页后重试"
        )
    if not (0 <= purchase[0] < width and 0 <= purchase[1] < height):
        raise RuntimeError(f"购票入口坐标 {purchase} 超出屏幕 {width}×{height}")

    ratio_x, ratio_y = width / base_size[0], height / base_size[1]
    profile = json.loads(json.dumps(base, ensure_ascii=False))
    profile["screen_size"] = [width, height]

    points = profile.setdefault("calibrated_points", {})
    points["purchase"] = [purchase[0], purchase[1]]
    for key in SCALED_POINT_KEYS:
        if key in points:
            points[key] = scale_value(points[key], ratio_x, ratio_y)
    for group in SCALED_PRICE_GROUPS:
        if isinstance(points.get(group), dict):
            points[group] = scale_value(points[group], ratio_x, ratio_y)

    sale_wait = profile.get("sale_wait")
    if isinstance(sale_wait, dict):
        for key in ("refresh_start", "refresh_end", "button_text_roi"):
            if key in sale_wait:
                sale_wait[key] = scale_value(sale_wait[key], ratio_x, ratio_y)

    args.output.write_text(
        json.dumps(profile, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    countdown = find_node_center(hierarchy, COUNTDOWN_RESOURCE)
    scaled_groups = [key for key in SCALED_POINT_KEYS if key in points]
    scaled_groups += [
        group for group in SCALED_PRICE_GROUPS if isinstance(points.get(group), dict)
    ]
    summary = {
        "device_size": [width, height],
        "base_profile_size": list(base_size),
        "ratio": [round(ratio_x, 4), round(ratio_y, 4)],
        "purchase_point_probed": list(purchase),
        "countdown_node_center": list(countdown) if countdown else None,
        "scaled_groups": scaled_groups,
        "output": str(args.output),
        "screenshot": str(screenshot_path.resolve()),
        "hierarchy": str(hierarchy_path.resolve()),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    if scaled_groups:
        print(
            "提示：以下坐标组按屏幕比例缩放，仅作初始值，"
            f"正式使用前需在真实页面上重新校准：{', '.join(scaled_groups)}",
            file=sys.stderr,
        )


if __name__ == "__main__":
    main()
