#!/usr/bin/env python3
"""Exercise the real classifier in a disposable Linux network namespace."""
import fcntl
import os
from pathlib import Path
import select
import socket
import struct
import subprocess
import sys
import tempfile


def command(*args, **kwargs):
    result = subprocess.run(args, capture_output=True, **kwargs)
    if result.returncode:
        # This process runs only in the disposable fixture namespace, with no node data.
        error = result.stderr.decode(errors='replace') if isinstance(result.stderr, bytes) else result.stderr
        print(error, file=sys.stderr)
        if len(args) > 1 and args[1] in ('attach', 'verify'):
            subprocess.run(['tc', '-details', 'filter', 'show', 'dev', 'lo', 'egress'], check=False)
        result.check_returncode()
    return result


def inside(binary, mark):
    os.environ['YUY_ROOT_CAPTURE_MARK'] = str(mark)
    mark_match = f'{hex(mark)}/{hex(mark)}'
    # These net.* sysctls belong only to this disposable namespace. Avoid
    # unrelated IPv6 DAD/RA packets preceding the IPv4 capture under test.
    for scope in ('all', 'default'):
        Path(f'/proc/sys/net/ipv6/conf/{scope}/disable_ipv6').write_text('1\n')
    command('ip', 'link', 'set', 'lo', 'up')
    command('ip', 'link', 'add', 'testuplink', 'type', 'dummy')
    command('ip', 'addr', 'add', '192.0.2.1/24', 'dev', 'testuplink')
    command('ip', 'link', 'set', 'testuplink', 'up')
    command('ip', 'route', 'add', 'default', 'dev', 'testuplink')
    fd = os.open('/dev/net/tun', os.O_RDWR | os.O_NONBLOCK)
    try:
        fcntl.ioctl(fd, 0x400454ca, struct.pack('16sH', b'yuyrtun', 0x0001 | 0x1000))
        command('ip', 'addr', 'add', '172.19.0.1/30', 'dev', 'yuyrtun')
        command('ip', 'link', 'set', 'yuyrtun', 'up')
        command('ip', 'route', 'add', 'local', 'default', 'dev', 'lo', 'table', '20200')
        command('ip', 'rule', 'add', 'pref', '9000', 'fwmark', mark_match, 'lookup', '20200')
        command('iptables', '-t', 'mangle', '-A', 'OUTPUT', '-p', 'udp', '--dport', '46123',
                '-j', 'MARK', '--set-xmark', mark_match)
        command('iptables', '-t', 'mangle', '-A', 'PREROUTING', '-m', 'mark', '--mark',
                mark_match, '-j', 'DROP')
        with tempfile.TemporaryDirectory(prefix='yuy-bpf-kernel-') as directory:
            command(binary, 'probe')
            command(binary, 'attach', 'yuyrtun', directory)
            command(binary, 'verify', 'yuyrtun', directory)
            assert (Path(directory) / 'bpf.state').read_text().splitlines()[0].endswith(' ' + str(mark))
            other_mark = 0x02000000 if mark == 0x01000000 else 0x01000000
            mismatch_env = dict(os.environ, YUY_ROOT_CAPTURE_MARK=str(other_mark))
            mismatch = subprocess.run([binary, 'verify', 'yuyrtun', directory],
                                      env=mismatch_env, capture_output=True)
            assert mismatch.returncode != 0, 'verify accepted a different capture mark'
            duplicate = subprocess.run([binary, 'attach', 'yuyrtun', directory], capture_output=True)
            assert duplicate.returncode != 0, 'duplicate attach replaced the owned filter'
            command(binary, 'verify', 'yuyrtun', directory)
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sender:
                sender.bind(('192.0.2.1', 0))
                sender.sendto(b'yuy-bpf-kernel-test', ('203.0.113.10', 46123))
                assert select.select([fd], [], [], 3)[0], 'marked IPv4 did not reach the userspace TUN'
                packet = os.read(fd, 65536)
                ihl = (packet[0] & 15) * 4
                assert packet[0] >> 4 == 4 and packet[9] == 17, (
                    'unexpected TUN framing', packet[0] >> 4, len(packet))
                assert packet[16:20] == socket.inet_aton('203.0.113.10')
                assert struct.unpack_from('!H', packet, ihl + 2)[0] == 46123
                assert packet[ihl + 8:] == b'yuy-bpf-kernel-test'
                # A foreign later filter must survive our exact owned-filter detach.
                command('tc', 'filter', 'add', 'dev', 'lo', 'egress', 'pref', '2',
                        'protocol', 'all', 'matchall', 'action', 'pass')
                command(binary, 'verify', 'yuyrtun', directory)
                # Recovery uses the persisted program identity, even if a new plan chose another mark.
                command(binary, 'detach', directory, env=mismatch_env)
                command(binary, 'detach', directory)
                filters = command('tc', 'filter', 'show', 'dev', 'lo', 'egress', text=True).stdout
                assert 'pref 2' in filters and 'yuyrtcap' not in filters
                assert not (Path(directory) / 'bpf.state').exists()
                sender.sendto(b'yuy-bpf-removed', ('203.0.113.10', 46123))
                assert not select.select([fd], [], [], 0.3)[0], 'detached classifier still captured traffic'
                drops = command('iptables', '-t', 'mangle', '-L', 'PREROUTING', '-n', '-v', '-x', text=True).stdout
                assert any(line.split()[0].isdigit() and int(line.split()[0]) > 0 and
                           'DROP' in line for line in drops.splitlines()), 'missing fail-closed fallback drop'
    finally:
        os.close(fd)
    print('ROOT_BPF_NETNS_CONFIRMED: redirect, duplicate rejection, foreign filter preservation, detach, fallback drop')
    print(f'ROOT_BPF_DYNAMIC_MARK_CONFIRMED mark={mark}')


def main():
    if len(sys.argv) == 4 and sys.argv[1] == '--inside':
        inside(sys.argv[2], int(sys.argv[3]))
        return
    if len(sys.argv) != 2 or os.geteuid() != 0:
        raise SystemExit('root and a compiled helper are required')
    binary = str(Path(sys.argv[1]).resolve(strict=True))
    namespace = 'yuy-bpf-test-' + str(os.getpid())
    for mark in (0x01000000, 0x02000000):
        command('ip', 'netns', 'add', namespace)
        try:
            subprocess.run(['ip', 'netns', 'exec', namespace, sys.executable,
                            str(Path(__file__).resolve()), '--inside', binary, str(mark)],
                           check=True, timeout=40)
        finally:
            command('ip', 'netns', 'del', namespace)


if __name__ == '__main__':
    main()
