#!/usr/bin/env python3
"""Reject credential forms in archived evidence without printing matched values."""
import argparse
from pathlib import Path
import re
from urllib.parse import unquote


KEY = r"(?:password|passwd|secret|(?:access[-_]?|refresh[-_]?)?token|api[-_]?key|auth|uuid|private[-_]?key|public[-_]?key|short[-_]?id)"
PATTERNS = (
    ("quoted credential", re.compile(
        r"[\"']" + KEY + r"[\"']\s*:\s*[\"']([^\"'\r\n]+)[\"']", re.I)),
    ("credential parameter", re.compile(
        r"(?<![a-z0-9_])" + KEY + r"\s*=\s*([^&\s\"'<>\x60]+)", re.I)),
    ("node link", re.compile(
        r"\b(?:ss|ssr|vmess|vless|trojan|hysteria2?|hy2|tuic|wireguard|wg|naive(?:\+https?)?|socks5?)://([a-z0-9][^\s\"'<>\x60]+)", re.I)),
)


def placeholder(value):
    return (not value.strip(" *._-") or value.startswith(("<", "$" + "{")) or
            value.lower() in {"redacted", "masked", "uuid@host?...", "uuid@"})


def findings(path):
    text = Path(path).read_bytes().decode("utf-8", errors="replace")
    # Inspect raw logs and escaped JSON / percent-encoded URL layers.
    seen = set()
    for _ in range(5):
        for kind, pattern in PATTERNS:
            for match in pattern.finditer(text):
                if not placeholder(match.group(1)):
                    seen.add((text.count("\n", 0, match.start()) + 1, kind))
        decoded = unquote(text)
        decoded = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m[1], 16)), decoded)
        decoded = decoded.replace(chr(92) + chr(34), chr(34))
        if decoded == text:
            break
        text = decoded
    return sorted(seen)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("targets", nargs="+")
    args = parser.parse_args()
    failed = False
    for target in args.targets:
        root = Path(target)
        paths = sorted(root.rglob("*")) if root.is_dir() else [root]
        for path in paths:
            if not path.is_file() or set(path.parts) & {".git", ".gradle", "build"}:
                continue
            for line, kind in findings(path):
                print(f"evidence-redaction: {path}:{line}: {kind} [redacted]")
                failed = True
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
