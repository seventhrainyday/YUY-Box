import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from urllib.parse import quote

SCRIPT = Path(__file__).with_name("scan-evidence-credentials.py")
spec = importlib.util.spec_from_file_location("evidence_credentials", SCRIPT)
scanner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(scanner)


class EvidenceCredentialsTest(unittest.TestCase):
    def test_json_credentials_and_escaped_json_are_rejected(self):
        fixtures = [
            '{"password":"pw"}', '{"accessToken":"synthetic-value"}',
            '{"privateKey":"synthetic-key"}', r'{"pass\u0077ord":"synthetic-value"}',
            r'{\"password\":\"synthetic-value\"}',
        ]
        self.assert_rejected(fixtures)

    def test_encoded_subscription_tokens_are_rejected(self):
        fixtures = ["https://example.invalid/sub?access_token=synthetic-value",
                    "https://example.invalid/sub?refreshToken=synthetic-value",
                    "https://example.invalid/sub?%74oken%3Dsynthetic-value",
                    quote(quote("https://example.invalid/sub?token=synthetic-value", safe=""), safe="")]
        self.assert_rejected(fixtures)

    def test_node_links_are_rejected_even_in_nul_or_encoded_logs(self):
        fixtures = ["\0" + scheme + "://synthetic-user@example.invalid:443"
                    for scheme in ("ss", "ssr", "vmess", "vless", "trojan", "hy2", "tuic", "naive+https", "wg", "socks5")]
        fixtures.append(quote("vless://synthetic-user@example.invalid", safe=""))
        self.assert_rejected(fixtures)

    def assert_rejected(self, fixtures):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root, "log.png")
            for fixture in fixtures:
                with self.subTest(fixture=fixture):
                    path.write_text(fixture)
                    self.assertTrue(scanner.findings(path))

    def test_redacted_placeholders_and_prose_remain_usable(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root, "guide.md")
            path.write_text('ownership token 指纹化; ss://; {"password":"***"}; '
                            'token=<redacted>; {"token":"REDACTED"}; vless://uuid@host?...')
            self.assertEqual([], scanner.findings(path))

    def test_cli_fails_without_echoing_secret(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root, "trace.png")
            path.write_bytes(b'\0{"password":"synthetic-sensitive-value"}')
            result = subprocess.run([sys.executable, str(SCRIPT), root], capture_output=True, text=True)
            self.assertEqual(1, result.returncode)
            self.assertIn("[redacted]", result.stdout)
            self.assertNotIn("synthetic-sensitive-value", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
