"""Execute the production shell against a stateful command adapter, with real failure exits.
No network namespace or host firewall is modified. This is control-flow evidence only.
"""
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
CONTROL_SCRIPT = (ROOT / 'app/src/main/assets/root/control.sh').read_bytes()
ADAPTER = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
p=Path(os.environ['YUY_ROOT_TEST_STATE']); s=json.loads(p.read_text())
a=sys.argv[1:]; tool=Path(sys.argv[0]).name
s['calls'].append([tool]+a)
def done(code=0, output='', error=''):
 p.write_text(json.dumps(s)); print(output, end=''); print(error,end='',file=sys.stderr); sys.exit(code)
call=' '.join([tool]+a)
for pattern,details in json.loads(os.environ.get('YUY_ROOT_FAILURES','{}')).items():
 if pattern in call: done(details[0],error=details[1])
if os.environ.get('YUY_ROOT_FAIL') and os.environ['YUY_ROOT_FAIL'] in call:
 done(91,error=os.environ.get('YUY_ROOT_FAIL_STDERR','injected adapter failure\n'))
if tool=='id': done(output=os.environ.get('YUY_ROOT_UID','0')+'\n')
if tool in ('cat','rmdir','rm'):
 import subprocess
 result=subprocess.run(['/bin/'+tool,*a],capture_output=True,text=True)
 done(result.returncode,result.stdout,result.stderr)
if tool=='root-core':
 s['native_asset_dir']=os.environ.get('XRAY_LOCATION_ASSET')
 done(71)  # Refuse the fixture config before a supervisor can be spawned.
if tool=='root-bpf':
 if a[:1]==['probe']: done(output='ROOT_BPF_PROBE_OK\n')
 if a[:1]==['detach']:
  journal=Path(a[1])/'bpf.state'
  if not os.environ.get('YUY_ROOT_BPF_LEAVE_STATE'): journal.unlink(missing_ok=True)
  done(output='ROOT_BPF_DETACHED\n')
 done(2)
if tool=='ip':
 if a==['-o','-4','addr','show']:
  done(output=s.get('addresses4','1: lo    inet 127.0.0.1/8 scope host lo\n2: wlan0    inet 192.0.2.2/24 brd 192.0.2.255 scope global wlan0\n'))
 if a==['-o','-6','addr','show']:
  done(output=s.get('addresses6','1: lo    inet6 ::1/128 scope host\n2: wlan0    inet6 fe80::2/64 scope link\n2: wlan0    inet6 2001:db8::2/64 scope global\n'))
 if a==['-4','-N','route','show','table','all']:
  own_table=s.get('route_table','20200')
  own='local default dev lo table '+own_table+' scope host\n' if s['route'] else ''
  routes=[]
  for table,route in s.get('foreign_routes',{}).items():
   fields=route.split()
   if 'table' in fields: fields[fields.index('table')+1]=table
   routes.append(' '.join(fields)+'\n')
  done(output=own+''.join(routes))
 if a[:4]==['-4','rule','show'] or a[:3]==['-4','rule','show']: done(output='\n'.join(s['rules'])+'\n' if s['rules'] else '')
 if a[:3]==['-4','route','show']:
  table=a[a.index('table')+1]
  own_table=s.get('route_table','20200')
  own='local default dev lo table '+s.get('table_name',own_table)+' scope host\n' if s['route'] else ''
  foreign=s.get('foreign_routes',{})
  if table=='all': done(output=own+''.join(foreign.values()))
  selected=(own if table==own_table else '')+foreign.get(table,'')
  if selected: done(output=selected)
  done(2)
 if a[:3]==['-4','route','replace']:
  s['route']=True; s['route_table']=a[a.index('table')+1]; done()
 if a[:3]==['-4','route','del']:
  table=a[a.index('table')+1]
  if table==s.get('route_table','20200') and s['route']: s['route']=False; done()
  if table in s.get('foreign_routes',{}): del s['foreign_routes'][table]; done()
  done(2)
 if a[:3]==['-4','rule','add']:
  n=a[a.index('pref')+1]
  value=a[a.index('fwmark')+1]
  mark='/'.join(hex(int(part,0)) for part in value.split('/'))
  line=n+': from all fwmark '+mark+' '+('unreachable' if 'unreachable' in a else 'lookup '+a[a.index('lookup')+1])
  if line in s['rules']: done(2)
  s['rules'].append(line); done()
 if a[:3]==['-4','rule','del']:
  n=a[a.index('pref')+1]; value=a[a.index('fwmark')+1]
  mark='/'.join(hex(int(part,0)) for part in value.split('/'))
  expected=n+': from all fwmark '+mark+' '+('unreachable' if 'unreachable' in a else 'lookup '+a[a.index('lookup')+1])
  if expected not in s['rules']: done(2)
  s['rules'].remove(expected); done()
 done(2)
if tool not in ('iptables','ip6tables'): done(2)
if a[:2]==['-w','5']: a=a[2:]
table=a[1]; a=a[2:]; op=a[0]; chains=s['chains'].setdefault(tool+':'+table, {'OUTPUT':[], 'PREROUTING':[]})
if op=='-S':
 names=[a[1]] if len(a)>1 else list(chains)
 done(output=''.join(('-N '+n+'\n' if n not in ('OUTPUT','PREROUTING') else '')+''.join('-A '+n+' '+' '.join(r)+'\n' for r in chains[n]) for n in names if n in chains))
if op=='-nL': done(0 if a[1] in chains else 1)
name=a[1]
if op=='-N':
 if name in chains: done(1)
 chains[name]=[]; done()
if name not in chains: done(1)
if op=='-F': chains[name]=[]; done()
if op=='-X':
 if chains[name] or any('-j' in r and r[r.index('-j')+1]==name for rs in chains.values() for r in rs): done(1)
 del chains[name]; done()
rule=a[2:]
if op=='-I': rule=rule[1:]
if op=='-C': done(0 if rule in chains[name] else 1)
if op=='-D':
 if rule not in chains[name]: done(1)
 chains[name].remove(rule); done()
if op in ('-A','-I'):
 if op=='-A': chains[name].append(rule)
 else: chains[name].insert(0,rule)
 done()
