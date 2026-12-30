from pathlib import Path
import subprocess
import unittest


class FinalValidationModeTest(unittest.TestCase):
    def test_only_explicit_normal_mode_can_reach_release(self):
        script = Path(__file__).with_name("assert-final-validation-mode.sh")
        for flags in (("false", "false"), ("true", "false"), ("false", "true"),
                      ("true", "true"), ("", "false"), ("false", "unknown"), ()):
            with self.subTest(flags=flags):
                result = subprocess.run(["bash", str(script), *flags], capture_output=True)
                self.assertEqual(0 if flags == ("false", "false") else 1, result.returncode)


if __name__ == "__main__":
    unittest.main()
