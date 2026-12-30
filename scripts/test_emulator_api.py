from pathlib import Path
import os
import subprocess
import tempfile
import unittest


class EmulatorApiTest(unittest.TestCase):
    def test_records_actual_runtime_and_rejects_wrong_or_missing_device(self):
        script = Path(__file__).with_name("assert-emulator-api.sh").resolve()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "adb"
            adb.write_text('''#!/usr/bin/env bash
set -euo pipefail
[[ "${TEST_ADB_FAIL:-0}" == 0 ]] || exit 8
case "$*" in
  'shell getprop ro.build.version.sdk') printf '%s\\r\\n' "$TEST_API" ;;
  'shell getprop ro.product.cpu.abi') printf '%s\\r\\n' "$TEST_ABI" ;;
  *) exit 9 ;;
esac
''')
            adb.chmod(0o755)
            for expected, actual, abi, fail, ok in (
                ("26", "26", "x86_64", "0", True),
                ("34", "34", "x86_64", "0", True),
                ("26", "34", "x86_64", "0", False),
                ("26", "26", "arm64-v8a", "0", False),
                ("26", "26", "x86_64", "1", False),
                ("26", "", "x86_64", "0", False),
                ("invalid", "26", "x86_64", "0", False),
            ):
                with self.subTest(expected=expected, actual=actual, abi=abi, fail=fail):
                    output = root / "device.txt"
                    output.unlink(missing_ok=True)
                    result = subprocess.run(
                        ["bash", str(script), expected, str(output)],
                        env={**os.environ, "PATH": f"{root}:{os.environ['PATH']}",
                             "TEST_API": actual, "TEST_ABI": abi, "TEST_ADB_FAIL": fail},
                        capture_output=True, text=True)
                    self.assertEqual(ok, result.returncode == 0, result.stderr)
                    self.assertEqual(ok, output.exists())
                    if ok:
                        self.assertEqual(f"api={actual}\nabi=x86_64\n", output.read_text())


if __name__ == "__main__":
    unittest.main()
