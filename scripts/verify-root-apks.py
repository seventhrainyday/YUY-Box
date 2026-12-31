#!/usr/bin/env python3
"""Verify that each packaged split carries its own runnable ELF, never a shared-library placeholder."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

MACHINES = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'x86': (1, 3), 'x86_64': (2, 62)}


def verify(path):
    with zipfile.ZipFile(path) as apk:
        entries = [n for n in apk.namelist() if n.startswith('lib/') and n.endswith('/libyuyroot.so')]
        if len(entries) != 1:
            raise ValueError('Expected exactly one privileged executable per ABI split')
        abi = entries[0].split('/')[1]
        data = apk.read(entries[0])
        elf_class, machine = MACHINES[abi]
        if len(data) < 64 or data[:4] != b'\x7fELF' or data[4] != elf_class or data[5] != 1:
            raise ValueError('Privileged executable has invalid ELF format')
        file_type, actual_machine = struct.unpack_from('<HH', data, 16)
        entry = struct.unpack_from('<Q' if elf_class == 2 else '<I', data, 24)[0]
        if file_type not in (2, 3) or actual_machine != machine or entry == 0:
            raise ValueError('Privileged executable is not runnable for this ABI')
        return {'apk': path.name, 'abi': abi, 'rootExecutableSha256': hashlib.sha256(data).hexdigest(), 'bytes': len(data)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path, nargs='+')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--revision', required=True)
    args = parser.parse_args()
    records = [verify(p) for p in args.apk]
    if len({r['abi'] for r in records}) != 4:
        parser.error('All four ABI executables are required')
    args.output.write_text(json.dumps({'revision': args.revision, 'splits': records}, indent=2) + '\n')
    print('ROOT_PACKAGED_ELF_CONFIRMED: four ABI executables')


if __name__ == '__main__': main()
