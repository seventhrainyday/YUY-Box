import importlib.util
from pathlib import Path
import tempfile
import unittest
import warnings
import zipfile

spec = importlib.util.spec_from_file_location('build_identity', Path(__file__).with_name('assert-build-identity.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
SHA = 'a' * 40


class BuildIdentityTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def config(self, revision=SHA, dirty='false'):
        path = self.root / 'BuildConfig.java'
        path.write_text('public static final String SOURCE_REVISION = "' + revision + '";\n' +
                        'public static final boolean SOURCE_DIRTY = ' + dirty + ';\n')
        return path

    def apk(self, text=None, copies=1):
        path = self.root / 'fixture.apk'
        text = text if text is not None else f'revision={SHA}\ndirty=false\nversion=1.0.18\n'
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)
            with zipfile.ZipFile(path, 'w') as archive:
                for _ in range(copies):
                    archive.writestr('assets/yuybox-build.properties', text)
        return path

    def test_clean_apk_and_generated_code_match_checkout(self):
        module.check_config(self.config(), SHA)
        module.check_apk(self.apk('# deterministic properties\n' + f'revision={SHA}\ndirty=false\nversion=1.0.18\n'), SHA)

    def test_wrong_or_modified_build_config_is_rejected(self):
        for revision, dirty in [('b' * 40, 'false'), (SHA, 'true'), ('unknown', 'false')]:
            with self.subTest(revision=revision, dirty=dirty), self.assertRaises(ValueError):
                module.check_config(self.config(revision, dirty), SHA)

    def test_missing_and_duplicate_build_config_fields_are_rejected(self):
        for text in ['', self.config().read_text() * 2]:
            path = self.root / 'BuildConfig.java'
            path.write_text(text)
            with self.assertRaises(ValueError):
                module.check_config(path, SHA)

    def test_wrong_modified_or_unknown_apk_is_rejected(self):
        for revision, dirty in [('b' * 40, 'false'), (SHA, 'true'), ('unknown', 'false')]:
            with self.subTest(revision=revision, dirty=dirty), self.assertRaises(ValueError):
                module.check_apk(self.apk(f'revision={revision}\ndirty={dirty}\nversion=1.0.18\n'), SHA)

    def test_missing_duplicate_and_oversized_apk_identity_is_rejected(self):
        for text, copies in [('', 0), ('revision=' + SHA, 2), ('x' * 4097, 1)]:
            with self.subTest(copies=copies), self.assertRaises(ValueError):
                module.check_apk(self.apk(text, copies), SHA)

    def test_duplicate_keys_and_incomplete_identity_are_rejected(self):
        base = f'revision={SHA}\ndirty=false\nversion=1.0.18\n'
        for text in [base + 'revision=' + SHA, base + 'other=field\n', f'revision={SHA}\n',
                     base.replace('version=1.0.18', 'version=unknown'), base + 'malformed']:
            with self.subTest(text=text), self.assertRaises(ValueError):
                module.check_apk(self.apk(text), SHA)

    def test_invalid_expected_revision_is_rejected(self):
        for revision in ['', 'a' * 7, 'g' * 40, 'unknown']:
            with self.subTest(revision=revision), self.assertRaises(ValueError):
                module.check_apk(self.apk(), revision)


if __name__ == '__main__':
    unittest.main()
