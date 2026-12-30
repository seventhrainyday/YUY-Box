#!/usr/bin/env python3
"""Collect a read-only A1 snapshot into private storage; never decide acceptance."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


REPOSITORY = Path(__file__).resolve().parents[2]


def collect(output, app_log, package, serial=None):
    output = output.resolve()
    if output.is_relative_to(REPOSITORY):
        raise ValueError('Raw evidence must be stored outside the repository')
    if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', package):
        raise ValueError('Invalid package name')
    if not serial:
        raise ValueError('An explicit ADB serial is required')
    data = app_log.read_bytes()
    if not data.strip():
        raise ValueError('App export is empty')
    commit = subprocess.check_output(
        ['git', 'rev-parse', 'HEAD'], cwd=REPOSITORY, text=True).strip()
    # Refuse reuse, including partial prior runs; logs from different rounds must not mix.
    output.mkdir(mode=0o700, parents=True, exist_ok=False)

    def write(name, data):
        with open(output / name, 'xb', opener=lambda p, f: os.open(p, f, 0o600)) as stream:
            stream.write(data)

    write('app-export.txt', data)
    report = dict(checkout_commit=commit, package=package,
                  started_at=datetime.now(timezone.utc).isoformat(), commands={},
                  limitations=[
                      'Checkout commit is not proof of the installed APK commit.',
                      'App export and system snapshots must be correlated manually to the same failure round.',
                      'Logcat is a buffer snapshot; absent events do not prove an Intent was lost.',
                      'Raw evidence contains private data; redact before sharing.'])
    adb = ['adb', '-s', serial]
    commands = {
        'device-state.txt': ['get-state'],
        'device-api.txt': ['shell', 'getprop', 'ro.build.version.sdk'],
        'device-abi.txt': ['shell', 'getprop', 'ro.product.cpu.abi'],
        'logcat.txt': ['logcat', '-b', 'all', '-d', '-v', 'threadtime'],
        'services.txt': ['shell', 'dumpsys', 'activity', 'services', package],
        'package.txt': ['shell', 'dumpsys', 'package', package],
    }
    for name, args in commands.items():
        entry = dict(started_at=datetime.now(timezone.utc).isoformat())
        try:
            completed = subprocess.run(adb + args, capture_output=True, timeout=30)
            write(name, completed.stdout)
            write(name + '.stderr', completed.stderr)
            entry.update(returncode=completed.returncode,
                         collected=completed.returncode == 0 and bool(completed.stdout.strip()))
            if name == 'device-state.txt':
                entry['collected'] = entry['collected'] and completed.stdout.strip() == b'device'
            elif name == 'device-api.txt':
                entry['collected'] = entry['collected'] and bool(
                    re.fullmatch(rb'[1-9][0-9]*', completed.stdout.strip()))
            elif name == 'device-abi.txt':
                entry['collected'] = entry['collected'] and completed.stdout.strip() in (
                    b'arm64-v8a', b'armeabi-v7a', b'armeabi', b'x86_64', b'x86',
                    b'mips64', b'mips', b'riscv64')
            elif name == 'package.txt':
                # dumpsys can return exit 0 with an error instead of a package record.
                entry['collected'] = entry['collected'] and bool(re.search(
                    rb'^\s*Package \[' + re.escape(package.encode()) + rb'\]\s*\(',
                    completed.stdout, re.MULTILINE))
        except subprocess.TimeoutExpired as error:
            write(name, error.output or b'')
            write(name + '.stderr', error.stderr or b'')
            entry.update(collected=False, error='TimeoutExpired', partial=True)
        except OSError as error:
            # Do not echo exception text, which may contain a private serial or host path.
            entry.update(collected=False, error=type(error).__name__)
        entry['finished_at'] = datetime.now(timezone.utc).isoformat()
        report['commands'][name] = entry
    report['collection_complete'] = all(item['collected'] for item in report['commands'].values())
    report['acceptance'] = 'UNVERIFIED'
    report['finished_at'] = datetime.now(timezone.utc).isoformat()
    report['sha256'] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                        for p in output.iterdir() if p.is_file()}
    write('collection.json', (json.dumps(report, indent=2) + '\n').encode())
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path, help='New directory outside the repository')
    parser.add_argument('app_log', type=Path, help='App export from the failure round')
    parser.add_argument('--package', default='com.yuybox.app')
    parser.add_argument('--serial', required=True, help='ADB device for every snapshot command')
    args = parser.parse_args()
    try:
        report = collect(args.output, args.app_log, args.package, args.serial)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Collection could not start ({type(error).__name__}); use a new private directory and valid app export.\n')
    print('Collection complete; acceptance UNVERIFIED.' if report['collection_complete'] else
          'Collection INCOMPLETE; inspect private collection.json. Acceptance UNVERIFIED.')
    return 0 if report['collection_complete'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
