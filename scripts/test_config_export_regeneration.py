from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest


class ConfigExportRegenerationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'scripts').mkdir()
        source = Path(__file__).with_name('test-config-export-regeneration.sh')
        self.script = self.root / 'scripts' / source.name
        shutil.copyfile(source, self.script)
        self.dirs = ('core-config/build/native-parser-configs', 'core-config/build/kernel-config-samples',
                     'core-config/build/root-tproxy-configs', 'core-config/build/root-runtime-configs')
        for name in self.dirs:
            folder = self.root / name
            folder.mkdir(parents=True)
            (folder / 'sample.json').write_text('fixture')
        self.gradle = self.root / 'gradlew'

    def run_regression(self, *, result='', content='fixture', generate=True, export='1', update='0'):
        lines = ['#!/usr/bin/env bash', 'set -eu']
        if generate:
            for name in self.dirs:
                lines += [f'mkdir -p {name}', f"printf '%s' '{content}' > {name}/sample.json"]
        lines.append(f"echo '> Task :core-config:test{result}'")
        self.gradle.write_text(chr(10).join(lines) + chr(10))
        self.gradle.chmod(0o700)
        env = dict(os.environ, YUYBOX_DUMP_KERNEL_CONFIGS=export, YUYBOX_UPDATE_GOLDEN=update)
        return subprocess.run(['bash', str(self.script)], env=env, capture_output=True).returncode

    def test_identical_regenerated_exports_pass(self):
        self.assertEqual(0, self.run_regression())

    def test_cached_or_up_to_date_task_is_rejected_even_with_outputs(self):
        for result in (' FROM-CACHE', ' UP-TO-DATE', ' NO-SOURCE', ' SKIPPED'):
            with self.subTest(result=result):
                self.assertNotEqual(0, self.run_regression(result=result))

    def test_missing_or_changed_exports_fail(self):
        self.assertNotEqual(0, self.run_regression(content='different'))
        self.assertNotEqual(0, self.run_regression(generate=False))

    def test_disabled_export_and_golden_maintenance_are_rejected(self):
        for export, update in (('0', '0'), ('1', '1'), ('1', 'unknown')):
            with self.subTest(export=export, update=update):
                self.assertNotEqual(0, self.run_regression(export=export, update=update))


if __name__ == '__main__':
    unittest.main()
