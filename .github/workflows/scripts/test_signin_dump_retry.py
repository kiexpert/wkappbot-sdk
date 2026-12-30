"""Host regression only: drive the actual screen function with simulated adb."""
import importlib.util
import pathlib
import subprocess
import unittest
from types import SimpleNamespace
from unittest.mock import patch
path = pathlib.Path(__file__).with_name('android-appbot-signin-proof.py')
spec = importlib.util.spec_from_file_location('signin', path)
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
XML = '<hierarchy><node text="Weiter zzz" bounds="[1,2][3,4]" /></hierarchy>'
STALE = '<hierarchy><node text="stale" /></hierarchy>'

class FakeAdb:

    def __init__(self, outcomes, xml=XML, fail_read=None, fail_clean=False):
        self.outcomes = list(outcomes)
        self.xml = xml
        self.fail_read = fail_read
        self.fail_clean = fail_clean
        self.files = {}
        self.dump_paths = []
        self.cat_paths = []
        self.removals = []

    def __call__(self, *args, timeout=120):
        file = args[-1]
        if args[:3] == ('shell', 'rm', '-f'):
            self.removals.append(file)
            if self.fail_clean and file in self.files:
                raise subprocess.CalledProcessError(1, args)
            self.files.pop(file, None)
            return ''
        if args[:3] == ('shell', 'uiautomator', 'dump'):
            self.dump_paths.append(file)
            assert timeout == 20
            outcome = self.outcomes.pop(0)
            if outcome == 'nofile':
                return 'ERROR: could not get idle state.\n'
            if outcome:
                # Even syntactically valid XML from a killed dump must never be read.
                self.files[file] = STALE
                if isinstance(outcome, BaseException):
                    raise outcome
                raise subprocess.CalledProcessError(outcome, args)
            self.files[file] = self.xml
            return 'UI hierarchy dumped to: ' + file
        if args[:2] == ('shell', 'cat'):
            self.cat_paths.append(file)
            assert timeout == 10
            if self.fail_read:
                raise self.fail_read
            return self.files[file]
        raise AssertionError(args)

class TestFreshDump(unittest.TestCase):

    def perform(self, adb):
        with patch.object(m, 'adb', adb), patch.object(m.time, 'sleep') as sleep:
            try:
                return m.screen()
            finally:
                self.sleeps = sleep.call_count

    def test_first_success(self):
        a = FakeAdb([0])
        self.assertEqual(self.perform(a), XML)
        self.assertEqual(a.cat_paths, a.dump_paths)
        self.assertEqual(self.sleeps, 0)
        self.assertEqual(a.files, {})

    def test_137_then_fresh(self):
        a = FakeAdb([137, 0])
        self.assertEqual(self.perform(a), XML)
        self.assertEqual(a.cat_paths, [a.dump_paths[1]])
        self.assertEqual(len(set(a.dump_paths)), 2)
        self.assertEqual(self.sleeps, 1)
        self.assertEqual(a.files, {})
        self.assertEqual(a.removals, [p for p in a.dump_paths for _ in range(2)])

    def test_137_three_times_fails(self):
        a = FakeAdb([137, 137, 137])
        self.assertRaises(subprocess.CalledProcessError, self.perform, a)
        self.assertEqual(a.cat_paths, [])
        self.assertEqual(len(set(a.dump_paths)), 3)
        self.assertEqual(self.sleeps, 2)
        self.assertEqual(a.files, {})

    def test_no_file_then_fresh(self):
        a = FakeAdb(['nofile', 0])
        self.assertEqual(self.perform(a), XML)
        self.assertEqual(a.cat_paths, [a.dump_paths[1]])
        self.assertEqual(len(set(a.dump_paths)), 2)
        self.assertEqual(self.sleeps, 1)

    def test_no_file_three_times_fails_with_its_output(self):
        a = FakeAdb(['nofile'] * 3)
        with self.assertRaisesRegex(RuntimeError, 'could not get idle state'):
            self.perform(a)
        self.assertEqual(a.cat_paths, [])
        self.assertEqual(len(set(a.dump_paths)), 3)
        self.assertEqual(self.sleeps, 2)

    def test_other_exit_fails_immediately(self):
        a = FakeAdb([1, 0])
        self.assertRaises(subprocess.CalledProcessError, self.perform, a)
        self.assertEqual(len(a.dump_paths), 1)
        self.assertEqual(a.cat_paths, [])
        self.assertEqual(self.sleeps, 0)

    def test_timeout_fails_immediately(self):
        a = FakeAdb([subprocess.TimeoutExpired('dump', 20), 0])
        self.assertRaises(subprocess.TimeoutExpired, self.perform, a)
        self.assertEqual(len(a.dump_paths), 1)
        self.assertEqual(a.cat_paths, [])

    def test_corrupt_xml_rejected(self):
        a = FakeAdb([0], xml='<hierarchy>')
        self.assertRaises(m.ET.ParseError, self.perform, a)
        self.assertEqual(len(a.dump_paths), 1)
        self.assertEqual(a.files, {})

    def test_wrong_root_rejected(self):
        a = FakeAdb([0], xml='<other/>')
        self.assertRaises(ValueError, self.perform, a)
        self.assertEqual(len(a.dump_paths), 1)

    def test_cat_error_not_retried(self):
        a = FakeAdb([0], fail_read=subprocess.CalledProcessError(137, 'cat'))
        self.assertRaises(subprocess.CalledProcessError, self.perform, a)
        self.assertEqual(len(a.dump_paths), 1)

    def test_cleanup_failure_does_not_reuse(self):
        a = FakeAdb([137, 0], fail_clean=True)
        self.assertEqual(self.perform(a), XML)
        self.assertEqual(a.cat_paths, [a.dump_paths[1]])
        self.assertNotEqual(*a.dump_paths)

    def test_predelete_failure_no_dump(self):
        calls = []

        def adb(*args, **kwargs):
            calls.append(args)
            raise subprocess.CalledProcessError(1, args)

        self.assertRaises(subprocess.CalledProcessError, self.perform, adb)
        self.assertEqual([args[:3] for args in calls], [('shell', 'rm', '-f')] * 2)

