#!/usr/bin/env python3
"""Verify downloaded CI artifacts against checkout HEAD; does not approve a release."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
import zlib


KEYS = ('tests', 'passed', 'failures', 'errors', 'skipped')
UNIT_ROOTS = tuple(f'{name}/build/test-results/{task}' for name, task in (
    ('core-model', 'test'), ('core-link', 'test'), ('core-config', 'test'),
    ('core-backup', 'test'), ('app', 'testDebugUnitTest')))
SCREENSHOTS = frozenset(
    f'{theme}-{mode}.png'
    for theme in ('liquid-glass', 'pure-white', 'dark-glass', 'mint', 'sakura', 'transparent')
    for mode in ('light', 'dark')
) | {'sakura-dark-opacity-45.png', 'sakura-dark-opacity-100.png'}
PARSER_ROOT = Path('core-config/build/native-parser-configs')
# Keep in sync with NativeParserSamplesTest: omitted scenarios must not pass
# merely because both the artifact and its summary omitted them.
PARSER_FILES = {
    (engine, (PARSER_ROOT / engine / f'{scene}.{extension}').as_posix())
    for engine, extension in (('singbox', 'json'), ('mihomo', 'yaml'), ('xray', 'json'))
    for scene in (
        [f'{mode}-fake{fake}-lan{lan}' for mode in ('direct', 'global', 'rule')
         for fake in ('false', 'true') for lan in ('false', 'true')] +
        ['explicit-reality', 'wireguard-custom-ranges', 'lan-node-bootstrap'] +
        (['lan-wireguard-endpoint-bootstrap'] if engine != 'xray' else []))
}
ROOT_RUNTIME_ROOT = Path('core-config/build/root-runtime-configs')
ROOT_RUNTIME_FILES = {
    (engine, mode): (ROOT_RUNTIME_ROOT / f'{engine}-{mode}.{extension}').as_posix()
    for engine, extension in (('singbox', 'json'), ('mihomo', 'yaml'), ('xray', 'json'))
    for mode in ('tproxy', 'tun', 'ebpf', 'tun2socks', 'bpf2socks', 'redirect')
    if (engine, mode) != ('xray', 'ebpf')
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify_tree(root, commit):
    """Reject links/special files before opening evidence, and enforce artifact roots."""
    require(not any(p.is_symlink() for p in (root, *root.parents)), 'Symlink evidence root')
    require(root.is_dir(), 'Missing evidence root')
    unit = f'unit-evidence-{commit}'
    native = f'native-parser-evidence-{commit}'
    allowed_files = {'run.json', f'{unit}/unit-results.json', f'x86-evidence-{commit}/x86-smoke.txt',
                     f'x86-evidence-{commit}/root-native-smoke.txt',
                     f'x86-evidence-{commit}/app/build/outputs/root-executables.json',
                     f'{native}/native-config-parser-results.txt'}
    allowed_files.update(f'{native}/{name}' for _, name in PARSER_FILES)
    root_folder = f'root-tproxy-evidence-{commit}'
    allowed_files.add(f'{root_folder}/root-config-parser-results.txt')
    allowed_files.update(f'{root_folder}/core-config/build/root-tproxy-configs/{name}.json'
                         for name in ('uid-rules', 'global', 'direct'))
    runtime_folder = f'root-runtime-evidence-{commit}'
    allowed_files.add(f'{runtime_folder}/root-runtime-parser-results.txt')
    allowed_files.update(f'{runtime_folder}/{name}' for name in ROOT_RUNTIME_FILES.values())
    allowed_roots = [f'{unit}/{name}/' for name in UNIT_ROOTS]
    for api in (26, 34):
        folder = f'instrumented-evidence-{commit}-api{api}'
        allowed_files.update(f'{folder}/{name}' for name in
                             ('instrumented-results.json', 'instrumented-device.txt', 'app-route.txt'))
        allowed_files.update(f'{folder}/appearance-screenshots/{name}' for name in
                             (*SCREENSHOTS, 'manifest.txt', 'commit.txt'))
        allowed_roots.append(f'{folder}/app/build/outputs/androidTest-results/connected/')
    def traversal_error(error):
        raise error

    for directory, dirs, files in os.walk(root, followlinks=False, onerror=traversal_error):
        for name in dirs + files:
            path = Path(directory) / name
            require(not path.is_symlink(), 'Symlink in evidence tree')
            require(path.is_dir() or path.is_file(), 'Special file in evidence tree')
            relative = path.relative_to(root).as_posix()
            if path.is_file():
                require(relative in allowed_files or any(relative.startswith(p) for p in allowed_roots),
                        'Unexpected file outside evidence roots')
            else:
                prefix = relative + '/'
                require(any(p.startswith(prefix) for p in allowed_files) or
                        any(p.startswith(prefix) or prefix.startswith(p) for p in allowed_roots),
                        'Unexpected directory outside evidence roots')


def verify_png(path):
    """Check the complete PNG container, including every chunk's CRC.

    This detects truncated/corrupt transfers; it does not judge visual content.
    """
    with path.open('rb') as stream:
        require(stream.read(8) == bytes.fromhex('89504e470d0a1a0a'), 'Invalid PNG signature')
        first = True
        has_pixels = False
        while True:
            header = stream.read(8)
            require(len(header) == 8, 'Truncated PNG chunk header / missing IEND')
            size = int.from_bytes(header[:4], 'big')
            kind = header[4:]
            # Read no more than remains in the file, even for a corrupt length.
            require(size <= path.stat().st_size - stream.tell() - 4, 'Truncated PNG chunk')
            data = stream.read(size)
            crc = stream.read(4)
            require(int.from_bytes(crc, 'big') == zlib.crc32(kind + data), 'PNG chunk CRC mismatch')
            if first:
                require(kind == b'IHDR' and size == 13, 'Missing PNG IHDR')
                require(int.from_bytes(data[:4], 'big') > 0 and
                        int.from_bytes(data[4:8], 'big') > 0, 'Empty PNG dimensions')
                first = False
            else:
                require(kind != b'IHDR', 'Duplicate PNG IHDR')
            if kind == b'IDAT' and size > 0:
                has_pixels = True
            if kind == b'IEND':
                require(size == 0 and has_pixels, 'PNG missing image data / invalid IEND')
                require(not stream.read(1), 'Trailing data after PNG IEND')
                return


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


def verify_app_routes(path, commit):
    lines = iter(path.read_text().splitlines())
    require(next(lines, '') == f'commit={commit}', 'VPN evidence SHA mismatch')
    uids = {}
    for engine in ('sing-box', 'mihomo', 'xray'):
        require(next(lines, '') == f'engine={engine} missing-outbound=rejected', 'Missing outbound not verified')
        selected_rule = None
        control_rule = 'other' if engine == 'xray' else 'Match'
        native_tags = {'block': 'REJECT', 'direct': 'DIRECT'} if engine == 'mihomo' else {}
        for case, target in (('node', 'p_selected'), ('direct', 'direct'), ('block', 'block')):
            require(next(lines, '') == f'engine={engine} case={case} probe-peer=accepted mixed=off',
                    f'{engine} {case}: private probe peer was not verified')
            for app in ('selected', 'control'):
                row = next(lines, '')
                prefix = f'engine={engine} case={case} package=com.yuybox.probe.{app} '
                match = re.fullmatch(re.escape(prefix) + r'uid=([1-9][0-9]*) rule=([^ ]+) outbound=([^ ]+) peer=([^ ]+)', row)
                require(match, f'Missing or malformed {engine} {case} {app} VPN result')
                uid, rule, outbound, peer = match.groups()
                require(uids.setdefault(app, uid) == uid, 'VPN probe changed UID')
                expected = target if app == 'selected' else 'p_default'
                if app == 'selected':
                    pattern = {'sing-box': r'PACKAGE\[[0-9]+\]', 'mihomo': r'UID\[[0-9]+\]', 'xray': 'PACKAGE-0'}[engine]
                    require(re.fullmatch(pattern, rule), 'No matching application rule')
                    # Only the target changes on reload. The compiled rule index must stay fixed.
                    if selected_rule is None:
                        selected_rule = rule
                    require(rule == selected_rule, f'{engine} application rule changed during reload')
                else:
                    require(rule == control_rule, f'{engine} unexpected control app rule')
                require(outbound == native_tags.get(expected, expected) and peer == ('blocked' if expected == 'block' else expected),
                        f'{engine} {case} {app} wrong route or peer')
            if case == 'node':
                require(next(lines, '') == f'engine={engine} case=sni package=com.yuybox.probe.selected '
                        f'uid={uids["selected"]} rule={selected_rule} outbound=p_selected peer=domain',
                        f'{engine}: missing app rule or wrong observed SOCKS domain')
    require(len(set(uids.values())) == 2, 'Probes must have different UIDs')
    require(next(lines, None) is None, 'Unexpected VPN result')
    return 21


def parser_versions():
    source = Path(__file__).resolve().parents[1] / 'core-model/src/main/kotlin/com/yuybox/core/model/Protocols.kt'
    pins = dict(re.findall(r'^const val (\w+_VERSION): String = "(\d+\.\d+\.\d+)"$',
                           source.read_text(), re.MULTILINE))
    return {'singbox': pins['KERNEL_VERSION'], 'mihomo': 'v' + pins['MIHOMO_VERSION'],
            'xray': 'v' + pins['XRAY_VERSION']}


def verify_parser_identity(lines, commit):
    # Artifact names and an OK flag alone cannot distinguish a previous build or an old parser.
    require([line for line in lines if line.startswith('commit=')] == [f'commit={commit}'],
            'Parser evidence SHA mismatch')
    expected = parser_versions()
    header = 'pinned: sing-box={singbox} mihomo={mihomo} xray={xray}'.format(**expected)
    require([line for line in lines if line.startswith('pinned:')] == [header], 'Parser pins differ from app')
    banners = {'singbox': 'sing-box version', 'mihomo': 'Mihomo Meta', 'xray': 'Xray'}
    versions = [line for line in lines if line.startswith('VERSION ')]
    require(len(versions) == len(expected), 'Missing or extra parser version')
    for engine, pin in expected.items():
        prefix = f'VERSION {engine} OK expected={pin} actual={banners[engine]} '
        version = re.escape(pin.removeprefix('v'))
        require(any(re.fullmatch(re.escape(prefix) + rf'v?{version}(?: .*)? bin=.+', line) for line in versions),
                f'{engine} parser version differs from app')


def verify_x86(path, commit, apk_type):
    lines = path.read_text().splitlines()
    require(len(lines) == 5 and lines[0] == f'commit={commit}', 'Incomplete or stale x86 smoke evidence')
    apk = re.fullmatch(r'[a-f0-9]{64}  app-x86-(debug|release)\.apk', lines[1])
    require(apk and (not apk_type or apk[1] == apk_type), 'Unexpected x86 APK')
    pins = parser_versions()
    expected = [('sing-box', pins['singbox']), ('mihomo', pins['mihomo']),
                ('xray', pins['xray'].removeprefix('v'))]
    require(lines[2:] == [f'api=26 abi=x86 bits=32 engine={engine} version={pin}' for engine, pin in expected],
            'Wrong x86 runtime, kernel or version')
    return lines[1]


def verify_root_tproxy(directory, commit):
    lines = (directory / 'root-config-parser-results.txt').read_text().splitlines()
    require(lines[:1] == [f'commit={commit}'], 'Root TPROXY evidence SHA mismatch')
    expected = {'uid-rules', 'global', 'direct'}
    seen = set()
    for line in lines[1:]:
        match = re.fullmatch(r'ROOT_CONFIG_PARSER_CONFIRMED name=(uid-rules|global|direct) sha256=([a-f0-9]{64})', line)
        require(match is not None, 'Malformed root parser evidence')
        name, digest = match.groups()
        require(name not in seen, 'Duplicate root parser configuration')
        config = directory / 'core-config/build/root-tproxy-configs' / (name + '.json')
        require(hashlib.sha256(config.read_bytes()).hexdigest() == digest, 'Root parser configuration digest mismatch')
        parsed = json.loads(config.read_text())
        transparent = [i for i in parsed['inbounds'] if i.get('tag') != 'root-dns']
        dns = [i for i in parsed['inbounds'] if i.get('tag') == 'root-dns']
        require(transparent and all(i['type'] == 'tproxy' and i['listen'] == '127.0.0.1' for i in transparent),
                'Root parser configuration is not the transparent inbound path')
        if dns:
            require(len(dns) == 1 and dns[0].get('type') == 'direct' and
                    dns[0].get('listen') == '127.0.0.1' and dns[0].get('listen_port') == 12509,
                    'Unexpected private root DNS listener')
            rules = parsed.get('route', {}).get('rules', [])
            require(rules and rules[0].get('inbound') == ['root-dns'] and
                    rules[0].get('action') == 'hijack-dns', 'Root DNS does not enter the DNS pipeline')
        seen.add(name)
    require(seen == expected, 'Missing root parser configurations')
    return len(seen)


def verify_root_runtimes(directory, commit):
    lines = (directory / 'root-runtime-parser-results.txt').read_text().splitlines()
    require(lines[:1] == [f'commit={commit}'], 'Root runtime evidence SHA mismatch')
    seen = set()
    for line in lines[1:]:
        match = re.fullmatch(
            r'ROOT_RUNTIME_PARSER_CONFIRMED engine=(singbox|mihomo|xray) '
            r'mode=(tproxy|tun|ebpf|tun2socks|bpf2socks|redirect) file=(\S+) sha256=([a-f0-9]{64})', line)
        require(match is not None, 'Malformed root runtime parser evidence')
        engine, mode, name, digest = match.groups()
        key = engine, mode
        require(key in ROOT_RUNTIME_FILES, 'Unsupported root runtime combination')
        require(key not in seen, 'Duplicate root runtime configuration')
        require(name == ROOT_RUNTIME_FILES[key], 'Unexpected root runtime configuration path')
        data = (directory / name).read_bytes()
        require(data and hashlib.sha256(data).hexdigest() == digest, 'Root runtime configuration digest mismatch')
        seen.add(key)
    require(seen == set(ROOT_RUNTIME_FILES), 'Missing root runtime parser combinations')
    actual_files = {p.relative_to(directory).as_posix()
                    for p in (directory / ROOT_RUNTIME_ROOT).rglob('*') if p.is_file()}
    require(actual_files == set(ROOT_RUNTIME_FILES.values()), 'Root runtime configuration manifest mismatch')
    return len(seen)


ROOT_EXECUTABLES = ('libyuyroot.so', 'libyuyroot_mihomo.so', 'libyuyroot_xray.so',
                    'libyuyroot_bridge.so', 'libyuyroot_bpf.so')


def verify_root_native(path, commit, apk):
    lines = path.read_text().splitlines()
    require(lines[:3] == [f'commit={commit}', apk, 'overwrite-install=success'],
            'Root executable smoke APK, SHA or overwrite install mismatch')
    require(len(lines) == 3 + len(ROOT_EXECUTABLES), 'Incomplete root executable smoke evidence')
    manifest = json.loads((path.parent / 'app/build/outputs/root-executables.json').read_text())
    require(manifest.get('revision') == commit, 'Packaged root executable revision mismatch')
    records = manifest.get('splits', [])
    require(len(records) == 4 and {r.get('abi') for r in records} ==
            {'arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'}, 'Missing or duplicate root ABI splits')
    for record in records:
        require(record.get('apk') == f'app-{record["abi"]}-' + apk.split('-')[-1], 'Wrong root executable split name')
        require(re.fullmatch(r'[a-f0-9]{64}', record.get('sha256', '')), 'Invalid root APK digest')
        binaries = record.get('executables', {})
        require(set(binaries) == set(ROOT_EXECUTABLES), 'Missing or unexpected packaged root executable')
        for binary in binaries.values():
            require(isinstance(binary.get('bytes'), int) and binary['bytes'] > 64 and
                    re.fullmatch(r'[a-f0-9]{64}', binary.get('sha256', '')), 'Invalid packaged root ELF record')
    packaged = next(r for r in records if r['abi'] == 'x86')
    require(f'{packaged["sha256"]}  {packaged["apk"]}' == apk, 'Root smoke uses a different packaged APK')
    expected = dict(zip(ROOT_EXECUTABLES, ('1.14.12', '1.19.36', '26.12.22', '2.18.0', '1')))
    seen = set()
    for line in lines[3:]:
        match = re.fullmatch(r'ROOT_NATIVE_LOADED abi=x86 executable=(\S+) sha256=([a-f0-9]{64}) version=(\S+)', line)
        require(match is not None, 'Malformed root executable smoke evidence')
        name, digest, version = match.groups()
        require(name in expected and name not in seen and version == expected[name],
                'Unexpected, duplicated or wrong root executable version')
        require(digest == packaged['executables'][name]['sha256'], 'Loaded root ELF differs from packaged ELF')
        seen.add(name)
    require(seen == set(expected), 'Missing root executable smoke evidence')
    return len(seen)


def verify(root, commit, apk_type=None, root_tproxy=False, root_runtimes=False):
    require(bool(re.fullmatch(r'[0-9a-f]{40}', commit)), 'Full commit SHA required')
    verify_tree(root, commit)
    result = {'commit': commit, 'unit': verify_tests(root / f'unit-evidence-{commit}',
              'unit', commit, UNIT_ROOTS)}
    root_directory = root / f'root-tproxy-evidence-{commit}'
    if root_tproxy or root_directory.exists():
        result['root_parser_pass'] = verify_root_tproxy(root_directory, commit)
    runtime_directory = root / f'root-runtime-evidence-{commit}'
    if root_runtimes or runtime_directory.exists():
        result['root_runtime_parser_pass'] = verify_root_runtimes(runtime_directory, commit)
    # Branch pushes without packaging still produce the four original artifacts.
    x86 = root / f'x86-evidence-{commit}'
    if apk_type or x86.exists():
        result['x86_apk'] = verify_x86(x86 / 'x86-smoke.txt', commit, apk_type)
        smoke = x86 / 'root-native-smoke.txt'
        if root_runtimes or smoke.exists():
            result['root_executables_loaded'] = verify_root_native(smoke, commit, result['x86_apk'])
    for api in (26, 34):
        directory = root / f'instrumented-evidence-{commit}-api{api}'
        totals = verify_tests(directory, 'instrumented', commit,
                             ('app/build/outputs/androidTest-results/connected',))
        require((directory / 'instrumented-device.txt').read_text().splitlines() ==
                [f'api={api}', 'abi=x86_64'], f'API{api}: device mismatch')
        images = directory / 'appearance-screenshots'
        names = (images / 'manifest.txt').read_text().splitlines()
        require(len(names) == len(set(names)) == len(SCREENSHOTS), f'API{api}: expected {len(SCREENSHOTS)} unique screenshots')
        require(all(re.fullmatch(r'[a-z0-9-]+\.png', name) for name in names), 'Invalid screenshot name')
        require(set(names) == SCREENSHOTS, f'API{api}: missing/unexpected screenshot scenes')
        require(set(names) == {p.name for p in images.glob('*.png')}, 'Screenshot manifest mismatch')
        require((images / 'commit.txt').read_text().strip() == commit, 'Screenshot SHA mismatch')
        for name in names:
            verify_png(images / name)
        result[f'api{api}'] = dict(totals=totals, component_pngs=len(names),
                                   vpn_flows=verify_app_routes(directory / 'app-route.txt', commit))
    parser_directory = root / f'native-parser-evidence-{commit}'
    lines = (parser_directory / 'native-config-parser-results.txt').read_text().splitlines()
    verify_parser_identity(lines, commit)
    records = set()
    for line in lines:
        if not line.startswith('PASS '):
            continue
        match = re.fullmatch(r'PASS (singbox|mihomo|xray) file=(\S+) sha256=([0-9a-f]{64})', line)
        require(match is not None, 'Malformed parser PASS record')
        engine, name, digest = match.groups()
        record = (engine, name)
        require(record in PARSER_FILES, 'Unexpected parser scenario/path')
        require(record not in records, 'Duplicate parser PASS record')
        require(hashlib.sha256((parser_directory / name).read_bytes()).hexdigest() == digest,
                'Parser configuration SHA-256 mismatch')
        records.add(record)
    require(records == PARSER_FILES, 'Missing parser scenarios')
    actual_files = {p.relative_to(parser_directory).as_posix()
                    for p in (parser_directory / PARSER_ROOT).rglob('*') if p.is_file()}
    require(actual_files == {name for _, name in records}, 'Parser configuration manifest mismatch')
    passed = sum(line.startswith('PASS ') for line in lines)
    require(passed > 0 and not any(line.startswith(('FAIL ', 'SKIP ')) for line in lines), 'Parser failures/missing cases')
    summaries = [line for line in lines if line.startswith('SUMMARY ')]
    require(summaries == [f'SUMMARY pass={passed} fail=0 skip=0 version_mismatch=0 require_all=1 require_pinned=1'], 'Parser summary mismatch')
    result['parser_pass'] = passed
    return result


def signed_docs(result, destination, source=Path('docs')):
    """Write verified copies after the build has checked every APK. Keep checkout HEAD unchanged."""
    sha = result['commit']
    run = os.environ['GITHUB_RUN_ID']
    signer = os.environ['SIGNER_SHA256']
    require(os.environ['GITHUB_SHA'] == sha, 'Signed build SHA mismatch')
    require(re.fullmatch(r'[1-9][0-9]*', run), 'Invalid workflow run ID')
    require(re.fullmatch(r'[a-f0-9]{64}', signer), 'Missing verified APK signer')
    hashes = os.environ['SPLIT_HASHES'].splitlines()
    abis = ('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64')
    require(len(hashes) == len(abis) and all(
        re.fullmatch(r'[0-9a-f]{64}  app-' + abi + r'-release\.apk', line)
        for abi, line in zip(abis, hashes)), 'Invalid signed split inventory')
    require(result.get('x86_apk') == hashes[abis.index('x86')], 'Missing smoke test of the signed x86 APK')
    lines = [
        '## 本次签名构建的 CI 验证结果',
        '',
        f'- 提交 `{sha}`，Actions 运行 `{run}`。',
        f'- 单元测试通过 {result["unit"]["passed"]} 项，原生配置解析通过 {result["parser_pass"]} 项。',
    ]
    if 'root_runtime_parser_pass' in result:
        lines.append(f'- root 全模式通过 {result["root_runtime_parser_pass"]} 个内核与运行模式组合的原生配置解析；设备数据面另行验收。')
    for api in (26, 34):
        record = result[f'api{api}']
        lines.append(f'- API {api} 通过 {record["totals"]["passed"]} 项，'
                     f'核验 {record["vpn_flows"]} 条 VPN 流量和 {record["component_pngs"]} 张组件截图。')
    lines.extend([
        '- API 26 和 34 在关闭本地混合入站后，分别核验三核首次启动及两次重载时独立探针的已接受连接。',
        '- API 26 的 32 位 x86 模拟器从同轮已签名 APK 分进程加载三个内核，原生接口返回的版本均与钉版一致。',
        f'- 四个 ABI 的 APK 均通过签名和三核库检查，证书 SHA-256 为 `{signer}`。',
        f'- 同轮安装包产物为 `yuybox-apks-{sha}-release`。手机验收单独记录。',
        '', '### 安装包 SHA-256', '', '```text', *hashes, '```', '', '',
    ])
    destination.mkdir()
    names = ('2.0.0-root-tproxy-design.md', '2.0.0-root-tproxy-validation.md') if 'root_parser_pass' in result else ('1.0.18-audit.md', '1.0.18-validation.md')
    for name in names:
        title, rest = (source / name).read_text().split('\n', 1)
        (destination / name).write_text(title + '\n\n' + '\n'.join(lines) + rest.lstrip('\n'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--signed-docs', type=Path)
    parser.add_argument('--root-tproxy', action='store_true', help='Require same-HEAD root configuration parser evidence')
    parser.add_argument('--root-runtimes', action='store_true', help='Require all 17 supported root runtime parser combinations')
    parser.add_argument('--apk-type', choices=('debug', 'release'), help='Require x86 runtime evidence for this build')
    args = parser.parse_args()
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
    try:
        result = verify(args.directory, commit, args.apk_type, args.root_tproxy, args.root_runtimes)
        if args.signed_docs:
            signed_docs(result, args.signed_docs)
        print(json.dumps(result, indent=2))
    except (ValueError, KeyError, OSError, ET.ParseError) as error:
        parser.exit(1, f'Evidence verification failed: {error}\n')


if __name__ == '__main__':
    main()
