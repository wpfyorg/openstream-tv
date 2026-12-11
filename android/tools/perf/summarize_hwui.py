#!/usr/bin/env python3
"""Emit only aggregate frame counts/times from one QA app's dumpsys gfxinfo summary."""

import json
import re
import sys

PACKAGE = "org.wpfy.openstreamtv.nativeqa"
HEADER = re.compile(r"^\s*\*\* Graphics info for pid \d+ \[([^\]]+)\] \*\*\s*$", re.M)


def summarize(report):
    if HEADER.findall(report) != [PACKAGE]:
        raise ValueError("Expected exactly one isolated QA app process.")
    report = report[HEADER.search(report).end():]

    def number(pattern):
        match = re.search(r"^\s*" + pattern, report, re.M)
        return int(match[1]) if match else None

    frames = number(r"Total frames rendered:\s*(\d+)\b")
    janky = number(r"Janky frames:\s*(\d+)\b")
    if frames is None or janky is None or janky > frames:
        raise ValueError("No comparable frame window: counters are missing or inconsistent.")
    if frames == 0:
        return {"rendered_frames": 0, "janky_frames": 0}  # idle; no distribution or rate exists
    result = {
        "rendered_frames": frames, "janky_frames": janky,
        "janky_percent": round(100 * janky / frames, 2),
    }
    for percentile in (50, 90, 95, 99):
        ms = number(rf"{percentile}th percentile:\s*(\d+)ms\b")
        if ms is not None:
            result[f"p{percentile}_ms"] = ms
    for key, label in (
        ("slow_ui_thread_events", "Number Slow UI thread"),
        ("slow_bitmap_upload_events", "Number Slow bitmap uploads"),
        ("missed_vsync_events", "Number Missed Vsync"),
    ):
        count = number(re.escape(label) + r":\s*(\d+)\b")
        if count is not None:
            result[key] = count
    return result


if __name__ == "__main__":
    try:
        print(json.dumps(summarize(sys.stdin.read()), sort_keys=True))
    except ValueError as err:
        sys.exit(str(err))
