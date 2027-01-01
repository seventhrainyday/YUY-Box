import hashlib
import importlib.util
import json
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(filename))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

evidence = load('root_evidence', 'verify-ci-evidence.py')
elf = load('root_elf', 'verify-root-apks.py')
SHA = 'a' * 40


class RootRuntimeEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def runtime_report(self):
        records = [f'commit={SHA}']
        for (engine, mode), name in evidence.ROOT_RUNTIME_FILES.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('{}' if name.endswith('.json') else 'listeners: []')
            records.append(f'ROOT_RUNTIME_PARSER_CONFIRMED engine={engine} mode={mode} file={name} '
                           f'sha256={hashlib.sha256(path.read_bytes()).hexdigest()}')
        path = self.root / 'root-runtime-parser-results.txt'
        path.write_text('\n'.join(records) + '\n')
        return path, records

    def test_all_combinations_are_required_and_bound_to_bytes(self):
        report, records = self.runtime_report()
        self.assertEqual(17, evidence.verify_root_runtimes(self.root, SHA))
        for invalid in (records[:-1], records + records[-1:],
                        [r.replace(SHA, 'b' * 40) for r in records],
                        [r.replace('engine=singbox mode=ebpf', 'engine=xray mode=ebpf') for r in records],
                        [r.replace('file=core-config/', 'file=../core-config/') for r in records]):
            report.write_text('\n'.join(invalid))
            with self.assertRaises((ValueError, OSError)):
                evidence.verify_root_runtimes(self.root, SHA)
        report.write_text('\n'.join(records))
        next((self.root / evidence.ROOT_RUNTIME_ROOT).glob('*.json')).write_text('{"changed":true}')
        with self.assertRaises(ValueError):
            evidence.verify_root_runtimes(self.root, SHA)

    def test_extra_configuration_cannot_hide_outside_the_manifest(self):
        self.runtime_report()
        (self.root / evidence.ROOT_RUNTIME_ROOT / 'extra.yaml').write_text('extra')
        with self.assertRaises(ValueError):
            evidence.verify_root_runtimes(self.root, SHA)

    def native_report(self):
        records = []
        for abi in elf.MACHINES:
            records.append(dict(abi=abi, apk=f'app-{abi}-release.apk', sha256='2' * 64,
                executables={name: dict(sha256='3' * 64, bytes=4096) for name in elf.EXECUTABLES}))
        manifest = self.root / 'app/build/outputs/root-executables.json'
        manifest.parent.mkdir(parents=True)
        manifest.write_text(json.dumps(dict(revision=SHA, splits=records)))
        apk = '2' * 64 + '  app-x86-release.apk'
        lines = [f'commit={SHA}', apk, 'overwrite-install=success']
        for name, version in zip(elf.EXECUTABLES, ('1.14.12', '1.19.36', '26.12.22', '2.18.0', '1')):
            lines.append(f'ROOT_NATIVE_LOADED abi=x86 executable={name} sha256=' + '3' * 64 + f' version={version}')
        report = self.root / 'root-native-smoke.txt'
        report.write_text('\n'.join(lines))
        return report, manifest, apk, lines

    def test_actual_android_cli_loading_requires_every_cli_and_overwrite_install(self):
        report, _, apk, lines = self.native_report()
        self.assertEqual(5, evidence.verify_root_native(report, SHA, apk))
        for invalid in (lines[:-1], lines + lines[-1:],
                        [r.replace('overwrite-install=success', 'overwrite-install=failed') for r in lines],
                        [r.replace('version=2.18.0', 'version=2.14.0') for r in lines],
                        [r.replace('abi=x86 ', 'abi=x86_64 ') for r in lines],
                        [r.replace('3' * 64, '4' * 64) for r in lines]):
            report.write_text('\n'.join(invalid))
            with self.assertRaises(ValueError):
                evidence.verify_root_native(report, SHA, apk)

    def test_native_load_manifest_requires_same_revision_apk_and_four_complete_splits(self):
        report, manifest, apk, _ = self.native_report()
        original = json.loads(manifest.read_text())
        for mutate in (lambda m: m.update(revision='b' * 40),
                       lambda m: m['splits'].pop(),
                       lambda m: m['splits'][0]['executables'].pop('libyuyroot_bpf.so'),
                       lambda m: m['splits'][2].update(sha256='4' * 64),
                       lambda m: m['splits'][0].update(abi='x86')):
            candidate = json.loads(json.dumps(original))
            mutate(candidate)
            manifest.write_text(json.dumps(candidate))
            with self.assertRaises(ValueError):
                evidence.verify_root_native(report, SHA, apk)


def executable(abi):
    kind, machine = elf.MACHINES[abi]
    data = bytearray(512)
    data[:7] = b'\x7fELF' + bytes((kind, 1, 1))
    struct.pack_into('<HH', data, 16, 3, machine)
    interpreter = b'/system/bin/linker64\x00' if kind == 2 else b'/system/bin/linker\x00'
    if kind == 2:
        struct.pack_into('<QQ', data, 24, 0x1100, 64)
        struct.pack_into('<HH', data, 54, 56, 2)
        struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 256, 0x1100, 0, 16, 16, 16384)
        struct.pack_into('<IIQQQQQQ', data, 120, 3, 4, 320, 0, 0, len(interpreter), len(interpreter), 1)
    else:
        struct.pack_into('<II', data, 24, 0x1100, 52)
        struct.pack_into('<HH', data, 42, 32, 2)
        struct.pack_into('<IIIIIIII', data, 52, 1, 256, 0x1100, 0, 16, 16, 5, 16384)
        struct.pack_into('<IIIIIIII', data, 84, 3, 320, 0, 0, len(interpreter), len(interpreter), 4, 1)
    data[320:320 + len(interpreter)] = interpreter
    return data


class RootElfTest(unittest.TestCase):
    def test_all_architectures_require_real_android_pie_entry_and_interpreter(self):
        for abi in elf.MACHINES:
            data = executable(abi)
            self.assertEqual(512, elf.verify_elf(data, abi)['bytes'])
            for start, payload in ((0, b'FAKE'), (16, b'\x02\x00'), (24, b'\x00' * 8),
                                   (320, b'/not/android/linker')):
                malformed = data.copy()
                malformed[start:start + len(payload)] = payload
                with self.subTest(abi=abi, start=start), self.assertRaises(ValueError):
                    elf.verify_elf(malformed, abi)
            with self.assertRaises(ValueError):
                elf.verify_elf(data[:100], abi)

    def test_package_requires_five_distinct_executables_from_one_abi(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / 'app-x86-release.apk'
            def package(names):
                with zipfile.ZipFile(path, 'w') as archive:
                    for name in names:
                        archive.writestr(name, executable('x86'))
            names = [f'lib/x86/{name}' for name in elf.EXECUTABLES]
            package(names)
            self.assertEqual(set(elf.EXECUTABLES), set(elf.verify(path)['executables']))
            for invalid in (names[:-1], names + ['lib/x86/libyuyroot_unknown.so'],
                            names + ['lib/arm64-v8a/libyuyroot.so']):
                package(invalid)
                with self.assertRaises(ValueError):
                    elf.verify(path)


if __name__ == '__main__':
    unittest.main()