class FlowAdb(FakeAdb):
    """Synthetic device transport; actual run(), wait(), screen(), tap() control flow."""

    def __init__(self, premature=False):
        super().__init__([])
        self.stand = SimpleNamespace(server_address=('127.0.0.1', 12345), base='http://127.0.0.1:12345', approved=None, manual=False, serve_forever=lambda: None)
        self.page = 'start'
        self.moved = False
        self.premature = premature
        self.manual_killed = False
        self.taps = []

    def sleep(self, n):
        if n == 10:
            self.moved = True
            if self.premature:
                self.stand.approved = m.CODE

    def __call__(self, *args, timeout=120):
        if args[:2] == ('logcat', '-c'):
            return ''
        if args[:3] == ('logcat', '-d', '-s'):
            return 'scripts done old answer="no-field" boxes="________" new answer="filled" boxes="ABCD1234"'
        if args[:3] == ('shell', 'am', 'start'):
            self.page = 'signin'
            return ''
        if args[:3] == ('shell', 'input', 'tap'):
            xy = tuple(map(int, args[-2:]))
            self.taps.append(xy)
            if self.page == 'signin':
                if self.stand.manual:
                    self.page = 'unknown'
                else:
                    self.stand.approved = m.CODE
                    self.page = 'repos'
            elif self.page == 'unknown':
                # Target moved during the wait; old coordinates must not be used.
                if xy != (30, 40):
                    raise AssertionError('stale manual target')
                self.stand.approved = m.CODE
                self.page = 'repos'
            return ''
        if args[:3] == ('shell', 'uiautomator', 'dump'):
            if self.page == 'unknown' and (not self.manual_killed):
                self.manual_killed = True
                self.outcomes = [137]
            else:
                self.outcomes = [0]
            if self.page == 'signin':
                self.xml = '<hierarchy><node text="GITHUB 로그인" class="Button" bounds="[0,0][2,2]" /></hierarchy>'
            elif self.page == 'unknown':
                bounds = '[20,30][40,50]' if self.moved else '[1,2][3,4]'
                self.xml = '<hierarchy><node text="Weiter zzz" bounds="' + bounds + '" /></hierarchy>'
            elif self.page == 'repos':
                self.xml = '<hierarchy>' + ''.join(('<node text="' + x + '" checked="true" />' for x in m.REPOSITORIES)) + '</hierarchy>'
            else:
                raise AssertionError(self.page)
            return super().__call__(*args, timeout=timeout)
        if args[:3] == ('shell', 'rm', '-f') or args[:2] == ('shell', 'cat'):
            return super().__call__(*args, timeout=timeout)
        return ''

class TestFlow(unittest.TestCase):

    def exercise(self, adb):
        with patch.object(m, 'Stand', lambda: adb.stand), patch.object(m, 'adb', adb), patch.object(m.time, 'sleep', adb.sleep):
            m.run('synthetic-no-apk')

    def test_manual_after_retry_and_fresh_target(self):
        a = FlowAdb()
        self.exercise(a)
        self.assertTrue(a.manual_killed)
        self.assertEqual(a.taps, [(1, 1), (1, 1), (30, 40)])
        self.assertEqual(a.stand.approved, m.CODE)

    def test_early_approval_remains_failure(self):
        a = FlowAdb(premature=True)
        with self.assertRaisesRegex(SystemExit, 'app pressed a button'):
            self.exercise(a)
        self.assertEqual(a.taps, [(1, 1), (1, 1)])
if __name__ == '__main__':
    unittest.main(verbosity=2)
