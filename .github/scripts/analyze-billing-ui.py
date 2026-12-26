#!/usr/bin/env python3
"""Validate rendered UI evidence and locate Billing's non-transactional back control."""

import argparse
import hashlib
import json
import re
import struct
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
BOUNDS_PATTERN = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


class AnalysisError(ValueError):
    pass


def parse_bounds(value):
    match = BOUNDS_PATTERN.fullmatch(value or "")
    if not match:
        return None
    return tuple(int(part) for part in match.groups())


def analyze_ui(hierarchy_path, screenshot_path, expected_package):
    hierarchy_path = Path(hierarchy_path)
    screenshot_path = Path(screenshot_path)
    try:
        root = ET.parse(hierarchy_path).getroot()
    except (OSError, ET.ParseError) as failure:
        raise AnalysisError(f"Could not parse UI hierarchy: {failure}") from failure

    try:
        screenshot = screenshot_path.read_bytes()
    except OSError as failure:
        raise AnalysisError(f"Could not read UI screenshot: {failure}") from failure
    if len(screenshot) < 24 or not screenshot.startswith(PNG_SIGNATURE):
        raise AnalysisError("UI screenshot is not a valid PNG header")
    screen_width, screen_height = struct.unpack(">II", screenshot[16:24])
    if screen_width == 0 or screen_height == 0:
        raise AnalysisError("UI screenshot has invalid dimensions")

    visible_nodes = []
    visible_text = set()
    back_control = None
    expected_back_id = f"{expected_package}:id/backButton"
    for node in root.iter("node"):
        bounds = parse_bounds(node.attrib.get("bounds"))
        if bounds is None:
            continue
        left, top, right, bottom = bounds
        if not (0 <= left < right <= screen_width and 0 <= top < bottom <= screen_height):
            continue
        visible_nodes.append(node)
        for attribute in ("text", "content-desc"):
            label = node.attrib.get(attribute, "").strip()
            if label:
                visible_text.add(label)
        if (node.attrib.get("resource-id") == expected_back_id
                and node.attrib.get("clickable") == "true"
                and node.attrib.get("enabled") == "true"):
            back_control = {"resourceId": expected_back_id, "bounds": list(bounds)}

    if not visible_nodes:
        raise AnalysisError("UI hierarchy contains no on-screen nodes")
    if "Free" not in visible_text:
        raise AnalysisError("Billing free-state text is not visible")
    if back_control is None:
        raise AnalysisError("The known safe back button is not visible and clickable")

    left, top, right, bottom = back_control["bounds"]
    back_control["tapX"] = (left + right) // 2
    back_control["tapY"] = (top + bottom) // 2
    return {
        "schemaVersion": 1,
        "package": expected_package,
        "screenWidth": screen_width,
        "screenHeight": screen_height,
        "visibleUiNodeCount": len(visible_nodes),
        "visibleTextLabels": sorted(visible_text),
        "safeBackControl": back_control,
        "screenshotSizeBytes": len(screenshot),
        "screenshotSha256": hashlib.sha256(screenshot).hexdigest(),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hierarchy", type=Path, required=True)
    parser.add_argument("--screenshot", type=Path, required=True)
    parser.add_argument("--package", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        report = analyze_ui(args.hierarchy, args.screenshot, args.package)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        back_control = report["safeBackControl"]
        print("\t".join(str(value) for value in (
            report["visibleUiNodeCount"], report["screenWidth"], report["screenHeight"],
            back_control["tapX"], back_control["tapY"])))
    except AnalysisError as failure:
        print(f"Billing UI analysis failed: {failure}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())