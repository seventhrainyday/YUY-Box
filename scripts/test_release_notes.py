from hashlib import sha256
from itertools import takewhile
import json
import os
from pathlib import Path
import subprocess
import tempfile
from textwrap import dedent
import unittest

from release_notes import CHECKS, END, merge_notes, release_section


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

    def test_refresh_preserves_manual_notes_and_line_endings(self):
        prefix = '手写说明  \r\n第二行'
        suffix = '\r\n\r\n### 注意事项\r\n结尾\r\n'
        old = prefix + '\r\n\r\n' + merge_notes('', 'old changes\nold hashes').replace('\n', '\r\n')
        updated = merge_notes(old + suffix, 'updated')
        self.assertEqual(prefix + '\r\n\r\n' + merge_notes('', 'updated') + suffix, updated)
        self.assertEqual(updated, merge_notes(updated, 'updated'))
        self.assertEqual(prefix + '\n\n' + merge_notes('', 'updated'), merge_notes(prefix, 'updated'))

    def test_ambiguous_or_edited_generated_section_is_never_overwritten(self):
        old = merge_notes('', 'generated')
        for body in (old.replace('generated', 'manual correction'), old.removesuffix(END),
                     END, old + old, 'unmarked\n' + CHECKS + '\nstale hashes'):
            with self.subTest(body=body), self.assertRaises(ValueError):
                merge_notes(body, 'updated')

    def test_release_step_syncs_notes_only_after_verified_upload(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / '.github/workflows/android.yml').read_text()
        step = workflow.split('      - name: Create or update GitHub Release\n', 1)[1]
        lines = step.split('        run: |\n', 1)[1].splitlines(keepends=True)
        script = dedent(''.join(takewhile(lambda s: not s.strip() or s.startswith(' ' * 10), lines)))
        fake_gh = '''
gh() {
  echo "$@" >> calls
  if [[ "$2" == "$FAIL" ]]; then return 1; fi
  if [[ "$2" == view ]]; then
    [[ "$*" == *"--json body"* ]] || return 1
    if grep -q '^release upload ' calls; then
      [[ "$FAIL" != refresh ]] || return 1
      cat refreshed.json
    elif [[ "$FAIL" == edited ]]; then
      cat edited.json
    else
      cat initial.json
    fi
  fi
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            (work / 'scripts').symlink_to(root / 'scripts')
            (work / 'CHANGELOG.md').write_text('## 1.0.18\nCurrent changes\n')
            old = merge_notes('Manual preface', 'Old notes')
            (work / 'initial.json').write_text(json.dumps({'body': old}))
            (work / 'refreshed.json').write_text(json.dumps({'body': old + '\nLast-minute edits'}))
            (work / 'edited.json').write_text(json.dumps({'body': old.replace('Old notes', 'User edit')}))
            folder = work / 'apks/apk/release'
            folder.mkdir(parents=True)
            hashes = []
            for abi in ('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'):
                apk = folder / f'app-{abi}-release.apk'
                apk.write_bytes(abi.encode())
                hashes.append(f'{sha256(apk.read_bytes()).hexdigest()}  {apk.name}')
            env = dict(PATH=os.environ['PATH'], RUNNER_TEMP=tmp, GITHUB_REPOSITORY='owner/test',
                       GITHUB_REF_NAME='v1.0.18', GITHUB_SHA='a' * 40, GITHUB_RUN_ID='123',
                       SIGNER_SHA256='b' * 64, SPLIT_HASHES='\n'.join(hashes))
            update = ['view', 'upload', 'view', 'edit']
            for fail, expected in (('view', ['view', 'create']), ('', update), ('edited', ['view']),
                                   ('upload', ['view', 'upload']), ('refresh', update[:-1]),
                                   ('edit', update), ('checksum', [])):
                with self.subTest(fail=fail):
                    if fail == 'checksum':
                        (folder / 'app-x86-release.apk').write_bytes(b'changed')
                    calls = work / 'calls'
                    calls.write_text('')
                    result = subprocess.run(['bash', '-c', fake_gh + script], cwd=work,
                                            env=dict(env, FAIL=fail), capture_output=True, text=True)
                    self.assertEqual(fail in ('', 'view'), result.returncode == 0, result.stderr)
                    commands = calls.read_text().splitlines()
                    self.assertEqual(expected, [cmd.split()[1] for cmd in commands])
                    if not expected:
                        continue
                    if expected[-1] == 'create':
                        self.assertIn('--verify-tag', commands[-1])
                    if expected[-1] in ('create', 'edit'):
                        self.assertIn(f'--notes-file {tmp}/notes.md', commands[-1])
                        notes = (work / 'notes.md').read_text()
                        self.assertIn('Current changes', notes)
                        self.assertNotIn('Old notes', notes)
                        self.assertEqual(1, notes.count(END))
                        if expected[-1] == 'edit':
                            self.assertTrue(notes.startswith('Manual preface'))
                            self.assertTrue(notes.endswith('Last-minute edits'))
                        for field in ('GITHUB_SHA', 'GITHUB_RUN_ID', 'SIGNER_SHA256', 'SPLIT_HASHES'):
                            self.assertIn(env[field], notes)
