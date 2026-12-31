"""Use the tagged changelog section and this build's verified hashes for GitHub Releases."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import sys


MARKER = '<!-- yuybox-release:'
END = MARKER + 'end -->'
CHECKS = '### 安装包校验'


def release_section(changelog, tag):
    if not re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+', tag):
        raise ValueError('Expected a stable version tag')
    headings = list(re.finditer(r'^## (.+)$', changelog, re.MULTILINE))
    titles = [h.group(1) for h in headings]
    matching = [i for i, title in enumerate(titles)
                if re.fullmatch(re.escape(tag[1:]) + r'(?:\s*[（(].*[）)])?', title)]
    if len(matching) != 1:
        raise ValueError('Expected exactly one changelog section for the tag')
    i = matching[0]
    end = headings[i + 1].start() if i + 1 < len(headings) else len(changelog)
    body = changelog[headings[i].end():end].strip()
    if not body or any(marker in titles[i] for marker in ('开发分支', '已撤回')):
        raise ValueError('Changelog section is empty, in development or withdrawn')
    return body


def digest(text):
    return sha256(text.replace('\r\n', '\n').encode('utf-8')).hexdigest()


def merge_notes(existing, generated):
    """Preserve manual text outside the generated section, including its line endings."""
    if MARKER in generated:
        raise ValueError('Reserved release marker in changelog')
    block = f'{MARKER}begin {digest(generated)} -->\n{generated}\n{END}'
    if MARKER not in existing:
        if CHECKS in existing:
            raise ValueError('Review unmarked APK checksums before replacing assets')
        return (existing + '\n\n' if existing else '') + block

    match = re.search(re.escape(MARKER) + r'begin ([a-f0-9]{64}) -->\r?\n(.*?)\r?\n' +
                      re.escape(END), existing, re.DOTALL)
    if existing.count(MARKER) != 2 or not match or digest(match[2]) != match[1]:
        raise ValueError('Generated release notes were edited. Move manual changes outside the markers')
    return existing[:match.start()] + block + existing[match.end():]


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--existing', type=Path, help='gh release view --json body output')
    args = parser.parse_args()
    existing = json.loads(args.existing.read_text(encoding='utf-8'))['body'] if args.existing else ''
    section = release_section(Path('CHANGELOG.md').read_text(encoding='utf-8'), os.environ['GITHUB_REF_NAME'])
    generated = '\n'.join((section, '', CHECKS, '',
                           f"提交 `{os.environ['GITHUB_SHA']}`，构建记录 `{os.environ['GITHUB_RUN_ID']}`。",
                           f"签名证书 SHA-256 为 `{os.environ['SIGNER_SHA256']}`。", '',
                           '```text', os.environ['SPLIT_HASHES'].strip(), '```'))
    sys.stdout.write(merge_notes(existing, generated))
