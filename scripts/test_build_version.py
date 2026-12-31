import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile


spec = importlib.util.spec_from_file_location('build_version', Path(__file__).with_name('assert-build-version.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
SHA = 'abcdef0' + '1' * 33


class BuildVersionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def config(self, name='1.0.18+abcdef0.b489.1', code=148901, build_type='release'):
        path = self.root / 'BuildConfig.java'
        path.write_text(f'public static final String BUILD_TYPE = "{build_type}";\n'
                        f'public static final String VERSION_NAME = "{name}";\n'
                        f'public static final int VERSION_CODE = {code};\n')
        return path

    def badging(self, name='1.0.18+abcdef0.b489.1', code=148901, package='com.yuybox.app'):
        return f"package: name='{package}' versionCode='{code}' versionName='{name}' platformBuildVersionName='37'\n"

    def test_test_package_identifies_source_build_and_attempt(self):
        record = module.check_config(self.config(), '1.0.18', SHA, 489)
        self.assertEqual(record['versionName'], '1.0.18+abcdef0.b489.1')
        self.assertEqual(record['versionCode'], 148901)

    def test_legacy_upgrade_rerun_new_build_stable_and_next_version_increase(self):
        identities = [
            ('1.0.18', SHA, 489, 1, False),
            ('1.0.18', SHA, 489, 2, False),
            ('1.0.18', SHA, 489, 99, False),
            ('1.0.18', 'b' * 40, 490, 1, False),
            ('1.0.18', 'c' * 40, 491, 1, True),
            ('1.0.19', 'd' * 40, 492, 1, False),
        ]
        codes = [10018] + [module.expected_version(*args)[1] for args in identities]
        self.assertEqual(codes, sorted(set(codes)))
        self.assertEqual(module.expected_version(*identities[-2])[0], '1.0.18')

    def test_stable_keeps_clean_name_without_resetting_code(self):
        record = module.check_config(self.config(name='1.0.18'), '1.0.18', SHA, 489, stable=True)
        self.assertEqual(record['versionCode'], 148901)
        with self.assertRaises(ValueError):
            module.check_config(self.config(name='1.0.18', code=10018), '1.0.18', SHA, 489, stable=True)

    def test_debug_variant_keeps_build_identifier(self):
        name = '1.0.18+abcdef0.b489.1-debug'
        module.check_config(self.config(name=name, build_type='debug'), '1.0.18', SHA, 489)
        module.check_badging(self.badging(name=name, package='com.yuybox.app.debug'), '1.0.18', SHA, 489)

    def test_old_missing_or_different_build_identifiers_are_rejected(self):
        for name, code in [('1.0.18', 148901), ('1.0.18+abcdef0.b488.1', 148801),
                           ('1.0.18+bbbbbbb.b489.1', 148901), ('1.0.18+abcdef0.b489.1', 10018)]:
            with self.subTest(name=name, code=code), self.assertRaises(ValueError):
                module.check_config(self.config(name=name, code=code), '1.0.18', SHA, 489)
            with self.subTest(manifest=name, code=code), self.assertRaises(ValueError):
                module.check_badging(self.badging(name=name, code=code), '1.0.18', SHA, 489)

    def test_missing_duplicate_or_unknown_generated_fields_are_rejected(self):
        valid = self.config().read_text()
        for text in ['', valid + valid, valid.replace('release', 'unknown'),
                     valid.replace('VERSION_CODE', 'WRONG_FIELD')]:
            path = self.root / 'invalid.java'
            path.write_text(text)
            with self.subTest(text=text), self.assertRaises(ValueError):
                module.check_config(path, '1.0.18', SHA, 489)

    def test_missing_duplicate_or_different_package_manifest_is_rejected(self):
        for text in ['', self.badging() * 2, self.badging(package='com.example.other')]:
            with self.subTest(text=text), self.assertRaises(ValueError):
                module.check_badging(text, '1.0.18', SHA, 489)

    def test_invalid_source_sequence_and_overflow_fail_closed(self):
        for base, revision, run, attempt in [
                ('1.0.18+old', SHA, 489, 1), ('01.0.18', SHA, 489, 1),
                ('1.0.18', 'unknown', 489, 1), ('1.0.18', SHA, 0, 1),
                ('1.0.18', SHA, 489, 0), ('1.0.18', SHA, 489, 100),
                ('1.0.18', SHA, 21_000_000, 1)]:
            with self.subTest(base=base, run=run, attempt=attempt), self.assertRaises(ValueError):
                module.expected_version(base, revision, run, attempt)

    def test_android_version_code_limit_is_checked(self):
        _, code = module.expected_version('1.0.18', SHA, 20_998_999, 99)
        self.assertEqual(code, 2_099_999_999)
        with self.assertRaises(ValueError):
            module.expected_version('1.0.18', SHA, 20_999_000, 1)

    def test_apk_manifest_and_embedded_identity_must_agree(self):
        apk = self.root / 'test.apk'
        for asset_name in ['1.0.18+abcdef0.b489.1', '1.0.18']:
            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr('assets/yuybox-build.properties', f'version={asset_name}\n')
            with patch.object(module.subprocess, 'run') as process:
                process.return_value.stdout = self.badging()
                if asset_name == '1.0.18':
                    with self.assertRaises(ValueError):
                        module.check_apk(apk, 'aapt2', '1.0.18', SHA, 489)
                else:
                    module.check_apk(apk, 'aapt2', '1.0.18', SHA, 489)
                self.assertEqual(process.call_args.args[0], ['aapt2', 'dump', 'badging', str(apk)])


if __name__ == '__main__':
    unittest.main()
