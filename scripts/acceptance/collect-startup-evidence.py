#!/usr/bin/env python3
"""Collect a read-only A1 snapshot into private storage; never decide acceptance."""
import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.parse import unquote


REPOSITORY = Path(__file__).resolve().parents[2]
LOGCAT_FILTER = [
    'logcat', '-b', 'main', '-b', 'system', '-b', 'crash', '-d', '-v', 'threadtime',
    '-t', '3000', 'YuyVpnService:V', 'GuardVpnService:V', 'EngineRestart:V',
    'ActivityManager:I', 'ActivityTaskManager:I', 'AndroidRuntime:E', 'Vpn:I', '*:S',
]


def package_installed(data, package):
    """An exit-zero dumpsys record header alone does not prove installation."""
    records = re.split(rb'^\s*Package \[', data, flags=re.MULTILINE)[1:]
    records = [record for record in records if record.startswith(package.encode() + b'] (')]
    if len(records) != 1:
        return False
    record = records[0]
    return bool(re.search(rb'^\s*versionCode=[1-9][0-9]*(?:\s|$)', record, re.MULTILINE) and
                re.search(rb'^\s*User [0-9]+:[^\r\n]*\binstalled=true(?:\s|$)',
                          record, re.MULTILINE))


def check_share(directory):
    """Scan a manually redacted staging directory before sharing or archiving.

    No file is exempted by its name, suffix, or build/.git ancestry. A clean
    scan is a credential check only, never A1 acceptance or a privacy guarantee.
    """
    if any(parent.is_symlink() for parent in (directory, *directory.absolute().parents)) or not directory.is_dir():
        raise ValueError('Share staging must be a real directory')
    spec = importlib.util.spec_from_file_location('evidence_credentials',
        REPOSITORY / 'scripts/scan-evidence-credentials.py')
    scanner = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(scanner)
    extra = re.compile(
        r'(?i)(?:\b(?:Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{4,}|'
        r'BEGIN (?:RSA|OPENSSH|EC|DSA) PRIVATE KEY|'
        r'Permanently ' r'added|sshpass\s+-p)')
    endpoint = re.compile(r'(?<![0-9.])([0-9]{1,3}(?:\.[0-9]{1,3}){3}):([0-9]{1,5})(?![0-9])')
    ssh_address = re.compile(r'(?i)\bssh\s+[^\r\n]*?(?:[a-z0-9._-]+@)?[0-9]{1,3}(?:\.[0-9]{1,3}){3}\b')
    examples = tuple(ipaddress.ip_network(network) for network in
                     ('192.0.2.0/24', '198.51.100.0/24', '203.0.113.0/24', '198.18.0.0/15'))
    def traversal_error(error):
        raise error

    paths = []
    # pathlib.rglob can suppress unreadable-directory errors. Do not let an
    # inaccessible subtree disappear from a supposedly clean share scan.
    for folder, directories, names in os.walk(directory, onerror=traversal_error, followlinks=False):
        paths.extend(Path(folder) / name for name in directories + names)
    files = 0
    for path in sorted(paths):
        if path.is_symlink() or (not path.is_file() and not path.is_dir()):
            raise ValueError('Share staging contains a link or special file')
        if path.is_dir():
            continue
        text = path.read_bytes().decode('utf-8', errors='strict')
        if scanner.findings(path):
            raise ValueError('Share staging contains unredacted credentials')
        for _ in range(5):
            if extra.search(text) or ssh_address.search(text):
                raise ValueError('Share staging contains sensitive content')
            for match in endpoint.finditer(text):
                address = ipaddress.ip_address(match[1])
                if not (address.is_loopback or str(address) == '0.0.0.0' or
                        any(address in network for network in examples) or
                        (str(address) in ('1.1.1.1', '8.8.8.8', '223.5.5.5') and
                         int(match[2]) in (53, 443, 853))):
                    raise ValueError('Share staging contains a non-example network endpoint')
            decoded = unquote(text)
            decoded = re.sub(r'\\u([0-9a-fA-F]{4})', lambda match: chr(int(match[1], 16)), decoded)
            if decoded == text:
                break
            text = decoded
        files += 1
    if not files:
        raise ValueError('Share staging is empty')
    return files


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
                      'Raw evidence contains private data; redact a staging copy and run --check-share before sharing or archiving.'],
                  sharing='BLOCKED_UNSCANNED',
                  logcat_scope='main/system/crash; explicit app and Android lifecycle tags; last 3000 lines')
    adb = ['adb', '-s', serial]
    commands = {
        'device-state.txt': ['get-state'],
        'device-api.txt': ['shell', 'getprop', 'ro.build.version.sdk'],
        'device-abi.txt': ['shell', 'getprop', 'ro.product.cpu.abi'],
        'logcat.txt': LOGCAT_FILTER,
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
                entry['collected'] = entry['collected'] and package_installed(completed.stdout, package)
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
    parser.add_argument('output', nargs='?', type=Path, help='New directory outside the repository')
    parser.add_argument('app_log', nargs='?', type=Path, help='App export from the failure round')
    parser.add_argument('--check-share', type=Path, metavar='STAGING',
                        help='Fail-closed credential scan of a redacted staging directory before sharing or archiving')
    parser.add_argument('--package', default='com.yuybox.app')
    parser.add_argument('--serial', help='Required ADB device for every snapshot command')
    args = parser.parse_args()
    if args.check_share is not None:
        if args.output is not None or args.app_log is not None or args.serial is not None:
            parser.error('--check-share cannot be combined with collection arguments')
        try:
            count = check_share(args.check_share)
        except (OSError, ValueError, ImportError) as error:
            parser.exit(1, f'Sharing BLOCKED ({type(error).__name__}); redact staging content and rerun the scan.\n')
        print(f'Share credential scan passed for {count} files; acceptance UNVERIFIED. Review remaining personal data before sharing.')
        return 0
    if args.output is None or args.app_log is None or not args.serial:
        parser.error('collection requires output, app_log and --serial')
    try:
        report = collect(args.output, args.app_log, args.package, args.serial)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Collection could not start ({type(error).__name__}); use a new private directory and valid app export.\n')
    print('Collection complete; acceptance UNVERIFIED.' if report['collection_complete'] else
          'Collection INCOMPLETE; inspect private collection.json. Acceptance UNVERIFIED.')
    return 0 if report['collection_complete'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
