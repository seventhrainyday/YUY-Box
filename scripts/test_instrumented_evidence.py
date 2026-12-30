from pathlib import Path
import os
import subprocess
import tempfile
import unittest


class InstrumentedEvidenceTest(unittest.TestCase):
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
