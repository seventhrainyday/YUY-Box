#!/usr/bin/env python3
"""Check generated and packaged Android versions against the CI build sequence."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import zipfile


BASE_PATTERN = r'(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)'
ROOT = Path(__file__).resolve().parent.parent


def source_version():
    matches = re.findall(r'^val baseVersionName = injectedVersionName \?: "(' + BASE_PATTERN + r')"$',
                         (ROOT / 'app/build.gradle.kts').read_text(), re.MULTILINE)
    if len(matches) != 1:
        raise ValueError('Missing or ambiguous source base version')
    return matches[0]


def expected_version(base, revision, run_number, attempt=1, stable=False, debug=False):
    if re.fullmatch(BASE_PATTERN, base) is None or re.fullmatch(r'[0-9a-f]{40}', revision) is None:
        raise ValueError('Expected a clean base version and full source revision')
    if run_number <= 0 or not 1 <= attempt <= 99:
        raise ValueError('Build number must be positive and attempt must be in 1..99')
    code = 100_000 + run_number * 100 + attempt
    if code > 2_100_000_000:
        raise ValueError('Android versionCode exhausted')
    name = base if stable else f'{base}+{revision[:7]}.b{run_number}.{attempt}'
    return name + ('-debug' if debug else ''), code


def config_field(text, kind, field):
    matches = re.findall(r'public static final ' + kind + ' ' + field + r' = ([^;]+);', text)
    if len(matches) != 1:
        raise ValueError('Missing or duplicate BuildConfig ' + field)
    return matches[0]


def check_config(path, base, revision, run_number, attempt=1, stable=False):
    text = Path(path).read_text()
    build_type = config_field(text, 'String', 'BUILD_TYPE').strip('"')
    if build_type not in ('debug', 'release'):
        raise ValueError('Unknown BuildConfig build type')
    name, code = expected_version(base, revision, run_number, attempt, stable, build_type == 'debug')
    if (config_field(text, 'String', 'VERSION_NAME') != json.dumps(name) or
            config_field(text, 'int', 'VERSION_CODE') != str(code)):
        raise ValueError('BuildConfig versionName/versionCode does not match this CI build')
    return {'file': str(path), 'buildType': build_type, 'versionName': name, 'versionCode': code}


def check_badging(text, base, revision, run_number, attempt=1, stable=False):
    rows = re.findall(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'(?: |$)",
                      text, re.MULTILINE)
    if len(rows) != 1 or rows[0][0] not in ('com.yuybox.app', 'com.yuybox.app.debug'):
        raise ValueError('Missing, duplicate or unexpected APK package')
    package, raw_code, actual_name = rows[0]
    debug = package.endswith('.debug')
    name, code = expected_version(base, revision, run_number, attempt, stable, debug)
    if actual_name != name or raw_code != str(code):
        raise ValueError('APK manifest versionName/versionCode does not match this CI build')
    return {'package': package, 'buildType': 'debug' if debug else 'release',
            'versionName': name, 'versionCode': code}


def check_apk(path, aapt, base, revision, run_number, attempt=1, stable=False):
    result = subprocess.run([str(aapt), 'dump', 'badging', str(path)], check=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    info = check_badging(result.stdout, base, revision, run_number, attempt, stable)
    with zipfile.ZipFile(path) as apk:
        text = apk.read('assets/yuybox-build.properties').decode('ascii')
    versions = re.findall(r'^version=(.*)$', text, re.MULTILINE)
    # Gradle's debug suffix belongs to the variant; the common identity stores the unsuffixed name.
    asset_version = info['versionName'].removesuffix('-debug') if info['buildType'] == 'debug' else info['versionName']
    if versions != [asset_version]:
        raise ValueError('APK identity version disagrees with its manifest')
    return {'file': str(path), **info}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--revision', required=True)
    parser.add_argument('--run-number', type=int, required=True)
    parser.add_argument('--attempt', type=int, default=1)
    parser.add_argument('--base-version', default=source_version())
    parser.add_argument('--stable', action='store_true', default=os.getenv('GITHUB_REF', '').startswith('refs/tags/v'))
    parser.add_argument('--build-config', type=Path, nargs='+', default=[])
    parser.add_argument('--apk', type=Path, nargs='+', default=[])
    parser.add_argument('--aapt', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    try:
        if not args.build_config and not args.apk:
            raise ValueError('At least one BuildConfig or APK is required')
        if args.stable and os.getenv('GITHUB_REF', '').startswith('refs/tags/v'):
            if os.environ['GITHUB_REF'].removeprefix('refs/tags/v') != args.base_version:
                raise ValueError('Release tag does not match source base version')
        records = [check_config(path, args.base_version, args.revision, args.run_number, args.attempt, args.stable)
                   for path in args.build_config]
        if args.apk and not args.aapt:
            raise ValueError('--aapt is required to inspect actual APK manifests')
        records += [check_apk(path, args.aapt, args.base_version, args.revision, args.run_number,
                              args.attempt, args.stable) for path in args.apk]
        report = {'revision': args.revision, 'runNumber': args.run_number, 'attempt': args.attempt,
                  'channel': 'stable' if args.stable else 'test', 'versions': records}
        if args.output:
            args.output.write_text(json.dumps(report, indent=2) + '\n')
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, 'Build version verification failed: ' + str(error) + '\n')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
