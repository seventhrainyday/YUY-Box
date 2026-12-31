"""Use the tagged changelog section and this build's verified hashes for GitHub Releases."""
import os
from pathlib import Path
import re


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


if __name__ == '__main__':
    print(release_section(Path('CHANGELOG.md').read_text(encoding='utf-8'), os.environ['GITHUB_REF_NAME']))
    print('\n### 安装包校验\n')
    print(f"提交 `{os.environ['GITHUB_SHA']}`，构建记录 `{os.environ['GITHUB_RUN_ID']}`。")
    print(f"签名证书 SHA-256 为 `{os.environ['SIGNER_SHA256']}`。\n")
    print('```text', os.environ['SPLIT_HASHES'].strip(), '```', sep='\n')
