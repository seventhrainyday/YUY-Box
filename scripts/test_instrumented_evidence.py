from pathlib import Path
import os
import subprocess
import tempfile
import unittest


class InstrumentedEvidenceTest(unittest.TestCase):
    def test_scale_only_the_disposable_api34_display_and_verify_both_overrides(self):
        script = Path(__file__).with_name("prepare-preview-display.sh").resolve()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "adb"
            adb.write_text('''#!/usr/bin/env bash
set -eu
case "$*" in
  'shell getprop ro.kernel.qemu') echo "$EMULATOR" ;;
  'shell wm size 720x1600') touch size ;;
  'shell wm density 280') touch density ;;
  'shell wm size') test -f size && echo 'Override size: 720x1600' ;;
  'shell wm density') test -f density && echo "Override density: $DPI" ;;
  *) exit 3 ;;
esac
''')
            adb.chmod(0o755)

            def run(api, emulator="1", dpi="280", ci="true"):
                env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", GITHUB_ACTIONS=ci,
                           EMULATOR=emulator, DPI=dpi)
                return subprocess.run(["bash", str(script), api], cwd=root, env=env, capture_output=True).returncode

            self.assertEqual(0, run("26"))
            self.assertNotEqual(0, run("34", emulator="0"))
            self.assertNotEqual(0, run("34", ci="false"))
            self.assertFalse((root / "size").exists() or (root / "density").exists())
            self.assertNotEqual(0, run("34", dpi="420"))
            self.assertEqual(0, run("34"))

    def test_capture_runs_before_retained_app_is_removed_and_only_after_tests_pass(self):
        runner = Path(__file__).with_name("run-instrumented-evidence.sh").resolve()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            gradle = root / "gradlew"
            gradle.write_text('''#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$@" > gradle-args.txt
if [[ "${TEST_GRADLE_FAIL:-false}" == true ]]; then exit 7; fi
for arg in "$@"; do
  if [[ "$arg" == -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true ]]; then
    touch installed-app-with-screenshots
  fi
done
''')
            gradle.chmod(0o755)
            (root / "scripts/collect-appearance-screenshots.sh").write_text('''#!/usr/bin/env bash
set -euo pipefail
test -f installed-app-with-screenshots
touch collected
''')
            (root / "scripts/collect-ui-screen-previews.sh").write_text('''#!/usr/bin/env bash
set -euo pipefail
test -f installed-app-with-screenshots
test -f collected
touch previews-collected
''')
            result = subprocess.run(["bash", str(runner), "--write-verification-metadata", "sha256"], cwd=root)
            self.assertEqual(0, result.returncode)
            self.assertTrue((root / "collected").exists())
            self.assertTrue((root / "previews-collected").exists())
            args = (root / "gradle-args.txt").read_text().splitlines()
            self.assertIn("--write-verification-metadata", args)
            self.assertIn("sha256", args)
            self.assertIn(":app:connectedDebugAndroidTest", args)
            (root / "collected").unlink()
            (root / "previews-collected").unlink()
            result = subprocess.run(["bash", str(runner)], cwd=root, env={**os.environ, "TEST_GRADLE_FAIL": "true"})
            self.assertEqual(7, result.returncode)
            self.assertFalse((root / "collected").exists())
            self.assertFalse((root / "previews-collected").exists())


if __name__ == "__main__":
    unittest.main()
