#!/usr/bin/env python3
"""Fail when a JUnit suite that must run on this host is missing, empty or skipped.

Suites passed with --warn-skipped depend on optional host features such as a GPU driver. They must still
report results, but a skip only raises a visible workflow warning.
"""

import argparse
import pathlib
import sys
import xml.etree.ElementTree as ET

PRESETS: dict[str, tuple[list[str], list[str]]] = {
    "windows-mpv": (
        [
            "LibMpvPlaybackEngineIntegrationTest",
            "LibMpvLifecycleAndHttpStatusTest",
            "V340RemediationDesktopTest",
            "Wave6ADesktopEngineAndWasapiTest",
            "WindowsSavedRecordingPlayerTest",
        ],
        ["V343DesktopGlReadbackOrientationTest"],
    ),
}


def check_suite(results_dir: pathlib.Path, suite: str) -> tuple[str | None, int]:
    """Return (error, skipped test count) for one suite."""
    reports = sorted(results_dir.glob(f"TEST-*.{suite}.xml"))
    if len(reports) != 1:
        return f"Missing or ambiguous test results for {suite}", 0
    try:
        root = ET.parse(reports[0]).getroot()
        tests = int(root.attrib["tests"])
        skipped = int(root.attrib["skipped"])
    except (ET.ParseError, KeyError, ValueError) as exc:
        return f"Unreadable test results for {suite}: {exc!r}", 0
    if tests == 0:
        return f"No tests ran in {suite}", 0
    return None, skipped


def check_any_executed(results_dir: pathlib.Path) -> tuple[str | None, int, int]:
    """Return (error, executed, skipped) across all TEST-*.xml files in results_dir."""
    reports = sorted(results_dir.glob("TEST-*.xml"))
    tests = 0
    skipped = 0
    for report in reports:
        try:
            root = ET.parse(report).getroot()
            tests += int(root.attrib["tests"])
            skipped += int(root.attrib.get("skipped", "0"))
        except (ET.ParseError, KeyError, ValueError) as exc:
            return f"Unreadable test results in {report}: {exc!r}", 0, 0
    executed = tests - skipped
    if executed < 1:
        return f"No tests executed under {results_dir}", executed, skipped
    return None, executed, skipped


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dirs", type=pathlib.Path, nargs="+")
    parser.add_argument("--require", nargs="+", default=[], metavar="SUITE")
    parser.add_argument("--warn-skipped", nargs="+", default=[], metavar="SUITE")
    parser.add_argument("--preset", choices=sorted(PRESETS), default=None)
    parser.add_argument(
        "--any-executed",
        action="store_true",
        help="Verify each results_dir executed at least one non-skipped test across TEST-*.xml",
    )
    args = parser.parse_args(argv)

    if args.any_executed:
        if args.require or args.warn_skipped or args.preset:
            parser.error("--any-executed cannot be combined with --require, --warn-skipped, or --preset")
        failed = False
        for results_dir in args.results_dirs:
            error, executed, skipped = check_any_executed(results_dir)
            print(f"{results_dir}: {executed} executed, {skipped} skipped")
            if error is not None:
                print(f"::error::{error}")
                failed = True
        return 1 if failed else 0

    if len(args.results_dirs) != 1:
        parser.error("supply exactly one results_dir unless using --any-executed")
    results_dir = args.results_dirs[0]

    required = list(args.require)
    warn_skipped = list(args.warn_skipped)
    if args.preset:
        preset_req, preset_warn = PRESETS[args.preset]
        required.extend(preset_req)
        warn_skipped.extend(preset_warn)

    if not required and not warn_skipped:
        parser.error("name at least one suite or specify --preset / --any-executed")

    failed = False
    for suite in required + warn_skipped:
        error, skipped = check_suite(results_dir, suite)
        if error is None and skipped and suite in required:
            error = f"{skipped} required test(s) skipped in {suite}"
        if error is not None:
            print(f"::error::{error}")
            failed = True
        elif skipped:
            print(f"::warning::{skipped} test(s) skipped in {suite}; this host did not cover them")
        else:
            print(f"{suite}: executed, none skipped")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
