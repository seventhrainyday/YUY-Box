import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("test_results", Path(__file__).with_name("summarize-test-results.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class TestResultsTest(unittest.TestCase):
    def test_commit_must_match_full_checked_out_head(self):
        head = "a" * 40
        with patch.object(module.subprocess, "check_output", return_value=head + "\n"):
            self.assertEqual(head, module.validate_commit(head))
            for invalid in ("b" * 40, head[:7], "HEAD", ""):
                with self.assertRaises(ValueError):
                    module.validate_commit(invalid)

    def test_counts_actual_cases_once_and_ignores_untrusted_totals(self):
        with tempfile.TemporaryDirectory() as root:
            Path(root, "TEST-sample.xml").write_text(
                '<testsuites tests="999"><testsuite><testcase name="ok"/>'
                '<testcase name="fail"><failure/></testcase>'
                '<testcase name="error"><error/></testcase>'
                '<testcase name="skip"><skipped/></testcase></testsuite></testsuites>')
            self.assertEqual(dict(tests=4, passed=1, failures=1, errors=1, skipped=1),
                module.summarize([root])["totals"])

    def test_missing_or_empty_reports_are_not_a_passing_run(self):
        with tempfile.TemporaryDirectory() as root:
            with self.assertRaises(ValueError):
                module.summarize([root])
            Path(root, "TEST-empty.xml").write_text('<testsuite tests="0"/>')
            with self.assertRaises(ValueError):
                module.summarize([root])


if __name__ == "__main__":
    unittest.main()
