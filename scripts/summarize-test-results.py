#!/usr/bin/env python3
"""Count actual JUnit cases and bind CI evidence to the checked-out commit."""
import argparse
import json
import subprocess
from pathlib import Path
import xml.etree.ElementTree as ET


def summarize(roots):
    modules = {}
    for root in roots:
        files = sorted(Path(root).rglob("TEST-*.xml"))
        if not files:
            raise ValueError(f"Missing JUnit XML: {root}")
        counts = dict(tests=0, passed=0, failures=0, errors=0, skipped=0)
        for path in files:
            cases = list(ET.parse(path).getroot().iter("testcase"))
            if not cases:
                raise ValueError(f"Empty JUnit report: {path}")
            for case in cases:
                counts["tests"] += 1
                outcome = next((key for key, tag in (("errors", "error"),
                    ("failures", "failure"), ("skipped", "skipped"))
                    if case.find(tag) is not None), "passed")
                counts[outcome] += 1
        modules[str(root)] = counts
    totals = {key: sum(value[key] for value in modules.values())
        for key in ("tests", "passed", "failures", "errors", "skipped")}
    return dict(modules=modules, totals=totals)


def validate_commit(commit):
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if commit != head:
        raise ValueError("Evidence commit must equal the full checked-out HEAD")
    return head


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("roots", nargs="+")
    args = parser.parse_args()
    commit = validate_commit(args.commit)
    report = dict(commit=commit, **summarize(args.roots))
    encoded = json.dumps(report, indent=2) + "\n"
    Path(args.output).write_text(encoded)
    print(encoded, end="")
    return int(report["totals"]["failures"] > 0 or report["totals"]["errors"] > 0)


if __name__ == "__main__":
    raise SystemExit(main())
