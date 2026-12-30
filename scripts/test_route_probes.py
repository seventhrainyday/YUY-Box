from pathlib import Path
import os
import subprocess
import tempfile
import unittest


class RouteProbeTest(unittest.TestCase):
    def test_disposable_keys_with_empty_home_and_fail_closed_verification(self):
        runner = Path(__file__).parent / "app-route/run.sh"
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sdk = root / "build-tools/37.0.0"
            sdk.mkdir(parents=True)
            (root / "platforms").mkdir()
            (root / "platforms/android.jar").touch()
            env = {**os.environ, "PATH": f"{sdk}:{os.environ['PATH']}", "HOME": temp,
                   "ANDROID_HOME": temp, "GITHUB_ACTIONS": "true", "TMPDIR": temp}

            def tool(name, body):
                path = sdk / name
                path.write_text("#!/usr/bin/env bash\nset -eu\n" + body)
                path.chmod(0o755)

            for name in ("javac", "d8", "aapt2", "zip"):
                tool(name, "exit 0")
            tool("keytool", '''[[ $1 == -genkeypair && $2 == -keystore && -n $PROBE_STORE_PASS ]]
echo "$3" > key-location
touch "$3"''')
            tool("apksigner", '''case $1 in
    sign) [[ $2 == --ks && -f $3 && $3 == "$(cat key-location)" && $5 == env:PROBE_STORE_PASS ]] ;;
    verify) exit "$VERIFY_STATUS" ;;
    *) exit 12 ;;
esac''')
            # Stop immediately after the second probe, before the Android test runner.
            tool("adb", '''if [[ $1 == shell && $2 == getprop ]]; then echo 1
elif [[ $1 == install ]]; then echo "${4##*/}" >> installs
    if [[ $4 == */control.apk ]]; then exit 42; fi
else exit 13; fi''')
            for status, expected in ((17, 17), (0, 42)):
                result = subprocess.run(["bash", str(runner.resolve())], cwd=root,
                                        env={**env, "VERIFY_STATUS": str(status)})
                self.assertEqual(expected, result.returncode)
                self.assertFalse(Path((root / "key-location").read_text().strip()).exists())
            self.assertEqual(["selected.apk", "control.apk"], (root / "installs").read_text().splitlines())
