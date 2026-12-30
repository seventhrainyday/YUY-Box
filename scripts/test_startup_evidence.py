import hashlib
import importlib.util
import json
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location('startup_evidence',
    Path(__file__).parent / 'acceptance/collect-startup-evidence.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class StartupEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.app = self.root / 'export.txt'
        self.app.write_bytes(b'failure round app log\n')
        self.output = self.root / 'private'
        self.git = patch.object(module.subprocess, 'check_output', return_value='a' * 40 + '\n')
        self.git.start()
        self.addCleanup(self.git.stop)

    def collect(self):
        return module.collect(self.output, self.app, 'com.yuybox.app', 'test-device')

    @staticmethod
    def success(args, **kwargs):
        if args[-1] == 'ro.build.version.sdk':
            output = b'34\n'
        elif args[-1] == 'ro.product.cpu.abi':
            output = b'arm64-v8a\n'
        elif args[-2:] == ['package', 'com.yuybox.app']:
            output = (b'Packages:\n  Package [com.yuybox.app] (abc123):\n    versionCode=18 minSdk=26\n'
                      b'    User 0: ceDataInode=123 installed=true hidden=false\n')
        else:
            output = b'device\n'
        return subprocess.CompletedProcess(args, 0, output, b'')

    def test_private_read_only_snapshot_with_hashes_and_no_acceptance(self):
        with patch.object(module.subprocess, 'run', side_effect=self.success) as run:
            report = self.collect()
        commands = [call.args[0] for call in run.call_args_list]
        self.assertEqual(commands, [
            ['adb', '-s', 'test-device', *args] for args in (
                ['get-state'], ['shell', 'getprop', 'ro.build.version.sdk'],
                ['shell', 'getprop', 'ro.product.cpu.abi'],
                module.LOGCAT_FILTER,
                ['shell', 'dumpsys', 'activity', 'services', 'com.yuybox.app'],
                ['shell', 'dumpsys', 'package', 'com.yuybox.app'])])
        self.assertTrue(report['collection_complete'])
        self.assertEqual(report['acceptance'], 'UNVERIFIED')
        self.assertEqual(report['sharing'], 'BLOCKED_UNSCANNED')
        self.assertNotIn('all', module.LOGCAT_FILTER)
        self.assertIn('*:S', module.LOGCAT_FILTER)
        self.assertIn('-t', module.LOGCAT_FILTER)
        self.assertEqual(report['sha256']['app-export.txt'], hashlib.sha256(self.app.read_bytes()).hexdigest())
        self.assertEqual(json.loads((self.output / 'collection.json').read_text()), report)
        self.assertEqual(stat.S_IMODE(self.output.stat().st_mode), 0o700)
        for path in self.output.iterdir():
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        for entry in report['commands'].values():
            self.assertLessEqual(entry['started_at'], entry['finished_at'])
        self.assertNotIn('test-device', (self.output / 'collection.json').read_text())

    def test_exit_zero_package_errors_and_wrong_package_are_incomplete(self):
        for output in (b'Unable to find package: com.yuybox.app\n',
                       b'Permission Denial: cannot dump package\n',
                       b'Package [com.yuybox.app.debug] (abc123):\n',
                       b'Package [comXyuyboxXapp] (abc123):\n'):
            with self.subTest(output=output):
                self.output = self.root / ('package-' + str(len(list(self.root.iterdir()))))

                def run(args, **kwargs):
                    if args[-2:] == ['package', 'com.yuybox.app']:
                        return subprocess.CompletedProcess(args, 0, output, b'')
                    return self.success(args, **kwargs)

                with patch.object(module.subprocess, 'run', side_effect=run):
                    report = self.collect()
                self.assertFalse(report['collection_complete'])
                self.assertFalse(report['commands']['package.txt']['collected'])
                self.assertEqual((self.output / 'package.txt').read_bytes(), output)
                self.assertEqual(report['acceptance'], 'UNVERIFIED')

    def test_package_header_without_installed_version_never_completes(self):
        header = b'Package [com.yuybox.app] (abc123):\n'
        for body in (b'', b' versionCode=18\n', b' User 0: installed=true\n',
                     b' versionCode=0\n User 0: installed=true\n',
                     b' versionCode=unknown\n User 0: installed=true\n',
                     b' versionCode=18\n User 0: installed=false\n',
                     b' versionCode=18\n User 0: installed=trueish\n',
                     b'Package [com.other.app] (abc):\n versionCode=18\n User 0: installed=true\n'):
            with self.subTest(body=body):
                self.output = self.root / ('package-body-' + str(len(list(self.root.iterdir()))))

                def run(args, **kwargs):
                    if args[-2:] == ['package', 'com.yuybox.app']:
                        return subprocess.CompletedProcess(args, 0, header + body, b'')
                    return self.success(args, **kwargs)

                with patch.object(module.subprocess, 'run', side_effect=run):
                    report = self.collect()
                self.assertFalse(report['collection_complete'])
                self.assertFalse(report['commands']['package.txt']['collected'])

    def test_malformed_device_metadata_is_incomplete(self):
        for property_name, output, filename in (
                ('ro.build.version.sdk', b'permission denied\n', 'device-api.txt'),
                ('ro.build.version.sdk', b'0\n', 'device-api.txt'),
                ('ro.product.cpu.abi', b'unknown\n', 'device-abi.txt')):
            with self.subTest(property_name=property_name, output=output):
                self.output = self.root / ('metadata-' + str(len(list(self.root.iterdir()))))

                def run(args, **kwargs):
                    if args[-1] == property_name:
                        return subprocess.CompletedProcess(args, 0, output, b'')
                    return self.success(args, **kwargs)

                with patch.object(module.subprocess, 'run', side_effect=run):
                    report = self.collect()
                self.assertFalse(report['collection_complete'])
                self.assertFalse(report['commands'][filename]['collected'])

    def test_failed_command_preserves_other_evidence_and_reports_incomplete(self):
        def run(args, **kwargs):
            if 'logcat' in args:
                return subprocess.CompletedProcess(args, 1, b'', b'permission denied')
            return self.success(args, **kwargs)
        with patch.object(module.subprocess, 'run', side_effect=run):
            report = self.collect()
        self.assertFalse(report['collection_complete'])
        self.assertEqual((self.output / 'logcat.txt.stderr').read_bytes(), b'permission denied')
        self.assertTrue((self.output / 'services.txt').exists())

    def test_missing_adb_timeout_empty_and_unauthorized_are_incomplete(self):
        for result in (FileNotFoundError('private detail'),
                       subprocess.TimeoutExpired('adb', 30),
                       subprocess.CompletedProcess([], 0, b'', b''),
                       subprocess.CompletedProcess([], 0, b'unauthorized', b'')):
            with self.subTest(result=type(result).__name__):
                self.output = self.root / ('run-' + str(len(list(self.root.iterdir()))))
                kwargs = {'side_effect': result} if isinstance(result, Exception) else {'return_value': result}
                with patch.object(module.subprocess, 'run', **kwargs):
                    report = self.collect()
                self.assertFalse(report['collection_complete'])
                self.assertEqual(report['acceptance'], 'UNVERIFIED')

    def test_existing_directory_cannot_mix_rounds(self):
        self.output.mkdir()
        with patch.object(module.subprocess, 'run') as run:
            with self.assertRaises(FileExistsError):
                self.collect()
            run.assert_not_called()

    def test_timeout_keeps_partial_logs_without_claiming_completion(self):
        timeout = subprocess.TimeoutExpired('adb', 30, output=b'partial log', stderr=b'partial error')
        with patch.object(module.subprocess, 'run', side_effect=timeout):
            report = self.collect()
        self.assertEqual((self.output / 'logcat.txt').read_bytes(), b'partial log')
        self.assertEqual((self.output / 'logcat.txt.stderr').read_bytes(), b'partial error')
        self.assertTrue(report['commands']['logcat.txt']['partial'])
        self.assertFalse(report['collection_complete'])

    def test_explicit_device_is_required(self):
        with patch.object(module.subprocess, 'run') as run:
            with self.assertRaises(ValueError):
                module.collect(self.output, self.app, 'com.yuybox.app')
            run.assert_not_called()

    def test_repo_destination_rejected_with_valid_serial_before_adb(self):
        with patch.object(module.subprocess, 'run') as run:
            with self.assertRaisesRegex(ValueError, 'outside the repository'):
                module.collect(module.REPOSITORY / 'evidence/new', self.app, 'com.yuybox.app', 'test-device')
            run.assert_not_called()

    def test_invalid_package_rejected_with_valid_serial_and_destination_before_adb(self):
        with patch.object(module.subprocess, 'run') as run:
            with self.assertRaisesRegex(ValueError, 'Invalid package name'):
                module.collect(self.output, self.app, 'com.yuybox.app;id', 'test-device')
            run.assert_not_called()
        self.assertFalse(self.output.exists())

    def test_empty_export_rejected_before_adb(self):
        with patch.object(module.subprocess, 'run') as run:
            self.app.write_bytes(b'  \n')
            with self.assertRaisesRegex(ValueError, 'App export is empty'):
                self.collect()
            run.assert_not_called()
        self.assertFalse(self.output.exists())

    def test_share_scan_accepts_redacted_staging_but_not_credentials(self):
        staging = self.root / 'staging'
        staging.mkdir()
        log = staging / 'masked.log'
        log.write_text('startup failed; password=<redacted>\n')
        self.assertEqual(module.check_share(staging), 1)
        for content in ('password=example-secret', 'Authorization: Bearer example-secret',
                        'Basic ZXhhbXBsZTpleGFtcGxl', 'password%3Dexample-secret',
                        'vless://example-credential@example.invalid',
                        '{"publicKey":"example-secret"}',
                        'Authorization%3A%20Bearer%20example-secret'):
            with self.subTest(content=content):
                log.write_text(content)
                with self.assertRaises(ValueError):
                    module.check_share(staging)

    def test_share_scan_fails_closed_for_empty_binary_symlink_and_disguised_files(self):
        staging = self.root / 'staging'
        staging.mkdir()
        with self.assertRaises(ValueError):
            module.check_share(staging)
        log = staging / 'data.bin'
        log.write_bytes(b'\xff\xfe')
        with self.assertRaises(ValueError):
            module.check_share(staging)
        log.unlink()
        log.symlink_to(self.app)
        with self.assertRaises(ValueError):
            module.check_share(staging)
        log.unlink()
        (staging / 'build').mkdir()
        (staging / 'build' / 'data.bin').write_text('password=example-secret')
        with self.assertRaises(ValueError):
            module.check_share(staging)
        alias = self.root / 'alias'
        alias.symlink_to(staging, target_is_directory=True)
        with self.assertRaises(ValueError):
            module.check_share(alias)
        child = staging / 'child'
        child.mkdir()
        (child / 'masked.log').write_text('redacted log')
        with self.assertRaises(ValueError):
            module.check_share(alias / 'child')

    def test_share_scan_blocks_non_example_endpoints_and_ssh_addresses(self):
        staging = self.root / 'staging'
        staging.mkdir()
        log = staging / 'masked.log'
        for content in ('server=93.184.215.14:4567', 'server=10.45.67.89:4567',
                        'server%3D93.184.215.14%3A4567',
                        'ssh ' + 'user@93.184.215.14', 'ssh -p 4567 user@93.184.215.14'):
            with self.subTest(content=content):
                log.write_text(content)
                with self.assertRaises(ValueError):
                    module.check_share(staging)
        log.write_text('local=127.0.0.1:1080 example=192.0.2.1:4567 resolver=1.1.1.1:53')
        self.assertEqual(module.check_share(staging), 1)

    def test_share_scan_propagates_unreadable_subtree(self):
        staging = self.root / 'staging'
        staging.mkdir()
        (staging / 'safe.txt').write_text('redacted log')

        def walk(directory, onerror, **kwargs):
            onerror(PermissionError('unreadable subtree'))

        with patch.object(module.os, 'walk', side_effect=walk):
            with self.assertRaises(PermissionError):
                module.check_share(staging)

    def test_share_cli_returns_nonzero_without_leaking_matched_content(self):
        staging = self.root / 'staging'
        staging.mkdir()
        (staging / 'log.txt').write_text('password=example-secret')
        import io
        from contextlib import redirect_stderr
        errors = io.StringIO()
        with patch('sys.argv', ['collect-startup-evidence.py', '--check-share', str(staging)]):
            with redirect_stderr(errors), self.assertRaises(SystemExit) as exit:
                module.main()
        self.assertEqual(exit.exception.code, 1)
        self.assertIn('Sharing BLOCKED', errors.getvalue())
        self.assertNotIn('example-secret', errors.getvalue())


if __name__ == '__main__':
    unittest.main()
