import importlib.util
import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch
import zlib


spec = importlib.util.spec_from_file_location('ci_evidence', Path(__file__).with_name('verify-ci-evidence.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
SHA = 'a' * 40


def png_chunk(kind, data=b''):
    return (len(data).to_bytes(4, 'big') + kind + data +
            zlib.crc32(kind + data).to_bytes(4, 'big'))


PNG_SIGNATURE = bytes.fromhex('89504e470d0a1a0a')
PNG_HEADER = png_chunk(b'IHDR', bytes.fromhex('00000001000000010806000000'))
PNG_PIXELS = png_chunk(b'IDAT', zlib.compress(b'\x00\xff\x00\x00\xff'))
PNG_END = png_chunk(b'IEND')
PNG = PNG_SIGNATURE + PNG_HEADER + PNG_PIXELS + PNG_END


class CiEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        counts = dict(tests=1, passed=1, failures=0, errors=0, skipped=0)
        for kind, suffix, roots in (
                ('unit', '', module.UNIT_ROOTS),
                ('instrumented', '-api26', ('app/build/outputs/androidTest-results/connected',)),
                ('instrumented', '-api34', ('app/build/outputs/androidTest-results/connected',))):
            folder = self.root / f'{kind}-evidence-{SHA}{suffix}'
            for root in roots:
                path = folder / root / 'TEST-sample.xml'
                path.parent.mkdir(parents=True)
                path.write_text('<testsuite><testcase name="ok"/></testsuite>')
            report = dict(commit=SHA, modules={root: counts for root in roots},
                          totals={key: value * len(roots) for key, value in counts.items()})
            (folder / f'{kind}-results.json').write_text(json.dumps(report))
            if suffix:
                (folder / 'instrumented-device.txt').write_text(f'api={suffix[4:]}\nabi=x86_64\n')
                cases = [f'commit={SHA}']
                for engine, rule in (('sing-box', 'PACKAGE[2]'), ('mihomo', 'UID[1]'), ('xray', 'PACKAGE-0')):
                    cases.append(f'engine={engine} missing-outbound=rejected')
                    for scenario, out in (('node', 'p_selected'), ('direct', 'direct'), ('block', 'block')):
                        cases.append(f'engine={engine} case={scenario} probe-peer=accepted mixed=off')
                        prefix = f'engine={engine} case={scenario} package=com.yuybox.probe.'
                        peer = 'blocked' if out == 'block' else out
                        tag = {'block': 'REJECT', 'direct': 'DIRECT'}.get(out, out) if engine == 'mihomo' else out
                        control_rule = 'other' if engine == 'xray' else 'Match'
                        cases.append(f'{prefix}selected uid=10123 rule={rule} outbound={tag} peer={peer}')
                        cases.append(f'{prefix}control uid=10124 rule={control_rule} outbound=p_default peer=p_default')
                        if scenario == 'node':
                            cases.append(f'engine={engine} case=sni package=com.yuybox.probe.selected '
                                         f'uid=10123 rule={rule} outbound=p_selected peer=domain')
                (folder / 'app-route.txt').write_text(chr(10).join(cases))
                images = folder / 'appearance-screenshots'
                images.mkdir()
                names = sorted(module.SCREENSHOTS)
                (images / 'manifest.txt').write_text('\n'.join(names) + '\n')
                (images / 'commit.txt').write_text(SHA + '\n')
                for name in names:
                    (images / name).write_bytes(PNG)
        self.parser = self.root / f'native-parser-evidence-{SHA}' / 'native-config-parser-results.txt'
        self.parser.parent.mkdir()
        records = []
        for engine, name in sorted(module.PARSER_FILES):
            config = self.parser.parent / name
            config.parent.mkdir(parents=True, exist_ok=True)
            config.write_bytes(b'parser fixture')
            records.append(f'PASS {engine} file={name} sha256={hashlib.sha256(config.read_bytes()).hexdigest()}\n')
        pins = module.parser_versions()
        self.parser.write_text(
            f'commit={SHA}\n'
            'pinned: sing-box={singbox} mihomo={mihomo} xray={xray}\n'
            'VERSION singbox OK expected={singbox} actual=sing-box version {singbox} bin=/tmp/sing-box\n'
            'VERSION mihomo OK expected={mihomo} actual=Mihomo Meta {mihomo} linux amd64 bin=/tmp/mihomo\n'
            'VERSION xray OK expected={xray} actual=Xray {xr} (go) bin=/tmp/xray\n'.format(
                **pins, xr=pins['xray'].removeprefix('v')) + ''.join(records) +
            f'SUMMARY pass={len(records)} fail=0 skip=0 version_mismatch=0 require_all=1 require_pinned=1\n')
        self.config = self.parser.parent / sorted(module.PARSER_FILES)[0][1]
        self.api34 = self.root / f'instrumented-evidence-{SHA}-api34'
        self.unit = self.root / f'unit-evidence-{SHA}'
        self.png = self.api34 / 'appearance-screenshots/sakura-light.png'

    def rejected(self):
        with self.assertRaises((ValueError, OSError)):
            module.verify(self.root, SHA)

    def test_root_evidence_required_matches_sha_and_exact_config_bytes(self):
        with self.assertRaises(OSError):
            module.verify(self.root, SHA, root_tproxy=True)
        folder = self.root / f'root-tproxy-evidence-{SHA}'
        configs = folder / 'core-config/build/root-tproxy-configs'
        configs.mkdir(parents=True)
        records = [f'commit={SHA}']
        for name in ('uid-rules', 'global', 'direct'):
            config = configs / (name + '.json')
            config.write_text(json.dumps({'inbounds':[{'type':'tproxy','listen':'127.0.0.1'}]}))
            records.append(f'ROOT_CONFIG_PARSER_CONFIRMED name={name} sha256={hashlib.sha256(config.read_bytes()).hexdigest()}')
        report = folder / 'root-config-parser-results.txt'
        report.write_text('\n'.join(records) + '\n')
        self.assertEqual(3, module.verify(self.root, SHA, root_tproxy=True)['root_parser_pass'])
        report.write_text('\n'.join(records).replace(SHA, 'b' * 40))
        self.rejected()
        report.write_text('\n'.join(records))
        config.write_text('{}')
        self.rejected()

    def test_complete_evidence_counts_actual_cases(self):
        result = module.verify(self.root, SHA)
        self.assertEqual(5, result['unit']['passed'])
        self.assertEqual(1, result['api26']['totals']['passed'])
        self.assertEqual(14, result['api34']['component_pngs'])
        self.assertEqual(47, result['parser_pass'])

    def write_x86_report(self):
        path = self.root / f'x86-evidence-{SHA}' / 'x86-smoke.txt'
        path.parent.mkdir()
        pins = module.parser_versions()
        path.write_text(f'commit={SHA}\n' + '2' * 64 + '  app-x86-release.apk\n'
                        'api=26 abi=x86 bits=32 engine=sing-box version={singbox}\n'
                        'api=26 abi=x86 bits=32 engine=mihomo version={mihomo}\n'
                        'api=26 abi=x86 bits=32 engine=xray version={xr}\n'.format(
                            **pins, xr=pins['xray'].removeprefix('v')))
        return path

    def test_packaged_build_requires_its_own_x86_runtime_evidence(self):
        for build in ('debug', 'release'):
            with self.assertRaises(OSError):
                module.verify(self.root, SHA, build)
        path = self.write_x86_report()
        report = path.read_text()
        with self.assertRaises(ValueError):
            module.verify(self.root, SHA, 'debug')
        path.write_text(report.replace('-release.apk', '-debug.apk'))
        self.assertTrue(module.verify(self.root, SHA, 'debug')['x86_apk'].endswith('app-x86-debug.apk'))
        with self.assertRaises(ValueError):
            module.verify(self.root, SHA, 'release')
        for invalid in (report.replace(SHA, 'd' * 40), report.replace('x86-', 'x86_64-'),
                        report.replace('api=26', 'api=34'), report.replace('abi=x86 ', 'abi=x86_64 '),
                        report.replace('bits=32', 'bits=64', 1), report.replace('xray', 'mihomo'),
                        report.replace('version=', 'version=9.', 1), report.replace('2' * 64, 'invalid'),
                        report.rsplit('\n', 2)[0], report + report.splitlines()[-1]):
            with self.subTest(invalid=invalid):
                path.write_text(invalid)
                self.rejected()

    def test_signed_copies_include_only_the_verified_run(self):
        ordinary = module.verify(self.root, SHA)
        self.write_x86_report()
        result = module.verify(self.root, SHA, 'release')
        signer = 'b' * 64
        out = self.root / 'output'
        hashes = [f'{str(i) * 64}  app-{abi}-release.apk'
                  for i, abi in enumerate(('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'))]
        env = dict(GITHUB_SHA=SHA, GITHUB_RUN_ID='123', SIGNER_SHA256=signer, SPLIT_HASHES='\n'.join(hashes))
        with patch.dict('os.environ', env):
            with self.assertRaises(ValueError):
                module.signed_docs(ordinary, out)
            for key in env:
                with patch.dict('os.environ', {key: ''}), self.assertRaises(ValueError):
                    module.signed_docs(result, out)
                self.assertFalse(out.exists())
            for invalid in (hashes[:2] + hashes[3:], hashes + hashes[:1], hashes[:3] + hashes[2:3],
                            hashes[:2] + [hashes[2].replace('2' * 64, 'd' * 64)] + hashes[3:],
                            [hashes[0][1:]] + hashes[1:]):
                with patch.dict('os.environ', SPLIT_HASHES='\n'.join(invalid)), self.assertRaises(ValueError):
                    module.signed_docs(result, out)
            module.signed_docs(result, out, Path(__file__).resolve().parent.parent / 'docs')
        for name in ('1.0.18-audit.md', '1.0.18-validation.md'):
            report = (out / name).read_text()
            for line in hashes:
                self.assertIn(line, report)
            header = report.split('\n\n', 3)[2]
            for token in (SHA, '123', signer, 'API 26', 'API 34', '32 位 x86', '47', f'yuybox-apks-{SHA}-release'):
                self.assertIn(token, header)

    def test_legacy_five_themes_cannot_satisfy_transparent_evidence(self):
        folder = self.api34 / 'appearance-screenshots'
        names = module.SCREENSHOTS - {'transparent-light.png', 'transparent-dark.png'}
        self.assertEqual(12, len(names))
        for name in module.SCREENSHOTS - names:
            (folder / name).unlink()
        (folder / 'manifest.txt').write_text(chr(10).join(sorted(names)) + chr(10))
        self.rejected()

    def test_vpn_evidence_requires_real_distinct_probes_and_matching_peers(self):
        path = self.api34 / 'app-route.txt'
        original = path.read_text()
        for bad in (original.replace('10124', '10123'), original.replace('peer=direct', 'peer=p_default'),
                    original.replace('UID[1]', 'UID'), original.replace('package=com.yuybox.probe.selected ', ''),
                    original.replace('probe.selected', 'probe.control'),
                    original.replace('rule=Match', 'rule=UID'), original.replace(SHA, 'b' * 40),
                    original.replace('outbound=REJECT', 'outbound=direct'), original + chr(10) + 'extra',
                    original.split('engine=xray')[0]):
            path.write_text(bad)
            self.rejected()
        path.unlink()
        self.rejected()

    def test_missing_api_artifact_is_rejected(self):
        shutil.rmtree(self.api34)
        self.rejected()

    def test_vpn_requires_each_private_listener_at_start_and_reload(self):
        path = self.api34 / 'app-route.txt'
        original = path.read_text()
        for engine in ('sing-box', 'mihomo', 'xray'):
            for case in ('node', 'direct', 'block'):
                row = f'engine={engine} case={case} probe-peer=accepted mixed=off\n'
                self.assertIn(row, original)
                for replacement in ('', row.replace('accepted', 'connected'), row.replace('off', 'on')):
                    with self.subTest(engine=engine, case=case, replacement=replacement):
                        path.write_text(original.replace(row, replacement))
                        with self.assertRaises(ValueError):
                            module.verify_app_routes(path, SHA)

    def test_vpn_rejects_rule_drift_and_cross_engine_decisions(self):
        path = self.api34 / 'app-route.txt'
        original = path.read_text()
        for before, after in (
                ('PACKAGE[2] outbound=direct', 'PACKAGE[999] outbound=direct'),
                ('UID[1] outbound=DIRECT', 'UID[999] outbound=DIRECT'),
                ('peer=domain', 'peer=p_selected'), ('case=sni', 'case=node'),
                ('uid=10123 rule=PACKAGE-0 outbound=p_selected peer=domain',
                 'uid=10124 rule=PACKAGE-0 outbound=p_selected peer=domain'),
                ('rule=Match', 'rule=other'), ('rule=other', 'rule=Match'),
                ('outbound=DIRECT', 'outbound=direct'), ('outbound=REJECT', 'outbound=block'),
                ('PACKAGE-0 outbound=block', 'PACKAGE-0 outbound=REJECT'),
                ('outbound=p_default', 'outbound=P_DEFAULT')):
            with self.subTest(before=before):
                self.assertIn(before, original)
                path.write_text(original.replace(before, after, 1))
                with self.assertRaises(ValueError):
                    module.verify_app_routes(path, SHA)

    def test_symlink_file_is_rejected_even_with_matching_content(self):
        with tempfile.TemporaryDirectory() as outside:
            target = Path(outside) / "config"
            target.write_bytes(self.config.read_bytes())
            self.config.unlink()
            self.config.symlink_to(target)
            self.rejected()

    def test_symlink_directory_is_rejected(self):
        with tempfile.TemporaryDirectory() as outside:
            original = self.unit / "core-model"
            target = Path(outside) / "module"
            shutil.move(original, target)
            original.symlink_to(target, target_is_directory=True)
            self.rejected()

    def test_symlink_root_is_rejected(self):
        with tempfile.TemporaryDirectory() as outside:
            link = Path(outside) / "evidence"
            link.symlink_to(self.root, target_is_directory=True)
            with self.assertRaises(ValueError):
                module.verify(link, SHA)

    def test_unreadable_subtree_is_rejected(self):
        def inaccessible(root, *, onerror, **kwargs):
            onerror(PermissionError("unreadable subtree"))
            return iter(())
        with patch.object(module.os, "walk", side_effect=inaccessible):
            self.rejected()

    def test_extra_file_outside_test_roots_is_rejected(self):
        for folder in (self.root, self.unit, self.api34, self.parser.parent,
                       self.api34 / "appearance-screenshots"):
            with self.subTest(folder=folder.name):
                extra = folder / "unexpected.txt"
                extra.write_text("unreported")
                self.rejected()
                extra.unlink()

    def test_unexpected_artifact_is_rejected(self):
        extra = self.root / ("unit-evidence-" + "b" * 40)
        extra.mkdir()
        (extra / "unit-results.json").write_text("{}")
        self.rejected()

    def test_wrong_device_is_rejected(self):
        (self.api34 / 'instrumented-device.txt').write_text('api=26\nabi=x86_64\n')
        self.rejected()

    def test_missing_unit_module_is_rejected(self):
        shutil.rmtree(self.unit / 'core-model')
        self.rejected()

    def test_stale_report_is_rejected(self):
        path = self.unit / 'unit-results.json'
        path.write_text(path.read_text().replace(SHA, 'b' * 40))
        self.rejected()

    def test_failure_hidden_by_json_is_rejected(self):
        path = next(self.unit.rglob('TEST-*.xml'))
        path.write_text('<testsuite><testcase><failure/></testcase></testsuite>')
        self.rejected()

    def test_unexpected_xml_is_rejected(self):
        (self.unit / 'TEST-extra.xml').write_text('<testsuite><testcase/></testsuite>')
        self.rejected()

    def test_empty_xml_is_rejected(self):
        next(self.unit.rglob('TEST-*.xml')).write_text('<testsuite/>')
        self.rejected()

    def test_stale_screenshot_commit_is_rejected(self):
        (self.api34 / 'appearance-screenshots/commit.txt').write_text('b' * 40)
        self.rejected()

    def test_duplicate_screenshot_is_rejected(self):
        path = self.api34 / 'appearance-screenshots/manifest.txt'
        path.write_text('scene-0.png\n' * 12)
        self.rejected()

    def test_corrupt_png_is_rejected(self):
        self.png.write_bytes(b'not a PNG')
        self.rejected()

    def test_header_only_png_is_rejected(self):
        self.png.write_bytes(PNG_SIGNATURE)
        self.rejected()

    def test_truncated_png_chunk_is_rejected(self):
        self.png.write_bytes(PNG[:-2])
        self.rejected()

    def test_missing_png_end_is_rejected(self):
        self.png.write_bytes(PNG[:-len(PNG_END)])
        self.rejected()

    def test_png_crc_mismatch_is_rejected(self):
        broken = bytearray(PNG)
        broken[20] ^= 1
        self.png.write_bytes(broken)
        self.rejected()

    def test_png_without_image_data_is_rejected(self):
        self.png.write_bytes(PNG_SIGNATURE + PNG_HEADER + PNG_END)
        self.rejected()

    def test_png_trailing_data_is_rejected(self):
        self.png.write_bytes(PNG + b'extra')
        self.rejected()

    def test_png_empty_dimensions_is_rejected(self):
        header = png_chunk(b'IHDR', bytes.fromhex('00000000000000010806000000'))
        self.png.write_bytes(PNG_SIGNATURE + header + PNG_PIXELS + PNG_END)
        self.rejected()

    def test_unexpected_screenshot_scene_is_rejected(self):
        self.png.rename(self.png.with_name('unexpected-scene.png'))
        manifest = self.png.parent / 'manifest.txt'
        manifest.write_text(manifest.read_text().replace('sakura-light.png', 'unexpected-scene.png'))
        self.rejected()

    def test_missing_parser_artifact_is_rejected(self):
        self.parser.unlink()
        self.rejected()

    def test_parser_requires_one_matching_commit_inside_report(self):
        original = self.parser.read_text()
        for marker in ('', 'commit=' + 'b' * 40 + '\n', f'commit={SHA}\ncommit={SHA}\n'):
            with self.subTest(marker=marker):
                self.parser.write_text(original.replace(f'commit={SHA}\n', marker))
                self.rejected()

    def test_parser_rejects_wrong_versions_even_with_ok_and_all_47_cases(self):
        original = self.parser.read_text()
        pins = module.parser_versions()
        for engine, pin in pins.items():
            version = pin.removeprefix('v') if engine == 'xray' else pin
            row = next(line for line in original.splitlines() if line.startswith(f'VERSION {engine} '))
            for bad in (row + '\n' + row, row.replace(f'expected={pin}', 'expected=0.0.1'),
                        row.replace(f' {version} ', f' {version}-rc1 '),
                        row.replace(f' {version} ', f' {version}0 ')):
                with self.subTest(row=bad):
                    self.assertNotEqual(row, bad)
                    self.parser.write_text(original.replace(row, bad))
                    self.rejected()
            self.parser.write_text(original.replace(pin, '0.0.1'))
            self.rejected()

    def test_parser_summary_without_cases_is_rejected(self):
        self.parser.write_text('SUMMARY pass=47 fail=0 skip=0 version_mismatch=0 require_all=1 require_pinned=1\n')
        self.rejected()

    def test_parser_skip_is_rejected(self):
        with self.parser.open('a') as stream:
            stream.write('SKIP xray missing\n')
        self.rejected()

    def test_missing_parser_configuration_is_rejected(self):
        self.config.unlink()
        self.rejected()

    def test_changed_parser_configuration_is_rejected(self):
        self.config.write_bytes(b'changed after parsing')
        self.rejected()

    def test_duplicate_parser_record_is_rejected(self):
        record = next(line for line in self.parser.read_text().splitlines() if line.startswith('PASS '))
        with self.parser.open('a') as stream:
            stream.write(record + '\n')
        self.rejected()

    def test_unreported_parser_configuration_is_rejected(self):
        self.config.with_name('unexpected.yaml').write_text('extra')
        self.rejected()

    def test_missing_parser_scenario_and_record_is_rejected(self):
        self.config.unlink()
        lines = [line for line in self.parser.read_text().splitlines()
                 if f'file={self.config.relative_to(self.parser.parent).as_posix()} ' not in line]
        self.parser.write_text('\n'.join(lines).replace('pass=47 ', 'pass=46 ') + '\n')
        self.rejected()

    def test_parser_path_outside_artifact_is_rejected(self):
        self.parser.write_text(self.parser.read_text().replace('file=core-config/', 'file=../core-config/', 1))
        self.rejected()

    def test_malformed_parser_record_is_rejected(self):
        self.parser.write_text(self.parser.read_text().replace('sha256=', 'checksum=', 1))
        self.rejected()


if __name__ == '__main__':
    unittest.main()
