#!/usr/bin/env python3
"""Verify downloaded CI artifacts against checkout HEAD; does not approve a release."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET


KEYS = ('tests', 'passed', 'failures', 'errors', 'skipped')
UNIT_ROOTS = tuple(f'{name}/build/test-results/{task}' for name, task in (
    ('core-model', 'test'), ('core-link', 'test'), ('core-config', 'test'),
    ('core-backup', 'test'), ('app', 'testDebugUnitTest')))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify_tests(directory, kind, commit, required_roots):
    report = json.loads((directory / f'{kind}-results.json').read_text())
    require(report['commit'] == commit, f'{kind}: wrong commit')
    require(set(report['modules']) == set(required_roots), f'{kind}: missing/unexpected modules')
    modules = {}
    found = set()
    for root in required_roots:
        files = list((directory / root).rglob('TEST-*.xml'))
        require(bool(files), f'{kind}: missing XML for {root}')
        counts = dict.fromkeys(KEYS, 0)
        for path in files:
            require(path not in found, f'{kind}: duplicate XML')
            found.add(path)
            cases = list(ET.parse(path).getroot().iter('testcase'))
            require(bool(cases), f'{kind}: empty XML')
            for case in cases:
                counts['tests'] += 1
                outcome = next((key for key, tag in (
                    ('errors', 'error'), ('failures', 'failure'), ('skipped', 'skipped'))
                    if case.find(tag) is not None), 'passed')
                counts[outcome] += 1
        require(counts == report['modules'][root], f'{kind}: module counts differ from XML')
        modules[root] = counts
    require(found == set(directory.rglob('TEST-*.xml')), f'{kind}: unexpected XML')
    totals = {key: sum(counts[key] for counts in modules.values()) for key in KEYS}
    require(totals == report['totals'], f'{kind}: totals differ from XML')
    require(totals['tests'] > 0 and totals['passed'] == totals['tests'], f'{kind}: not all tests passed')
    return totals


def verify(root, commit):
    require(bool(re.fullmatch(r'[0-9a-f]{40}', commit)), 'Full commit SHA required')
    result = {'commit': commit, 'unit': verify_tests(root / f'unit-evidence-{commit}',
              'unit', commit, UNIT_ROOTS)}
    for api in (26, 34):
        directory = root / f'instrumented-evidence-{commit}-api{api}'
        totals = verify_tests(directory, 'instrumented', commit,
                             ('app/build/outputs/androidTest-results/connected',))
        require((directory / 'instrumented-device.txt').read_text().splitlines() ==
                [f'api={api}', 'abi=x86_64'], f'API{api}: device mismatch')
        images = directory / 'appearance-screenshots'
        names = (images / 'manifest.txt').read_text().splitlines()
        require(len(names) == len(set(names)) == 12, f'API{api}: expected 12 unique screenshots')
        require(all(re.fullmatch(r'[a-z0-9-]+\.png', name) for name in names), 'Invalid screenshot name')
        require(set(names) == {p.name for p in images.glob('*.png')}, 'Screenshot manifest mismatch')
        require((images / 'commit.txt').read_text().strip() == commit, 'Screenshot SHA mismatch')
        for name in names:
            with (images / name).open('rb') as stream:
                require(stream.read(8) == bytes.fromhex('89504e470d0a1a0a'), 'Invalid PNG signature')
        result[f'api{api}'] = dict(totals=totals, component_pngs=len(names))
    lines = (root / f'native-parser-evidence-{commit}' / 'native-config-parser-results.txt').read_text().splitlines()
    passed = sum(line.startswith('PASS ') for line in lines)
    require(passed > 0 and not any(line.startswith(('FAIL ', 'SKIP ')) for line in lines), 'Parser failures/missing cases')
    summaries = [line for line in lines if line.startswith('SUMMARY ')]
    require(summaries == [f'SUMMARY pass={passed} fail=0 skip=0 version_mismatch=0 require_all=1 require_pinned=1'], 'Parser summary mismatch')
    for engine in ('singbox', 'mihomo', 'xray'):
        require(any(line.startswith(f'VERSION {engine} OK ') for line in lines), f'Missing {engine} version')
        require(any(line.startswith(f'PASS {engine} ') for line in lines), f'Missing {engine} parser cases')
    result['parser_pass'] = passed
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    args = parser.parse_args()
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
    try:
        print(json.dumps(verify(args.directory, commit), indent=2))
    except (ValueError, KeyError, OSError, ET.ParseError) as error:
        parser.exit(1, f'Evidence verification failed: {error}\n')


if __name__ == '__main__':
    main()
