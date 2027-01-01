#!/usr/bin/env python3
"""Verify that each packaged split carries its own runnable ELF, never a shared-library placeholder."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

MACHINES = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'x86': (1, 3), 'x86_64': (2, 62)}
EXECUTABLES = ('libyuyroot.so', 'libyuyroot_mihomo.so', 'libyuyroot_xray.so',
               'libyuyroot_bridge.so', 'libyuyroot_bpf.so')


def verify_elf(data, abi):
    elf_class, machine = MACHINES[abi]
    if len(data) < 64 or data[:4] != b'\x7fELF' or data[4] != elf_class or data[5:7] != b'\x01\x01':
        raise ValueError('Privileged executable has invalid ELF format')
    file_type, actual_machine = struct.unpack_from('<HH', data, 16)
    entry = struct.unpack_from('<Q' if elf_class == 2 else '<I', data, 24)[0]
    if file_type != 3 or actual_machine != machine or entry == 0:
        raise ValueError('Privileged executable is not Android PIE for this ABI')
    if elf_class == 2:
        phoff = struct.unpack_from('<Q', data, 32)[0]
        phsize, count = struct.unpack_from('<HH', data, 54)
        expected_size = 56
    else:
        phoff = struct.unpack_from('<I', data, 28)[0]
        phsize, count = struct.unpack_from('<HH', data, 42)
        expected_size = 32
    if not count or phsize != expected_size or phoff < (64 if elf_class == 2 else 52) or phoff + phsize * count > len(data):
        raise ValueError('Privileged executable has invalid program headers')
    entry_segment = False
    interpreters = []
    for index in range(count):
        values = struct.unpack_from('<IIQQQQQQ' if elf_class == 2 else '<IIIIIIII', data, phoff + phsize * index)
        if elf_class == 2:
            kind, flags, offset, address, _, size, memory_size, _ = values
        else:
            kind, offset, address, _, size, memory_size, flags, _ = values
        if offset + size > len(data) or size > memory_size:
            raise ValueError('Privileged executable has a truncated segment')
        if kind == 1 and flags & 1 and address <= entry < address + size:
            entry_segment = True
        if kind == 3:
            interpreters.append(data[offset:offset + size])
    interpreter = b'/system/bin/linker64\x00' if elf_class == 2 else b'/system/bin/linker\x00'
    if not entry_segment or interpreters != [interpreter]:
        raise ValueError('Privileged executable lacks an Android interpreter or executable entry point')
    return {'sha256': hashlib.sha256(data).hexdigest(), 'bytes': len(data)}


def verify(path):
    with zipfile.ZipFile(path) as apk:
        entries = [n for n in apk.namelist() if n.startswith('lib/') and n.rsplit('/', 1)[-1].startswith('libyuyroot')]
        abis = {n.split('/')[1] for n in entries}
        if len(abis) != 1 or not abis.issubset(MACHINES):
            raise ValueError('Expected one supported ABI per root executable split')
        abi = abis.pop()
        expected = {f'lib/{abi}/{name}' for name in EXECUTABLES}
        if len(entries) != len(expected) or set(entries) != expected:
            raise ValueError('Missing, duplicate or unexpected privileged executable')
        records = {name: verify_elf(apk.read(f'lib/{abi}/{name}'), abi) for name in EXECUTABLES}
        return {'apk': path.name, 'sha256': hashlib.sha256(path.read_bytes()).hexdigest(),
                'abi': abi, 'executables': records}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path, nargs='+')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--revision', required=True)
    args = parser.parse_args()
    records = [verify(p) for p in args.apk]
    if len(records) != 4 or {r['abi'] for r in records} != set(MACHINES):
        parser.error('All four ABI executables are required')
    args.output.write_text(json.dumps({'revision': args.revision, 'splits': records}, indent=2) + '\n')
    print('ROOT_PACKAGED_ELF_CONFIRMED: five executables in each of four ABI splits')


if __name__ == '__main__': main()
