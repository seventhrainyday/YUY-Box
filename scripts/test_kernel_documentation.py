"""Keep the active device matrix aligned with the versions built into the app."""
from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]


def read(relative):
    return (ROOT / relative).read_text(encoding="utf-8")


class KernelDocumentationTest(unittest.TestCase):
    def setUp(self):
        source = read("core-model/src/main/kotlin/com/yuybox/core/model/Protocols.kt")
        pins = dict(re.findall(r'const val (\w+_VERSION): String = "([\d.]+)"', source))
        self.versions = {
            "SB": "sing-box " + pins["KERNEL_VERSION"],
            "MH": "Mihomo v" + pins["MIHOMO_VERSION"],
            "XR": "Xray v" + pins["XRAY_VERSION"],
        }

    def test_current_device_matrix_and_chain_cases(self):
        # Historical parser results and version-specific checklists must keep their old pins.
        rows = {}
        for line in read("ACCEPTANCE.md").splitlines():
            if line.startswith("| "):
                cells = [cell.strip() for cell in line.split("|")]
                rows[cells[1]] = cells[2]
        for code, expected in self.versions.items():
            for probe in ("IP", "TCP", "UDP", "DNS", "STRUCT"):
                self.assertEqual(expected, rows[f"CH-{code}-{probe}"])
                if probe != "STRUCT":
                    for mode in ("GL", "RU", "DI"):
                        self.assertEqual(expected, rows[f"{code}-{mode}-{probe}"])

    def test_version_headers_and_evidence_template(self):
        for path, header in (
            ("README.md", "> 支持 "),
            ("FEATURE_MATRIX.md", "## 三内核能力矩阵"),
            ("core-config/src/test/resources/engine-capability-matrix.md", "| 协议 |"),
            ("ACCEPTANCE.md", "| 钉版内核 |"),
            ("ACCEPTANCE.md", "| VER-UI |"),
            ("scripts/acceptance/evidence-template.md", "- 当前内核与版本"),
        ):
            with self.subTest(path=path, header=header):
                line = next((s for s in read(path).splitlines() if s.startswith(header)), "")
                for expected in self.versions.values():
                    self.assertRegex(line.replace("`", ""), re.escape(expected) + r"(?![\d.])")
