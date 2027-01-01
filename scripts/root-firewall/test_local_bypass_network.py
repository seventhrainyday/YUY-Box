#!/usr/bin/env python3
"""Exercise production local-bypass rules with real packets in a disposable namespace."""
import os
from pathlib import Path
import select
import shutil
import socket
import subprocess
import sys
import tempfile


def command(*args, **kwargs):
    result = subprocess.run(args, capture_output=True, text=True, **kwargs)
    if result.returncode:
        print(result.stderr, file=sys.stderr)
        result.check_returncode()
    return result


def drops(family, chain='YB_R_PASS'):
    lines = command(family, '-t', 'filter', '-L', chain, '-n', '-v', '-x').stdout.splitlines()
    return sum(int(fields[0]) for line in lines if (fields := line.split()) and fields[0].isdigit() and 'DROP' in fields)


def send(family, address):
    # Only the sender has the managed UID; the fixture's listeners/controller stay root.
    source = '''import errno,os,socket,sys
os.setgid(10123); os.setuid(10123)
with socket.socket(int(sys.argv[1]),socket.SOCK_DGRAM) as sender:
 try: sender.sendto(b'yuy-local-bypass-fixture',(sys.argv[2],46134))
 except OSError as error:
  if error.errno not in (errno.EPERM,errno.EACCES): raise
'''
    command(sys.executable, '-c', source, str(family), address)


