#!/usr/bin/env python3
"""Fail when a JUnit suite that must run on this host is missing, empty or skipped.

Suites passed with --warn-skipped depend on optional host features such as a GPU driver. They must still
report results, but a skip only raises a visible workflow warning.
"""

import argparse
import pathlib
import sys
import xml.etree.ElementTree as ET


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


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dir", type=pathlib.Path)
    parser.add_argument("--require", nargs="+", default=[], metavar="SUITE")
    parser.add_argument("--warn-skipped", nargs="+", default=[], metavar="SUITE")
    args = parser.parse_args(argv)
    if not args.require and not args.warn_skipped:
        parser.error("name at least one suite")

    failed = False
    for suite in args.require + args.warn_skipped:
        error, skipped = check_suite(args.results_dir, suite)
        if error is None and skipped and suite in args.require:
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