done(2)
'''


class RootFirewallTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='yuy-root-shell-')
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.bin = self.base / 'bin'; self.bin.mkdir()
        self.work = self.base / 'work'; self.work.mkdir()
        (self.work / 'control.sh').write_bytes(CONTROL_SCRIPT)
        self.state = self.base / 'state.json'
        self.state.write_text(json.dumps({'chains': {}, 'rules': [], 'route': False, 'calls': []}))
        for tool in ('iptables', 'ip6tables', 'ip', 'id', 'cat', 'root-bpf', 'root-core'):
            path = self.bin / tool; path.write_text(ADAPTER.replace('#!/usr/bin/env python3', '#!' + sys.executable, 1)); path.chmod(0o700)
        (self.work / 'plan.sh').write_text("APP_UID=10999\nSCOPE=allow\nSCOPE_UIDS='10123'\nCHANNEL_UIDS='10123'\nPORTS='12380 12381'\nCORE=/bin/false\nOWNER_PID=1\nOWNER_START=1\n")

    def run_control(self, action, failure=None, arguments=(), overrides=None):
        env = dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ['PATH'], YUY_ROOT_TEST_STATE=str(self.state))
        if failure: env['YUY_ROOT_FAIL'] = failure
        if overrides: env.update(overrides)
        return subprocess.run(['sh', str(self.work / 'control.sh'), str(self.work), action, *arguments], env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20)

    def snapshot(self):
        return json.loads(self.state.read_text())

    def selection(self, mode, engine='SING_BOX', channels=''):
        (self.work / 'plan.sh').write_text(
            "APP_UID=10999\nSCOPE=allow\nSCOPE_UIDS='10123'\n" +
            f"MODE='{mode}'\nENGINE='{engine}'\nCHANNEL_UIDS='{channels}'\nPORTS='12380'\n" +
            f"BPF='{self.bin / 'root-bpf'}'\nCORE=/bin/false\nOWNER_PID=1\nOWNER_START=1\n")

    def dns_listeners(self):
        for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
            listener=socket.socket(socket.AF_INET,kind)
            self.addCleanup(listener.close)
            listener.bind(('127.0.0.1',12509))
            if kind == socket.SOCK_STREAM: listener.listen()

    def assert_protected(self, state):
        for family in ('iptables','ip6tables'):
            c=state['chains'][family+':filter']
            self.assertIn(['-j','YB_R_GUARD'], c['OUTPUT'])
            self.assertEqual(['-j','YB_R_GUARD'], c['OUTPUT'][0])
            self.assertEqual(['-j','DROP'], c['YB_R_HOLD'][0])
            # A complete old/staged scope remains attached, even after an injected install failure.
            targets=[r[-1] for r in c['YB_R_GUARD'] if r[:1]==['-j']]
            self.assertTrue(any(t=='YB_R_SCOPE' or t.startswith('YB_R_NEXT_') for t in targets), targets)

    def test_install_repeat_stop_repeat_with_owned_objects_only(self):
        for _ in range(2):
            result=self.run_control('install'); self.assertEqual(0,result.returncode,result.stderr)
            self.assert_protected(self.snapshot())
        state=self.snapshot()
        for family in ('iptables','ip6tables'):
            c=state['chains'][family+':filter']
            self.assertFalse(any(k.startswith('YB_R_NEXT_') for k in c))
            self.assertIn(['-j','YB_R_HOLD'], c['YB_R_SCOPE'])
        for _ in range(2):
            result=self.run_control('stop'); self.assertEqual(0,result.returncode,result.stderr)
        state=self.snapshot()
        self.assertFalse(state['route']); self.assertEqual([],state['rules'])
        self.assertFalse((self.work/'owned').exists())
        for chains in state['chains'].values(): self.assertTrue(all(not k.startswith('YB_R_') for k in chains))
        for tool,*args in state['calls']:
            if tool in ('iptables','ip6tables') and '-F' in args:
                self.assertTrue(args[args.index('-F')+1].startswith('YB_R_'))

    def test_mid_install_failure_and_retry_keep_attached_drop_scope(self):
        for _ in range(2):
            result=self.run_control('install', 'iptables -w 5 -t mangle -N YB_R_PRE')
            self.assertNotEqual(0,result.returncode)
            self.assertTrue((self.work/'owned').exists())
            self.assert_protected(self.snapshot())
        result=self.run_control('install'); self.assertEqual(0,result.returncode,result.stderr)
        self.assert_protected(self.snapshot())

    def test_repeated_block_gates_are_cleaned_on_stop(self):
        self.assertEqual(0,self.run_control('install').returncode)
        for _ in range(2):
            result=self.run_control('block')
            self.assertEqual(0,result.returncode,result.stderr)
            self.assert_protected(self.snapshot())
        # Legacy gates from a prior installed script must be removed as well.
        state=self.snapshot()
        for family in ('iptables','ip6tables'):
            chains=state['chains'][family+':filter']
            chains['YB_R_NEXT_12345']=[]
            chains['YB_R_GUARD'].append(['-j','YB_R_NEXT_12345'])
        self.state.write_text(json.dumps(state))
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        for chains in self.snapshot()['chains'].values():
            self.assertFalse(any(name.startswith('YB_R_') for name in chains),chains)

    def test_failed_cleanup_does_not_remove_final_guard_or_journal(self):
        self.assertEqual(0,self.run_control('install').returncode)
        result=self.run_control('stop', 'ip -4 rule del')
        self.assertNotEqual(0,result.returncode)
        self.assertTrue((self.work/'owned').exists())
        self.assert_protected(self.snapshot())

    def test_failed_rule_inspection_cannot_confirm_stop(self):
        self.assertEqual(0,self.run_control('install').returncode)
        result=self.run_control('stop', 'ip -4 rule show')
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'owned').exists())
        self.assert_protected(self.snapshot())

    def test_failed_route_inspection_cannot_confirm_stop(self):
        self.assertEqual(0,self.run_control('install').returncode)
        result=self.run_control('stop', 'ip -4 route show')
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'owned').exists())
        self.assert_protected(self.snapshot())

    def test_live_sockets_do_not_hide_failed_firewall_or_policy_checks(self):
        self.assertEqual(0,self.run_control('install').returncode)
        self.dns_listeners()
        # These are real process-owned loopback sockets; no root or host firewall changes.
        with socket.socket() as tcp, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as udp:
            tcp.bind(('127.0.0.1',0)); tcp.listen()
            port=tcp.getsockname()[1]; udp.bind(('127.0.0.1',port))
            plan=self.work/'plan.sh'; plan.write_text(plan.read_text()+f"PORTS='{port}'\n")
            start=Path('/proc/self/stat').read_text().rsplit(') ',1)[1].split()[19]
            (self.work/'core.pid').write_text(f'{os.getpid()} {start}\n')
            result=self.run_control('verify')
            self.assertEqual(0,result.returncode,result.stderr)
            for failure in ('iptables -w 5 -t mangle -C OUTPUT',
                            'iptables -w 5 -t mangle -C PREROUTING',
                            'ip -4 rule show','ip -4 route show',
                            'iptables -w 5 -t filter -C OUTPUT',
                            'iptables -w 5 -t filter -C YB_R_GUARD',
                            'ip6tables -w 5 -t filter -C OUTPUT'):
                with self.subTest(failure=failure):
                    result=self.run_control('verify',failure)
                    self.assertNotEqual(0,result.returncode)
                    self.assertNotIn('ROOT_LISTENERS_CONFIRMED',result.stdout)

    def test_reboot_cleared_objects_can_be_cleaned_without_a_private_route_table(self):
        self.assertEqual(0,self.run_control('install').returncode)
        state=self.snapshot(); state.update(chains={},rules=[],route=False)
        self.state.write_text(json.dumps(state))
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertFalse((self.work/'owned').exists())

    def test_changed_private_policy_or_hook_order_cannot_confirm_readiness(self):
        self.assertEqual(0,self.run_control('install').returncode)
        self.dns_listeners()
        # Real listeners remain healthy throughout; only firewall semantics change.
        with socket.socket() as tcp, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as udp:
            tcp.bind(('127.0.0.1',0)); tcp.listen()
            port=tcp.getsockname()[1]; udp.bind(('127.0.0.1',port))
            plan=self.work/'plan.sh'; plan.write_text(plan.read_text()+f"PORTS='{port}'\n")
            start=Path('/proc/self/stat').read_text().rsplit(') ',1)[1].split()[19]
            (self.work/'core.pid').write_text(f'{os.getpid()} {start}\n')
            self.assertEqual(0,self.run_control('verify').returncode)
            self.assertEqual(0,self.run_control('release').returncode)
            self.assertEqual(0,self.run_control('verify').returncode)
            baseline=self.state.read_text()
            mutations=(
                ('ip6tables:filter','YB_R_PASS','clear'),
                ('ip6tables:filter','YB_R_SCOPE','clear'),
                ('iptables:mangle','YB_R_CLASS','clear'),
                ('iptables:mangle','YB_R_PRE','clear'),
                ('iptables:filter','YB_R_PASS','return'),
                ('iptables:filter','YB_R_SCOPE','reverse'),
                ('iptables:filter','YB_R_SCOPE','return'),
                ('iptables:filter','YB_R_GUARD','return'),
                ('ip6tables:filter','YB_R_HOLD','return'),
                ('iptables:filter','OUTPUT','accept'),
                ('ip6tables:filter','OUTPUT','accept'),
                ('iptables:mangle','OUTPUT','return'),
                ('iptables:mangle','PREROUTING','return'),
            )
            for table,chain,operation in mutations:
                with self.subTest(table=table,chain=chain,operation=operation):
                    state=json.loads(baseline)
                    rules=state['chains'][table][chain]
                    if operation=='clear': rules.clear()
                    elif operation=='reverse': rules.reverse()
                    else: rules.insert(0,['-j',operation.upper()])
                    self.state.write_text(json.dumps(state))
                    (self.work/'core.pid').write_text(f'{os.getpid()} {start}\n')
                    result=self.run_control('verify')
                    self.assertNotEqual(0,result.returncode)
                    self.assertNotIn('ROOT_LISTENERS_CONFIRMED',result.stdout)
                    self.assertTrue((self.work/'owned').exists())
                    # Avoid treating the socket-owning test runner as a disposable CLI.
                    (self.work/'core.pid').unlink()
                    result=self.run_control('block')
                    self.assertEqual(0,result.returncode,result.stderr)
                    self.assert_protected(self.snapshot())
                    for family in ('iptables','ip6tables'):
                        chains=self.snapshot()['chains'][family+':filter']
                        first=chains['YB_R_GUARD'][0]
                        self.assertEqual('-j',first[0])
                        self.assertTrue(first[1].startswith('YB_R_NEXT_'))
                        self.assertIn(['-m','owner','--uid-owner','10123','-j','YB_R_HOLD'],chains[first[1]])
            self.state.write_text(baseline)
            (self.work/'core.pid').write_text(f'{os.getpid()} {start}\n')
            (self.work/'policy.ip6tables.filter').unlink()
            self.assertNotEqual(0,self.run_control('verify').returncode)

    def test_existing_private_table_with_named_alias_is_avoided_and_preserved(self):
        state=self.snapshot(); state['foreign_routes']={'20200':'local default dev lo table foreign scope host\n'}
        self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_RULE_AVOIDED kind=table value=20200',result.stdout)
        self.assertEqual('20201',self.snapshot()['route_table'])
        self.assertIn(['ip','-4','-N','route','show','table','all'],self.snapshot()['calls'])
        self.assertEqual(0,self.run_control('stop').returncode)
        self.assertEqual(state['foreign_routes'],self.snapshot()['foreign_routes'])

    def test_named_route_alias_numeric_dump_failure_cannot_confirm_stop(self):
        state=self.snapshot(); state['foreign_routes']={'20200':'local default dev lo table foreign scope host\n'}
        self.state.write_text(json.dumps(state))
        self.assertEqual(0,self.run_control('install').returncode)
        result=self.run_control('stop','ip -4 -N route show table all')
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'owned').exists())
        self.assertTrue((self.work/'network.state').exists())
        self.assert_protected(self.snapshot())
        self.assertEqual(state['foreign_routes'],self.snapshot()['foreign_routes'])
        self.assertEqual(0,self.run_control('stop').returncode)

    def test_foreign_priority_is_avoided_and_preserved(self):
        state=self.snapshot(); state['rules']=['9000: from all lookup 100']; self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('priority=8998 fallback_priority=8999',result.stdout)
        self.assertIn('ROOT_RULE_AVOIDED kind=priority value=9000',result.stdout)
        self.assertEqual(0,self.run_control('stop').returncode)
        self.assertEqual(state['rules'],self.snapshot()['rules'])

    def test_default_and_early_system_priorities_are_compared_numerically(self):
        defaults=['0: from all lookup local', '32766: from all lookup main', '32767: from all lookup default']
        for foreign, expected in ((None,9000), ('999: from all lookup 100',996),
                                  ('9000: from all fwmark 0x1000000/0x1000000 lookup 20200',8998)):
            with self.subTest(foreign=foreign):
                state=self.snapshot(); state['rules']=defaults+([foreign] if foreign else [])
                self.state.write_text(json.dumps(state))
                result=self.run_control('install')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                self.assertIn(f'priority={expected} fallback_priority={expected+1}',result.stdout)
                allocation=(self.work/'network.state').read_text().split()
                self.assertEqual([str(expected),str(expected+1)],allocation[4:6])
                self.assertEqual(0,self.run_control('stop').returncode)
                self.assertEqual(state['rules'],self.snapshot()['rules'])

    def test_packet_connmark_priority_and_table_collisions_share_one_persisted_plan(self):
        state=self.snapshot()
        state['chains']['iptables:mangle']={'OUTPUT':[], 'PREROUTING':[], 'THIRD_PARTY':[
            ['-m','mark','--mark','16777216/16777216','-j','RETURN'],
            ['-m','connmark','--mark','0x59550000/0xffff0000','-j','RETURN']]}
        state['rules']=['9000: from all fwmark 0x1000000/0x1000000 lookup 20200',
                        '9001: from all lookup 100',
                        '8998: from all fwmark 0x2000000/0x2000000 lookup 20201']
        state['foreign_routes']={'20200':'local default dev lo table 20200 scope host\n',
                                 '20201':'default via 192.0.2.1 table 20201\n'}
        self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_RULE_SELECTED mark=67108864 connmark=1498808320 table=20202 priority=8996 fallback_priority=8997',result.stdout)
        saved=(self.work/'network.state').read_text()
        self.assertEqual('v1 10999 67108864 1498808320 8996 8997 20202\n',saved)
        self.assert_protected(self.snapshot())
        (self.work/'network.state').unlink(); (self.work/'owned').unlink()
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_RULE_RECOVERED source=signature',result.stdout)
        self.assertEqual(saved,(self.work/'network.state').read_text())
        (self.work/'network.state').unlink(); (self.work/'owned').unlink()
        failed=self.run_control('stop','ip -4 rule del pref 8996')
        self.assertNotEqual(0,failed.returncode)
        self.assertTrue((self.work/'network.state').exists())
        self.assert_protected(self.snapshot())
        self.assertEqual(0,self.run_control('stop').returncode)
        cleaned=self.snapshot()
        self.assertEqual(state['rules'],cleaned['rules'])
        self.assertEqual(state['foreign_routes'],cleaned['foreign_routes'])
        self.assertEqual(state['chains']['iptables:mangle']['THIRD_PARTY'],cleaned['chains']['iptables:mangle']['THIRD_PARTY'])
        self.assertFalse((self.work/'network.state').exists())

    def test_missing_owned_journal_recovers_from_persisted_network_plan(self):
        self.assertEqual(0,self.run_control('install').returncode)
        (self.work/'owned').unlink()
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_RULE_RECOVERED source=signature',result.stdout)
        self.assert_protected(self.snapshot())
        self.assertEqual(0,self.run_control('stop').returncode)

    def test_legacy_self_owned_chain_signature_is_recovered_without_old_journals(self):
        self.assertEqual(0,self.run_control('install').returncode)
        (self.work/'owned').unlink(); (self.work/'network.state').unlink()
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_RULE_RECOVERED source=signature',result.stdout)
        self.assertEqual(0,self.run_control('stop').returncode)

    def test_unknown_reserved_chain_has_specific_diagnostic_and_is_never_deleted(self):
        state=self.snapshot()
        state['chains']['iptables:mangle']={'OUTPUT':[], 'PREROUTING':[], 'YB_R_FOREIGN':[['-j','RETURN']]}
        self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_RULE_CONFLICT kind=chain summary=iptables:mangle:YB_R_FOREIGN',result.stderr)
        self.assertEqual(state['chains']['iptables:mangle'],self.snapshot()['chains']['iptables:mangle'])
        self.assertFalse((self.work/'owned').exists())

    def test_exhausted_mark_pool_reports_bounded_numeric_occupants_without_comments(self):
        state=self.snapshot()
        occupied=[['-m','mark','--mark',str(1<<bit)+'/'+str(1<<bit),
                   '-m','comment','--comment','DO_NOT_LOG_PRIVATE_ANNOTATION','-j','RETURN'] for bit in range(24,31)]
        state['chains']['iptables:mangle']={'OUTPUT':[], 'PREROUTING':[], 'FOREIGN_MARKS':occupied}
        self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_RULE_CONFLICT kind=allocation summary=packet_mark_pool_exhausted,count:7,first:16777216:33554432:67108864',result.stderr)
        self.assertNotIn('DO_NOT_LOG_PRIVATE_ANNOTATION',result.stdout+result.stderr)
        self.assertLess(len(result.stderr),512)
        self.assertFalse((self.work/'owned').exists())
        self.assertEqual(occupied,self.snapshot()['chains']['iptables:mangle']['FOREIGN_MARKS'])

    def test_gate_only_residual_does_not_claim_foreign_default_routing_tuple(self):
        state=self.snapshot()
        state['chains']['iptables:filter']={'OUTPUT':[], 'PREROUTING':[],
            'YB_R_NEXT_1234':[['-m','owner','--uid-owner','10999','-j','RETURN']]}
        state['rules']=['9000: from all fwmark 0x1000000/0x1000000 lookup 20200',
                        '9001: from all fwmark 0x1000000/0x1000000 unreachable']
        state['foreign_routes']={'20200':'local default dev lo table 20200 scope host\n'}
        self.state.write_text(json.dumps(state))
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('mark=33554432',result.stdout)
        self.assertEqual(0,self.run_control('stop').returncode)
        self.assertEqual(state['rules'],self.snapshot()['rules'])
        self.assertEqual(state['foreign_routes'],self.snapshot()['foreign_routes'])

    def test_malformed_network_journal_cannot_be_executed_or_reused(self):
        (self.work/'network.state').write_text('v1 10999 $(touch '+str(self.base/'executed')+') 0 0 0 0\n')
        result=self.run_control('install')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_RULE_CONFLICT kind=ownership summary=network_state_invalid',result.stderr)
        self.assertFalse((self.base/'executed').exists())
        self.assertEqual([['cat',str(self.work/'network.state')]],self.snapshot()['calls'])

    def test_uncommitted_network_journal_is_removed_without_claiming_routing(self):
        pending=self.work/'network.state.next'
        pending.write_text('$(touch '+str(self.base/'executed')+')\n')
        state=self.snapshot()
        state['rules']=['9000: from all fwmark 0x1000000/0x1000000 lookup 20200']
        state['foreign_routes']={'20200':'local default dev lo table 20200 scope host\n'}
        self.state.write_text(json.dumps(state))
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertFalse(pending.exists())
        self.assertFalse((self.base/'executed').exists())
        self.assertFalse((self.work/'owned').exists())
        self.assertEqual(state['rules'],self.snapshot()['rules'])
        self.assertEqual(state['foreign_routes'],self.snapshot()['foreign_routes'])

    def test_lone_process_or_owned_marker_never_claims_foreign_default_routing(self):
        self.selection('ROOT_BPF2SOCKS')
        baseline=self.snapshot()
        baseline['rules']=['9000: from all fwmark 0x1000000/0x1000000 lookup 20200',
                           '9001: from all fwmark 0x1000000/0x1000000 unreachable']
        baseline['foreign_routes']={'20200':'local default dev lo table 20200 scope host\n'}
        for marker in ('owned','bpf.state'):
            with self.subTest(marker=marker):
                self.state.write_text(json.dumps(baseline))
                (self.work/marker).write_text('adapter-owned\n')
                result=self.run_control('stop')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                self.assertEqual(baseline['rules'],self.snapshot()['rules'])
                self.assertEqual(baseline['foreign_routes'],self.snapshot()['foreign_routes'])
                self.assertFalse((self.work/'owned').exists())
                self.assertFalse((self.work/'bpf.state').exists())
                self.assertFalse((self.work/'network.state').exists())

    def test_block_before_ownership_does_not_leave_orphan_chains(self):
        result=self.run_control('block')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertEqual({},self.snapshot()['chains'])
        self.assertFalse((self.work/'owned').exists())

    def test_interrupted_probe_has_owned_cleanup_and_can_be_retried(self):
        result=self.run_control('probe', 'iptables -w 5 -t mangle -F YB_R_PROBE')
        self.assertNotEqual(0,result.returncode)
        self.assertTrue((self.work/'probe.owned').exists())
        result=self.run_control('probe')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertFalse((self.work/'probe.owned').exists())
        for chains in self.snapshot()['chains'].values(): self.assertNotIn('YB_R_PROBE',chains)

    def test_stop_cleans_probe_without_requiring_tproxy_probe_again(self):
        self.assertNotEqual(0,self.run_control('probe', 'iptables -w 5 -t mangle -F YB_R_PROBE').returncode)
        result=self.run_control('stop', 'TPROXY')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertFalse((self.work/'probe.owned').exists())
        for chains in self.snapshot()['chains'].values(): self.assertNotIn('YB_R_PROBE',chains)

    def test_failed_chain_listing_cannot_be_mistaken_for_successful_cleanup(self):
        self.assertNotEqual(0,self.run_control('probe', 'iptables -w 5 -t mangle -F YB_R_PROBE').returncode)
        result=self.run_control('stop', 'iptables -w 5 -t mangle -S')
        self.assertNotEqual(0,result.returncode)
        self.assertTrue((self.work/'probe.owned').exists())

    def test_controller_rollback_restores_guard_after_partial_guard_deletion(self):
        self.assertEqual(0,self.run_control('install').returncode)
        self.assertNotEqual(0,self.run_control('stop', 'iptables -w 5 -t filter -X YB_R_GUARD').returncode)
        self.assertTrue((self.work/'owned').exists())
        result=self.run_control('block')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assert_protected(self.snapshot())

    def test_probe_never_attaches_temporary_chains(self):
        result=self.run_control('probe'); self.assertEqual(0,result.returncode,result.stderr)
        self.assertIn('ROOT_PROBE_OK',result.stdout)
        self.assertFalse((self.work/'owned').exists())
        for chains in self.snapshot()['chains'].values():
            self.assertEqual([],chains['OUTPUT']); self.assertEqual([],chains['PREROUTING'])
            self.assertNotIn('YB_R_PROBE',chains)

    def test_probe_reports_exact_failing_command_exit_and_stderr(self):
        cases=(
            ('id -u','identity','IDENTITY'),
            ('ip -4 route show table all','route_all','ROUTE'),
            ('ip -4 rule show','policy_rules','RULE'),
            ('iptables -w 5 -t mangle -S','iptables_mangle_inspect','CHAIN'),
            ('iptables -w 5 -t mangle -N YB_R_PROBE','iptables_mangle_create','CHAIN'),
            ('iptables -w 5 -t mangle -A YB_R_PROBE -m owner','iptables_owner','OWNER'),
            ('iptables -w 5 -t mangle -A YB_R_PROBE -m connmark','iptables_connmark','CONNMARK'),
            ('iptables -w 5 -t mangle -A YB_R_PROBE -p tcp -j TPROXY','tproxy_tcp','TPROXY_TCP'),
            ('iptables -w 5 -t mangle -A YB_R_PROBE -p udp -j TPROXY','tproxy_udp','TPROXY_UDP'),
            ('ip6tables -w 5 -t filter -A YB_R_PROBE -m owner','ip6tables_owner','OWNER'),
            ('ip6tables -w 5 -t filter -A YB_R_PROBE -j DROP','ip6tables_filter_drop','FILTER'),
            ('iptables -w 5 -t mangle -A YB_R_PROBE -j MARK','ipv4_mark','MARK'),
            ('iptables -w 5 -t nat -N YB_R_PROBE','nat_create','CHAIN'),
            ('iptables -w 5 -t nat -A YB_R_PROBE -p tcp','redirect_tcp','REDIRECT_TCP'),
            ('iptables -w 5 -t nat -A YB_R_PROBE -p udp','redirect_udp','REDIRECT_UDP'),
            ('iptables -w 5 -t mangle -F YB_R_PROBE','iptables_mangle_cleanup_flush','CLEANUP'),
            ('iptables -w 5 -t nat -X YB_R_PROBE','iptables_nat_cleanup_delete','CLEANUP'),
        )
        for command,step,code in cases:
            with self.subTest(command=command):
                self.state.write_text(json.dumps({'chains': {},'rules': [],'route': False,'calls': []}))
                (self.work/'probe.owned').unlink(missing_ok=True)
                result=self.run_control('probe',command,overrides={'YUY_ROOT_FAIL_STDERR':'fixture denied\nsecond line\n'})
                error='ROOT_PROBE_'+code+'_FAILED'
                self.assertNotEqual(0,result.returncode)
                self.assertIn(f'ROOT_PROBE_FAILURE step={step} code={error} exit=91',result.stdout)
                self.assertIn('ROOT_PROBE_COMMAND '+command,result.stdout)
                self.assertIn('ROOT_PROBE_STDERR fixture denied\nROOT_PROBE_STDERR second line',result.stdout)
                self.assertEqual(error,result.stdout.splitlines()[-1])
                self.assertNotIn('ROOT_PROBE_OK',result.stdout)
                self.assertEqual('',result.stderr)
                self.assertFalse(list(self.work.glob('probe.diagnostic.*')))

    def test_probe_stderr_is_bounded_and_cannot_forge_result_codes(self):
        forged='denied\rROOT_PROBE_OK\nROOT_RULE_CONFLICT\n'+'x'*10000
        result=self.run_control('probe','ip -4 rule show',overrides={'YUY_ROOT_FAIL_STDERR':forged})
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_PROBE_STDERR ROOT_PROBE_OK',result.stdout)
        self.assertNotIn('ROOT_PROBE_OK',result.stdout.splitlines())
        self.assertNotIn('ROOT_RULE_CONFLICT',result.stdout.splitlines())
        self.assertIn('ROOT_PROBE_STDERR <truncated>',result.stdout)
        self.assertLess(len(result.stdout),5000)

    def test_probe_missing_tool_names_the_lookup_and_keeps_native_exit(self):
        (self.bin/'ip6tables').unlink()
        # The narrow PATH contains every real shell helper but no ip6tables fallback.
        for tool in ('sh','mkdir','rm','rmdir','head','sed','tr','awk','grep','readlink','nohup'):
            (self.bin/tool).symlink_to(shutil.which(tool))
        result=self.run_control('probe',overrides={'PATH':str(self.bin)})
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=tool_ip6tables code=ROOT_PROBE_TOOL_FAILED exit=127',result.stdout)
        self.assertIn('ROOT_PROBE_COMMAND command -v ip6tables',result.stdout)
        self.assertEqual('ROOT_PROBE_TOOL_FAILED',result.stdout.splitlines()[-1])
        self.assertFalse((self.work/'probe.owned').exists())

    def test_probe_cleanup_failure_keeps_original_error_and_owned_journal(self):
        failures={
            'iptables -w 5 -t mangle -A YB_R_PROBE -m owner':[71,'owner denied\n'],
            'iptables -w 5 -t mangle -F YB_R_PROBE':[72,'flush denied\n'],
        }
        result=self.run_control('probe',overrides={'YUY_ROOT_FAILURES':json.dumps(failures)})
        self.assertNotEqual(0,result.returncode)
        self.assertIn('code=ROOT_PROBE_OWNER_FAILED exit=71',result.stdout)
        self.assertIn('code=ROOT_PROBE_CLEANUP_FAILED exit=72',result.stdout)
        self.assertIn('ROOT_PROBE_STDERR flush denied',result.stdout)
        self.assertEqual('ROOT_PROBE_OWNER_FAILED',result.stdout.splitlines()[-1])
        self.assertTrue((self.work/'probe.owned').exists())
        self.assertEqual(0,self.run_control('probe').returncode)
        self.assertFalse((self.work/'probe.owned').exists())

    def test_probe_conflict_never_deletes_an_unowned_chain(self):
        state=self.snapshot()
        state['chains']['iptables:mangle']={'OUTPUT':[],'PREROUTING':[],'YB_R_PROBE':[['-j','RETURN']]}
        self.state.write_text(json.dumps(state))
        result=self.run_control('probe')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('code=ROOT_PROBE_CONFLICT_FAILED exit=0',result.stdout)
        self.assertIn('ROOT_PROBE_STDERR <empty>',result.stdout)
        self.assertFalse((self.work/'probe.owned').exists())
        self.assertEqual(state['chains']['iptables:mangle'],self.snapshot()['chains']['iptables:mangle'])
        self.assertFalse(any('-F' in c or '-X' in c for c in self.snapshot()['calls']))

    def test_probe_absent_private_route_table_is_valid_but_ambiguous_failure_is_reported(self):
        result=self.run_control('probe')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertNotIn('ROOT_PROBE_FAILURE',result.stdout)
        state=self.snapshot(); state.update(route=True,table_name='unknown_alias')
        self.state.write_text(json.dumps(state))
        result=self.run_control('probe','ip -4 route show table 20200')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=route_private code=ROOT_PROBE_ROUTE_FAILED exit=91',result.stdout)
        self.assertIn('ROOT_PROBE_COMMAND ip -4 route show table 20200',result.stdout)

    def test_probe_identity_tun_and_bpf_have_specific_diagnostics(self):
        result=self.run_control('probe',overrides={'YUY_ROOT_UID':'2000'})
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=identity code=ROOT_PROBE_IDENTITY_FAILED exit=0',result.stdout)
        self.selection('ROOT_TUN')
        # Redirect only the device fixture path; the production test -c and all control flow execute unchanged.
        production=(self.work/'control.sh').read_text()
        (self.work/'control.sh').write_text(production.replace('/dev/net/tun',str(self.work/'missing-tun')))
        result=self.run_control('probe')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=tun_device code=ROOT_PROBE_TUN_FAILED exit=1',result.stdout)
        self.assertIn('ROOT_PROBE_COMMAND test -c '+str(self.work/'missing-tun'),result.stdout)
        (self.work/'control.sh').write_text(production.replace('/dev/net/tun','/dev/null'))
        for mode in ('ROOT_TUN','ROOT_TUN2SOCKS','ROOT_EBPF','ROOT_BPF2SOCKS'):
            with self.subTest(mode=mode):
                self.selection(mode)
                result=self.run_control('probe')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                if mode in ('ROOT_EBPF','ROOT_BPF2SOCKS'):
                    result=self.run_control('probe','root-bpf probe')
                    self.assertNotEqual(0,result.returncode)
                    self.assertIn('step=bpf_capability code=ROOT_PROBE_BPF_FAILED exit=91',result.stdout)
                    self.assertIn('ROOT_PROBE_COMMAND '+str(self.bin/'root-bpf')+' probe',result.stdout)

    def test_unused_ipv6_mangle_is_not_required_by_new_probe_install_or_stop(self):
        for mode in ('ROOT_TPROXY','ROOT_REDIRECT'):
            with self.subTest(mode=mode):
                self.selection(mode)
                result=self.run_control('probe','ip6tables -w 5 -t mangle')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                result=self.run_control('install','ip6tables -w 5 -t mangle')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                self.assert_protected(self.snapshot())
                self.assertNotIn('ip6tables:mangle',self.snapshot()['chains'])
                result=self.run_control('stop','ip6tables -w 5 -t mangle')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)

    def test_redirect_probe_does_not_require_mark_target_or_tproxy(self):
        self.selection('ROOT_REDIRECT')
        failures={'-j MARK':[71,'unavailable target\n'],'-j TPROXY':[72,'unavailable target\n']}
        result=self.run_control('probe',overrides={'YUY_ROOT_FAILURES':json.dumps(failures)})
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertFalse(any('-j' in c and c[c.index('-j')+1] in ('MARK','TPROXY') for c in self.snapshot()['calls']))

    def missing_addrtype(self, extra=None):
        failures={'-m addrtype':[2,'Extension addrtype revision 0 not supported, missing kernel module\n']}
        if extra: failures.update(extra)
        return {'YUY_ROOT_FAILURES':json.dumps(failures)}

    def test_addrtype_supported_keeps_native_local_match_without_enumeration(self):
        for action in ('probe','install'):
            result=self.run_control(action)
            self.assertEqual(0,result.returncode,result.stdout+result.stderr)
            self.assertNotIn('ROOT_LOCAL_BYPASS_FALLBACK',result.stdout)
        self.assertFalse(any(call[:2]==['ip','-o'] for call in self.snapshot()['calls']))
        for table in ('filter','mangle','nat'):
            chain={'filter':'YB_R_SCOPE','mangle':'YB_R_OUT','nat':'YB_R_NAT_OUT'}[table]
            self.assertIn(['-m','addrtype','--dst-type','LOCAL','-j','RETURN'],self.snapshot()['chains']['iptables:'+table][chain])

    def test_missing_addrtype_probe_and_install_share_exact_host_bypass_rules(self):
        def bypasses(calls):
            found={}
            for call in calls:
                if call[0] not in ('iptables','ip6tables') or '-A' not in call or '-d' not in call or call[-2:]!=['-j','RETURN']: continue
                found.setdefault(call[0]+':'+call[call.index('-t')+1],set()).add(
                    (call[call.index('-d')+1],call[call.index('-o')+1] if '-o' in call else None))
            return found
        env=self.missing_addrtype()
        result=self.run_control('probe',overrides=env)
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_PROBE_OK',result.stdout)
        self.assertIn('ROOT_LOCAL_BYPASS_FALLBACK family=iptables table=nat strategy=interface_addresses',result.stdout)
        self.assertNotIn('ROOT_PROBE_FAILURE',result.stdout)
        self.assertNotIn('192.0.2.2',result.stdout+result.stderr)
        calls=self.snapshot()['calls']; probed=bypasses(calls)
        self.assertFalse((self.work/'owned').exists())
        self.assertFalse(list(self.work.glob('local-addresses.*')))
        result=self.run_control('install',overrides=env)
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        installed=bypasses(self.snapshot()['calls'][len(calls):])
        self.assertEqual(probed,installed)
        self.assertEqual({'iptables:filter','iptables:mangle','iptables:nat','ip6tables:filter'},set(installed))
        expected4={('0.0.0.0/32',None),('127.0.0.0/8',None),('224.0.0.0/4',None),('255.255.255.255/32',None),
                   ('127.0.0.1/32','lo'),('192.0.2.2/32','lo')}
        self.assertEqual(expected4,installed['iptables:mangle'])
        self.assertIn(('2001:db8::2/128','lo'),installed['ip6tables:filter'])
        self.assertIn(('fe80::2/128','lo'),installed['ip6tables:filter'])
        self.assert_protected(self.snapshot())
        self.assertEqual(0,self.run_control('stop',overrides=env).returncode)
        self.assertFalse(list(self.work.glob('local-addresses.*')))

    def test_all_six_capture_modes_probe_install_and_stop_without_addrtype(self):
        production=(self.work/'control.sh').read_text()
        (self.work/'control.sh').write_text(production.replace('/dev/net/tun','/dev/null'))
        for mode in ('ROOT_TPROXY','ROOT_REDIRECT','ROOT_TUN','ROOT_TUN2SOCKS','ROOT_EBPF','ROOT_BPF2SOCKS'):
            with self.subTest(mode=mode):
                self.selection(mode)
                for action in ('probe','install','stop'):
                    result=self.run_control(action,overrides=self.missing_addrtype())
                    self.assertEqual(0,result.returncode,mode+' '+action+' '+result.stdout+result.stderr)
                    if action=='install':
                        self.assert_protected(self.snapshot())
                        if mode not in ('ROOT_TPROXY','ROOT_REDIRECT'):
                            for table,chain in (('filter','YB_R_SCOPE'),('mangle','YB_R_OUT'),('nat','YB_R_NAT_OUT')):
                                self.assertIn(['-d','172.19.0.1/32','-o','lo','-j','RETURN'],self.snapshot()['chains']['iptables:'+table][chain])

    def test_local_bypass_inventory_query_and_parse_failures_remain_explicit(self):
        for query in ('ip -o -4 addr show','ip -o -6 addr show'):
            result=self.run_control('probe',overrides=self.missing_addrtype({query:[73,'address dump denied\n']}))
            self.assertNotEqual(0,result.returncode)
            self.assertIn('code=ROOT_PROBE_LOCAL_BYPASS_FAILED exit=73',result.stdout)
            self.assertIn('ROOT_PROBE_COMMAND '+query,result.stdout)
            self.assertNotIn('ROOT_PROBE_OK',result.stdout)
        baseline=self.state.read_text()
        for key,value in (('addresses4',''),('addresses4','2: wlan0 inet 999.1.2.3/24 scope global\n'),
                          ('addresses4','2: wlan0 inet 192.0.2.2/24 scope global\n'),
                          ('addresses6','2: wlan0 inet6 injected::oops/64 scope link\n')):
            with self.subTest(key=key,value=value):
                state=json.loads(baseline); state[key]=value; self.state.write_text(json.dumps(state))
                result=self.run_control('probe',overrides=self.missing_addrtype())
                self.assertNotEqual(0,result.returncode)
                self.assertIn('local_addresses_parse code=ROOT_PROBE_LOCAL_BYPASS_FAILED',result.stdout)
                self.assertNotIn('ROOT_PROBE_OK',result.stdout)
                self.assertFalse((self.work/'probe.owned').exists())
        self.state.write_text(baseline)

    def test_failed_local_bypass_rule_does_not_convert_to_success_or_remove_existing_gate(self):
        self.assertEqual(0,self.run_control('install').returncode)
        env=self.missing_addrtype({'-d 192.0.2.2/32 -o lo':[74,'host bypass denied\n']})
        result=self.run_control('probe',overrides=env)
        self.assertNotEqual(0,result.returncode)
        self.assertIn('local_bypass code=ROOT_PROBE_LOCAL_BYPASS_FAILED exit=74',result.stdout)
        result=self.run_control('install',overrides=env)
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_RULES_INSTALLED',result.stdout)
        self.assertTrue((self.work/'owned').exists())
        self.assert_protected(self.snapshot())

    def test_empty_ipv6_address_inventory_does_not_require_enabled_ipv6(self):
        state=self.snapshot(); state['addresses6']=''; self.state.write_text(json.dumps(state))
        for action in ('probe','install','stop'):
            result=self.run_control(action,overrides=self.missing_addrtype())
            self.assertEqual(0,result.returncode,result.stdout+result.stderr)

    def test_missing_local_address_baseline_cannot_confirm_readiness(self):
        for env in (None,self.missing_addrtype()):
            self.assertEqual(0,self.run_control('install',overrides=env).returncode)
            for version in (4,6):
                baseline=self.work/f'local-addresses.{version}'
                saved=baseline.read_text(); baseline.unlink()
                result=self.run_control('launch',overrides=env)
                self.assertNotEqual(0,result.returncode)
                self.assertIn('ROOT_RULE_INSTALL_FAILED',result.stdout)
                self.assertNotIn('ROOT_LAUNCH_REQUESTED',result.stdout)
                self.assertTrue((self.work/'owned').exists())
                self.assert_protected(self.snapshot())
                baseline.write_text(saved)
            self.assertEqual(0,self.run_control('stop',overrides=env).returncode)

    def test_local_address_change_rejects_release_without_removing_block(self):
        self.selection('ROOT_REDIRECT')
        self.assertEqual(0,self.run_control('install',overrides=self.missing_addrtype()).returncode)
        state=self.snapshot()
        state['addresses4']='1: lo inet 127.0.0.1/8 scope host lo\n2: wlan0 inet 192.0.2.3/24 scope global wlan0\n'
        self.state.write_text(json.dumps(state))
        self.dns_listeners()
        with socket.socket() as listener:
            listener.bind(('127.0.0.1',0)); listener.listen()
            plan=self.work/'plan.sh'; plan.write_text(plan.read_text()+f"PORTS='{listener.getsockname()[1]}'\n")
            start=Path('/proc/self/stat').read_text().rsplit(') ',1)[1].split()[19]
            (self.work/'core.pid').write_text(f'{os.getpid()} {start}\n')
            result=self.run_control('release')
            self.assertNotEqual(0,result.returncode)
            self.assertNotIn('ROOT_RUNNING',result.stdout)
            for family in ('iptables','ip6tables'):
                self.assertIn(['-j','YB_R_HOLD'],self.snapshot()['chains'][family+':filter']['YB_R_SCOPE'])
            (self.work/'core.pid').unlink()
        result=self.run_control('block',overrides=self.missing_addrtype())
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assert_protected(self.snapshot())

    def test_local_address_snapshot_ignores_own_tun_and_rechecks_fresh_at_install(self):
        result=self.run_control('probe',overrides=self.missing_addrtype())
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        state=self.snapshot()
        state['addresses4']='1: lo inet 127.0.0.1/8 scope host lo\n2: wlan0 inet 192.0.2.3/24 scope global wlan0\n9: yuyrtun inet 172.19.0.1/30 scope global yuyrtun\n'
        self.state.write_text(json.dumps(state))
        self.selection('ROOT_TUN')
        result=self.run_control('install',overrides=self.missing_addrtype())
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        saved=(self.work/'local-addresses.4').read_text()
        self.assertIn('192.0.2.3/32',saved)
        self.assertNotIn('192.0.2.2',saved)
        self.assertNotIn('172.19.0.1',saved)
        self.assertNotIn('/24',saved)

    def test_new_probe_cleanup_journal_retries_without_unused_ipv6_mangle(self):
        result=self.run_control('probe','iptables -w 5 -t mangle -F YB_R_PROBE')
        self.assertNotEqual(0,result.returncode)
        self.assertEqual('probe-v2\n',(self.work/'probe.owned').read_text())
        result=self.run_control('probe','ip6tables -w 5 -t mangle')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertFalse((self.work/'probe.owned').exists())

    def test_legacy_probe_cleanup_still_requires_proof_of_old_ipv6_chain_removal(self):
        state=self.snapshot()
        state['chains']['ip6tables:mangle']={'OUTPUT':[],'PREROUTING':[],'YB_R_PROBE':[['-j','RETURN']]}
        self.state.write_text(json.dumps(state))
        (self.work/'probe.owned').touch()
        result=self.run_control('probe','ip6tables -w 5 -t mangle -S')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=ip6tables_mangle_cleanup_list code=ROOT_PROBE_CLEANUP_FAILED exit=91',result.stdout)
        self.assertTrue((self.work/'probe.owned').exists())
        self.assertIn('YB_R_PROBE',self.snapshot()['chains']['ip6tables:mangle'])
        result=self.run_control('probe')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertNotIn('YB_R_PROBE',self.snapshot()['chains']['ip6tables:mangle'])
        self.assertFalse((self.work/'probe.owned').exists())

    def test_diagnostic_cleanup_failure_is_reported_without_network_ownership_and_retried(self):
        for tool,step in (('rm','diagnostic_files'),('rmdir','diagnostic_directory')):
            with self.subTest(tool=tool):
                adapter=self.bin/tool
                adapter.write_text(ADAPTER.replace('#!/usr/bin/env python3','#!'+sys.executable,1)); adapter.chmod(0o700)
                failure=tool+(' -f ' if tool=='rm' else ' ')+str(self.work)+'/probe.diagnostic.'
                result=self.run_control('probe',failure)
                self.assertNotEqual(0,result.returncode)
                self.assertIn('step='+step+' code=ROOT_PROBE_CLEANUP_FAILED exit=91',result.stdout)
                self.assertIn('ROOT_PROBE_COMMAND '+failure,result.stdout)
                self.assertFalse((self.work/'probe.owned').exists())
                directories=list(self.work.glob('probe.diagnostic.*'))
                self.assertEqual(1,len(directories))
                self.assertEqual(0o700,directories[0].stat().st_mode & 0o777)
                for output in directories[0].iterdir(): self.assertEqual(0o600,output.stat().st_mode & 0o777)
                result=self.run_control('probe')
                self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                self.assertFalse(list(self.work.glob('probe.diagnostic.*')))

    def test_diagnostic_recovery_refuses_symlinks_and_preserves_foreign_files(self):
        unrelated=self.work/'probe.diagnostic.foreign.12345'; unrelated.mkdir()
        (unrelated/'out').write_text('untouched')
        outside=self.base/'outside'; outside.mkdir()
        (outside/'out').write_text('untouched')
        diagnostic=self.work/'probe.diagnostic.12345'; diagnostic.symlink_to(outside,target_is_directory=True)
        result=self.run_control('probe')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('step=diagnostic_symlink code=ROOT_PROBE_CLEANUP_FAILED exit=1',result.stdout)
        self.assertEqual('untouched',(outside/'out').read_text())
        diagnostic.unlink(); diagnostic.mkdir()
        (diagnostic/'foreign').write_text('untouched')
        result=self.run_control('probe')
        self.assertNotEqual(0,result.returncode)
        self.assertEqual('untouched',(diagnostic/'foreign').read_text())
        self.assertEqual('untouched',(unrelated/'out').read_text())
        self.assertFalse((self.work/'probe.owned').exists())

    def test_all_supported_mode_engine_plans_install_and_clean_their_capture_graph(self):
        modes=('ROOT_TPROXY','ROOT_TUN','ROOT_EBPF','ROOT_TUN2SOCKS','ROOT_BPF2SOCKS','ROOT_REDIRECT')
        for mode in modes:
            for engine in ('SING_BOX','MIHOMO','XRAY'):
                if (mode,engine)==('ROOT_EBPF','XRAY'): continue
                with self.subTest(mode=mode,engine=engine):
                    self.selection(mode,engine)
                    result=self.run_control('install')
                    self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                    state=self.snapshot(); self.assert_protected(state)
                    self.assertEqual(mode not in ('ROOT_TUN','ROOT_TUN2SOCKS'),state['route'])
                    nat=state['chains']['iptables:nat']['YB_R_DNS']
                    self.assertTrue(any('--dport' in rule and '53' in rule and 'udp' in rule for rule in nat))
                    classes=state['chains']['iptables:mangle']['YB_R_CLASS']
                    self.assertEqual(mode!='ROOT_REDIRECT',any('MARK' in rule and '--set-xmark' in rule for rule in classes))
                    pre=state['chains']['iptables:mangle']['YB_R_PRE']
                    self.assertEqual(mode=='ROOT_TPROXY',any('TPROXY' in rule for rule in pre))
                    result=self.run_control('stop')
                    self.assertEqual(0,result.returncode,result.stdout+result.stderr)
                    self.assertFalse((self.work/'owned').exists())
                    self.assertFalse(self.snapshot()['route'])
                    self.assertEqual([],self.snapshot()['rules'])

    def test_xray_ebpf_rejects_without_owning_or_mutating_firewall(self):
        self.selection('ROOT_EBPF','XRAY')
        result=self.run_control('install')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_ENGINE_UNSUPPORTED',result.stdout)
        self.assertFalse((self.work/'owned').exists())
        self.assertEqual([],self.snapshot()['calls'])

    def test_uid_channels_rejected_before_install_for_tun_and_bpf_modes(self):
        for mode in ('ROOT_TUN','ROOT_TUN2SOCKS','ROOT_EBPF','ROOT_BPF2SOCKS'):
            with self.subTest(mode=mode):
                self.selection(mode,channels='10123')
                result=self.run_control('install')
                self.assertNotEqual(0,result.returncode)
                self.assertIn('ROOT_APP_RULE_UNSUPPORTED',result.stdout)
                self.assertFalse((self.work/'owned').exists())
                self.assertEqual({},self.snapshot()['chains'])

    def test_redirect_only_redirects_tcp_beyond_managed_tcp_udp_dns(self):
        self.selection('ROOT_REDIRECT',channels='10123')
        result=self.run_control('install')
        self.assertEqual(0,result.returncode,result.stderr)
        state=self.snapshot()
        nat=state['chains']['iptables:nat']['YB_R_DNS']
        self.assertIn(['-p','tcp','-m','owner','--uid-owner','10123','-j','REDIRECT','--to-ports','12381'],nat)
        self.assertIn(['-p','tcp','-j','REDIRECT','--to-ports','12380'],nat)
        for rule in nat:
            if 'udp' in rule: self.assertIn('--dport',rule); self.assertIn('53',rule)
        self.assertEqual(['-j','DROP'],state['chains']['iptables:filter']['YB_R_PASS'][-1])
        self.assertFalse(any('MARK' in r for r in state['chains']['iptables:mangle']['YB_R_CLASS']))

    def test_selected_probe_does_not_replace_the_previous_cleanup_plan(self):
        before=(self.work/'plan.sh').read_text()
        result=self.run_control('probe',arguments=('ROOT_REDIRECT','XRAY'))
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertEqual(before,(self.work/'plan.sh').read_text())
        self.assertFalse(any('TPROXY' in call for call in self.snapshot()['calls']))
        self.assertFalse((self.work/'owned').exists())

    def test_orphan_bpf_journal_is_detached_before_cleanup_success(self):
        self.selection('ROOT_BPF2SOCKS')
        (self.work/'bpf.state').write_text('adapter-owned\n')
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertFalse((self.work/'bpf.state').exists())
        self.assertFalse((self.work/'owned').exists())
        self.assertIn(['root-bpf','detach',str(self.work)],self.snapshot()['calls'])

    def test_failed_orphan_bpf_cleanup_keeps_a_gate_and_journal_for_retry(self):
        self.selection('ROOT_BPF2SOCKS')
        (self.work/'bpf.state').write_text('adapter-owned\n')
        result=self.run_control('stop','root-bpf detach')
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'bpf.state').exists())
        self.assertTrue((self.work/'owned').exists())
        self.assert_protected(self.snapshot())
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)

    def test_success_exit_from_helper_cannot_hide_its_residual_bpf_journal(self):
        self.selection('ROOT_EBPF')
        (self.work/'bpf.state').write_text('adapter-owned\n')
        result=self.run_control('stop',overrides={'YUY_ROOT_BPF_LEAVE_STATE':'1'})
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'bpf.state').exists())
        self.assert_protected(self.snapshot())

    def test_orphan_process_records_are_independently_cleaned(self):
        for name in ('core','bridge','supervisor'):
            (self.work/(name+'.pid')).write_text('999999999 1\n')
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        for name in ('core','bridge','supervisor'):
            self.assertFalse((self.work/(name+'.pid')).exists())

    def test_failed_process_identity_read_cannot_confirm_cleanup(self):
        process=subprocess.Popen(['sleep','60'])
        def reap():
            if process.poll() is None: process.kill()
            process.wait(timeout=3)
        self.addCleanup(reap)
        identity=Path(f'/proc/{process.pid}/stat').read_text().rsplit(') ',1)[1].split()[19]
        (self.work/'core.pid').write_text(f'{process.pid} {identity}\n')
        result=self.run_control('stop',f'cat /proc/{process.pid}/stat')
        self.assertNotEqual(0,result.returncode)
        self.assertNotIn('ROOT_CLEANUP_CONFIRMED',result.stdout)
        self.assertTrue((self.work/'core.pid').exists())
        self.assertIsNone(process.poll())
        self.assert_protected(self.snapshot())
        result=self.run_control('stop')
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        process.wait(timeout=3)
        self.assertFalse((self.work/'core.pid').exists())

    def test_native_parsers_use_the_exact_selected_core_and_session_asset_directory(self):
        self.selection('ROOT_TPROXY')
        self.assertEqual(0,self.run_control('install').returncode)
        assets=self.work/'session assets'; assets.mkdir()
        config=self.work/'private config.json'
        expected={
            'SING_BOX':['check','-D',str(self.work),'-c',str(config)],
            'MIHOMO':['-t','-d',str(assets),'-f',str(config)],
            'XRAY':['run','-test','-config',str(config)],
        }
        for engine,args in expected.items():
            with self.subTest(engine=engine):
                self.selection('ROOT_TPROXY',engine)
                plan=self.work/'plan.sh'
                plan.write_text(plan.read_text()+f"CORE='{self.bin/'root-core'}'\nGEO_DIR='{assets}'\nCONFIG='{config}'\n")
                result=self.run_control('launch')
                self.assertNotEqual(0,result.returncode)
                self.assertIn('ROOT_CONFIG_INVALID',result.stdout)
                self.assertEqual(['root-core',*args],self.snapshot()['calls'][-1])
                self.assertEqual(str(assets),self.snapshot()['native_asset_dir'])
                self.assert_protected(self.snapshot())
        plan.write_text(plan.read_text()+f"GEO_DIR='{assets/'absent'}'\n")
        before=sum(call[0]=='root-core' for call in self.snapshot()['calls'])
        result=self.run_control('launch')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_RESOURCES_UNAVAILABLE',result.stdout)
        self.assertEqual(before,sum(call[0]=='root-core' for call in self.snapshot()['calls']))

    def test_launch_without_a_confirmed_persistent_gate_never_executes_a_core(self):
        result=self.run_control('launch')
        self.assertNotEqual(0,result.returncode)
        self.assertIn('ROOT_RULE_INSTALL_FAILED',result.stdout)
        self.assertTrue(all(call[0]=='cat' for call in self.snapshot()['calls']))

if __name__ == '__main__': unittest.main()
