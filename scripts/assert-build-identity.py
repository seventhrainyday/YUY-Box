#!/usr/bin/env python3
"""Reject APK/build metadata from a different checkout or a modified source tree."""
import argparse
from pathlib import Path
import re
import zipfile


def require_revision(revision):
    if re.fullmatch(r'[0-9a-f]{40}', revision) is None:
        raise ValueError('Expected a full lowercase source revision')


def check_config(path, revision):
    require_revision(revision)
    text = Path(path).read_text()
    for field, expected in (
            ('SOURCE_REVISION', '"' + revision + '"'), ('SOURCE_DIRTY', 'false')):
        values = re.findall(r'public static final (?:String|boolean) ' + field + r' = ([^;]+);', text)
        if values != [expected]:
            raise ValueError('Generated BuildConfig has missing, duplicate or mismatched ' + field)


def check_apk(path, revision):
    require_revision(revision)
    with zipfile.ZipFile(path) as apk:
        entries = [entry for entry in apk.infolist() if entry.filename == 'assets/yuybox-build.properties']
        if len(entries) != 1 or not 0 < entries[0].file_size <= 4096:
            raise ValueError('APK has missing, duplicate or invalid build identity')
        text = apk.read(entries[0]).decode('ascii')
    values = {}
    for line in text.splitlines():
        if not line.strip() or line.startswith(('#', '!')):
            continue
        key, separator, value = line.partition('=')
        if not separator or key in values:
            raise ValueError('Malformed or duplicate build identity property')
        values[key] = value
    if (set(values) != {'revision', 'dirty', 'version'} or values['revision'] != revision or
            values['dirty'] != 'false' or re.fullmatch(r'\d+\.\d+\.\d+(?:[-+][A-Za-z0-9.-]+)?', values['version']) is None):
        raise ValueError('APK source revision, cleanliness or version is unverified')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--revision', required=True)
    parser.add_argument('--build-config', type=Path, action='append', default=[])
    parser.add_argument('--apk', type=Path, action='append', default=[])
    args = parser.parse_args()
    try:
        require_revision(args.revision)
        if not args.build_config and not args.apk:
            raise ValueError('At least one generated BuildConfig or APK is required')
        for path in args.build_config:
            check_config(path, args.revision)
        for path in args.apk:
            check_apk(path, args.revision)
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        parser.exit(1, 'Build identity verification failed: ' + str(error) + '\n')
    print('Build identity verified: revision=' + args.revision + ' source=clean')


if __name__ == '__main__':
    main()
