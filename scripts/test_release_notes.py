from pathlib import Path
import unittest

from release_notes import release_section


class ReleaseNotesTest(unittest.TestCase):
    def test_exact_version_with_subheadings_only(self):
        text = '## 1.0.180\nnewer\n## 1.0.18（2026-12-31）\n### 安装\ncontent\n## 1.0.17\nolder'
        self.assertEqual('### 安装\ncontent', release_section(text, 'v1.0.18'))
        self.assertEqual('older', release_section(text, 'v1.0.17'))

    def test_no_release_for_unfinished_or_ambiguous_entries(self):
        for text in ('## 1.0.180\nother', '## 1.0.18-beta\npreview', '## 1.0.18\n',
                     '## 1.0.18（已撤回）\nold', '## 1.0.18（开发分支）\ndraft',
                     '## 1.0.18\na\n## 1.0.18\nb'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                release_section(text, 'v1.0.18')

    def test_current_build_has_release_notes(self):
        root = Path(__file__).resolve().parents[1]
        notes = release_section((root / 'CHANGELOG.md').read_text(), 'v1.0.18')
        self.assertIn('x86_64', notes)
        self.assertIn('PACKAGE', notes)
