#!/usr/bin/env python3
"""Compile and exercise the helper without root or changes to networking."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest


HERE = Path(__file__).resolve().parent


class RootBpfTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.compiler = shutil.which(os.environ.get("CC", "cc"))
        if cls.compiler is None:
            raise RuntimeError("host C compiler required; run this check on the CI runner")
        cls.work = tempfile.TemporaryDirectory(prefix="yuy-root-bpf-test-")
        cls.binary = Path(cls.work.name) / "root-bpf"
        cls.harness = Path(cls.work.name) / "test-bpf"
        common = [cls.compiler, "-std=c11", "-D_GNU_SOURCE", "-O2", "-Wall", "-Wextra", "-Werror"]
        subprocess.run(common + [str(HERE / "root_bpf.c"), "-o", str(cls.binary)], check=True)
        subprocess.run(common + ["-Wno-unused-function", str(HERE / "test_root_bpf.c"), "-o", str(cls.harness)], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.work.cleanup()

    def test_unprivileged_version(self):
        result = subprocess.run([self.binary, "--version"], text=True, capture_output=True, check=True)
        self.assertEqual(result.stdout, "YUY-Box root-bpf 1\n")
        self.assertEqual(result.stderr, "")

    def test_emitted_program_and_ownership(self):
        result = subprocess.run([self.harness], text=True, capture_output=True, check=True)
        self.assertIn("local-capture: PASS", result.stdout)

    def test_nonroot_network_actions_fail(self):
        if os.geteuid() == 0:
            return  # Never perform privileged host operations, including probe.
        result = subprocess.run([self.binary, "probe"], text=True, capture_output=True)
        self.assertEqual(result.returncode, 2)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr, "ROOT_BPF_PERMISSION_DENIED\n")


if __name__ == "__main__":
    unittest.main()