def inside():
    command('ip', 'link', 'set', 'lo', 'up')
    command('ip', 'link', 'add', 'fixture0', 'type', 'dummy')
    command('ip', 'addr', 'add', '192.0.2.1/24', 'dev', 'fixture0')
    # Keep a usable source when the tested address is removed. Otherwise route
    # selection fails before OUTPUT and cannot exercise the stale bypass rule.
    command('ip', 'addr', 'add', '198.51.100.1/32', 'dev', 'fixture0')
    command('ip', '-6', 'addr', 'add', '2001:db8::1/64', 'dev', 'fixture0', 'nodad')
    command('ip', 'link', 'set', 'fixture0', 'up')
    command('ip', 'route', 'add', 'default', 'dev', 'fixture0')
    command('ip', '-6', 'route', 'add', 'default', 'dev', 'fixture0')
    command('iptables', '-N', 'YUY_FIXTURE_FOREIGN')
    command('iptables', '-A', 'YUY_FIXTURE_FOREIGN', '-j', 'RETURN')
    command('iptables', '-t', 'mangle', '-N', 'YUY_COEXIST_FOREIGN')
    command('iptables', '-t', 'mangle', '-A', 'YUY_COEXIST_FOREIGN', '-m', 'mark', '--mark',
            '0x01000000/0x01000000', '-j', 'RETURN')
    command('iptables', '-t', 'mangle', '-A', 'YUY_COEXIST_FOREIGN', '-m', 'connmark', '--mark',
            '0x59550000/0xffff0000', '-j', 'RETURN')
    command('ip', '-4', 'rule', 'add', 'pref', '9000', 'fwmark', '0x01000000/0x01000000', 'lookup', '20200')
    command('ip', '-4', 'route', 'add', 'local', 'default', 'dev', 'lo', 'table', '20200')
    foreign_rules = command('ip', '-4', 'rule', 'show').stdout
    foreign_routes = command('ip', '-4', 'route', 'show', 'table', '20200').stdout
    foreign_chain = command('iptables', '-t', 'mangle', '-S', 'YUY_COEXIST_FOREIGN').stdout
    with tempfile.TemporaryDirectory(prefix='yuy-local-bypass-netns-') as name:
        base = Path(name)
        wrappers = base / 'bin'
        wrappers.mkdir()
        for family in ('iptables', 'ip6tables'):
            executable = shutil.which(family)
            assert executable
            wrapper = wrappers / family
            wrapper.write_text('#!' + sys.executable + '\n' +
                'import os,sys\n' +
                'if "addrtype" in sys.argv[1:]:\n' +
                ' print("Extension addrtype revision 0 not supported, missing kernel module",file=sys.stderr);sys.exit(2)\n' +
                'os.execv(' + repr(executable) + ',[' + repr(executable) + ',*sys.argv[1:]])\n')
            wrapper.chmod(0o700)
        work = base / 'work'
        work.mkdir()
        (work / 'plan.sh').write_text("APP_UID=10999\nSCOPE=allow\nSCOPE_UIDS='10123'\nCHANNEL_UIDS=''\n"
            "PORTS='12380'\nCORE=/bin/false\nOWNER_PID=1\nOWNER_START=1\nMODE=ROOT_REDIRECT\nENGINE=SING_BOX\n")
        script = Path(__file__).resolve().parents[2] / 'app/src/main/assets/root/control.sh'
        env = dict(os.environ, PATH=str(wrappers) + os.pathsep + os.environ['PATH'])

        def control(action, check=True):
            result = subprocess.run(['sh', str(script), str(work), action], env=env, capture_output=True, text=True, timeout=20)
            if check and result.returncode:
                print(result.stdout, file=sys.stderr)
                print(result.stderr, file=sys.stderr)
                result.check_returncode()
            return result

        probe = control('probe')
        assert 'ROOT_PROBE_OK' in probe.stdout and 'ROOT_LOCAL_BYPASS_FALLBACK' in probe.stdout
        installed = control('install')
        assert 'ROOT_RULES_INSTALLED' in installed.stdout and 'ROOT_LOCAL_BYPASS_FALLBACK' in installed.stdout
        assert 'ROOT_RULE_SELECTED mark=33554432 connmark=1498808320 table=20201 priority=8998 fallback_priority=8999' in installed.stdout, installed.stdout + installed.stderr
        allocation = (work / 'network.state').read_text()
        # Exercise upgrade/residual recovery without accepting chain names alone.
        (work / 'owned').unlink()
        (work / 'network.state').unlink()
        recovered = control('install')
        assert 'ROOT_RULE_RECOVERED source=signature' in recovered.stdout
        assert (work / 'network.state').read_text() == allocation
        before = drops('iptables', 'YB_R_HOLD')
        send(socket.AF_INET, '203.0.113.9')
        assert drops('iptables', 'YB_R_HOLD') > before, 'install did not retain its readiness gate'
        # Use live, process-owned sockets so production release verifies readiness.
        # Before release the full hold gate intentionally blocks even local traffic.
        source = '''import signal,socket
listeners=[]
for kind,port in ((socket.SOCK_DGRAM,12509),(socket.SOCK_STREAM,12509),(socket.SOCK_STREAM,12380)):
 listener=socket.socket(socket.AF_INET,kind); listener.bind(('127.0.0.1',port))
 if kind==socket.SOCK_STREAM: listener.listen()
 listeners.append(listener)
print('ready',flush=True)
signal.pause()
'''
        backend = subprocess.Popen([sys.executable, '-c', source], stdout=subprocess.PIPE, text=True)
        try:
            assert backend.stdout.readline().strip() == 'ready'
            start = Path('/proc/' + str(backend.pid) + '/stat').read_text().rsplit(') ', 1)[1].split()[19]
            (work / 'core.pid').write_text(str(backend.pid) + ' ' + start + '\n')
            released = control('release')
            assert 'ROOT_RUNNING' in released.stdout
            for family, address in ((socket.AF_INET, '127.0.0.2'), (socket.AF_INET, '192.0.2.1'),
                                    (socket.AF_INET6, '::1'), (socket.AF_INET6, '2001:db8::1')):
                with socket.socket(family, socket.SOCK_DGRAM) as listener:
                    listener.bind((address, 46134))
                    send(family, address)
                    assert select.select([listener], [], [], 2)[0], 'managed local traffic did not bypass capture'
                    assert listener.recv(256) == b'yuy-local-bypass-fixture'
            for family, address, firewall in ((socket.AF_INET, '192.0.2.2', 'iptables'),
                                              (socket.AF_INET, '10.23.45.67', 'iptables'),
                                              (socket.AF_INET, '203.0.113.9', 'iptables'),
                                              (socket.AF_INET6, '2001:db8::2', 'ip6tables')):
                before = drops(firewall)
                send(family, address)
                assert drops(firewall) > before, 'a managed remote/neighbor destination bypassed the active filter'
            command('ip', 'addr', 'del', '192.0.2.1/24', 'dev', 'fixture0')
            route = command('ip', '-4', 'route', 'get', '192.0.2.1', 'uid', '10123').stdout
            assert 'dev fixture0' in route and 'src 198.51.100.1' in route, 'fixture lost its usable remote route'
            before = drops('iptables')
            send(socket.AF_INET, '192.0.2.1')
            assert drops('iptables') > before, 'a removed interface address became a direct bypass'
            rejected = control('launch', check=False)
            assert rejected.returncode != 0 and 'ROOT_LAUNCH_REQUESTED' not in rejected.stdout
            assert 'ROOT_RULE_INSTALL_FAILED' in rejected.stdout, 'changed addresses did not invalidate readiness'
            assert (work / 'owned').exists()
            stopped = control('stop')
            assert 'ROOT_CLEANUP_CONFIRMED' in stopped.stdout
            backend.wait(timeout=5)
            assert not (work / 'owned').exists() and not (work / 'network.state').exists() and not list(work.glob('local-addresses.*'))
            for family in ('iptables', 'ip6tables'):
                assert 'YB_R_' not in command(family, '-S').stdout
            assert '-A YUY_FIXTURE_FOREIGN -j RETURN' in command('iptables', '-S').stdout
            assert foreign_rules == command('ip', '-4', 'rule', 'show').stdout
            assert foreign_routes == command('ip', '-4', 'route', 'show', 'table', '20200').stdout
            assert foreign_chain == command('iptables', '-t', 'mangle', '-S', 'YUY_COEXIST_FOREIGN').stdout
        finally:
            if backend.poll() is None:
                backend.kill()
            backend.wait(timeout=5)
            backend.stdout.close()
    print('ROOT_LOCAL_BYPASS_NETNS_CONFIRMED: local IPv4/IPv6, managed neighbors, address changes, precise cleanup')
    print('ROOT_RULE_COEXIST_NETNS_CONFIRMED: dynamic mark/connmark/table/priorities, residual recovery, preserved foreign objects')


def main():
    if sys.argv[1:] == ['--inside']:
        inside()
        return
    if sys.argv[1:] or os.geteuid() != 0:
        raise SystemExit('root is required; no host firewall rules are changed')
    namespace = 'yuy-local-bypass-' + str(os.getpid())
    command('ip', 'netns', 'add', namespace)
    try:
        subprocess.run(['ip', 'netns', 'exec', namespace, sys.executable, str(Path(__file__).resolve()), '--inside'], check=True, timeout=60)
    finally:
        command('ip', 'netns', 'del', namespace)


if __name__ == '__main__':
    main()
