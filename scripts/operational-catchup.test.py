#!/usr/bin/env python3
"""Offline boundary tests for the guest calendar and QEMU result transport."""
import base64
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location(
    'operational_catchup_qa', Path(__file__).with_name('operational-catchup-qa.py'))
qa = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qa)


class Clock:
    def __init__(self, wall, max_advance=30.0):
        self.wall, self.elapsed, self.sleeps = wall, 0.0, []
        self.max_advance = max_advance

    def time(self):
        return self.wall

    def monotonic(self):
        return self.elapsed

    def sleep(self, requested):
        self.sleeps.append(requested)
        advance = min(requested, self.max_advance)
        self.wall += advance
        self.elapsed += advance


class CalendarWindowTests(unittest.TestCase):
    def wait(self, clock):
        return qa.wait_calendar_window(clock=clock.time, monotonic=clock.monotonic,
                                       sleep=clock.sleep)

    def test_safe_window_and_exact_hour_do_not_wait(self):
        for wall in (0.0, 3600.0, 3600.0 - 240.001):
            clock = Clock(wall)
            with self.subTest(wall=wall):
                self.assertEqual(self.wait(clock), 0.0)
                self.assertEqual(clock.sleeps, [])

    def test_four_minute_boundary_requests_at_most_241_seconds(self):
        clock = Clock(3600.0 - 240.0)
        self.assertEqual(self.wait(clock), 241.0)
        self.assertEqual(sum(clock.sleeps), 241.0)
        self.assertTrue(all(0 < delay <= 30 for delay in clock.sleeps))
        self.assertEqual(clock.wall, 3601.0)

    def test_fractional_boundary_waits_until_one_second_after_hour(self):
        clock = Clock(3600.0 - 239.5)
        self.assertEqual(self.wait(clock), 240.5)
        self.assertEqual(clock.wall, 3601.0)

    def test_last_fractional_second_does_not_fail_the_scenario(self):
        clock = Clock(3599.75)
        self.assertEqual(self.wait(clock), 1.25)
        self.assertEqual(clock.wall, 3601.0)

    def test_interrupted_sleep_reuses_one_deadline(self):
        clock = Clock(3590.0, max_advance=2.0)
        self.assertEqual(self.wait(clock), 11.0)
        self.assertEqual(clock.elapsed, 11.0)
        self.assertEqual(clock.wall, 3601.0)

    def test_nonfinite_wall_clock_fails_before_sleep(self):
        for wall in (float('nan'), float('inf')):
            clock = Clock(wall)
            with self.subTest(wall=wall), self.assertRaisesRegex(RuntimeError, 'CALENDAR_CLOCK_REJECTED'):
                self.wait(clock)
            self.assertEqual(clock.sleeps, [])

    def test_clock_regression_at_boundary_fails_without_unbounded_retry(self):
        clock = Clock(3599.0)
        def backwards_sleep(requested):
            clock.sleep(requested)
            clock.wall -= 2
        with self.assertRaisesRegex(RuntimeError, 'CALENDAR_WINDOW_NOT_READY'):
            qa.wait_calendar_window(clock=clock.time, monotonic=clock.monotonic,
                                    sleep=backwards_sleep)
        self.assertEqual(clock.elapsed, 2.0)
        self.assertEqual(clock.sleeps, [2.0])


class GuestResultTests(unittest.TestCase):
    def marker(self, report):
        return qa.RESULT_MARKER.encode() + base64.b64encode(json.dumps(report).encode()) + b'\r\n'

    def test_transport_requires_one_complete_report_and_all_checks(self):
        report = {'passed': True, 'checkCount': 18, 'checks': list(qa.EXPECTED_CHECKS),
                  'systemdVersion': 'systemd 252 (252.39-1~deb12u2)', 'pythonVersion': '3.13.17',
                  'kernelVersion': '6.1.0-57-amd64', 'firstInvocationIdObserved': True,
                  'calendarWaitSeconds': 0, 'catchupElapsedSeconds': 31.0, 'timeoutObservedSeconds': 118.5}
        frame = self.marker(report)
        self.assertEqual(qa.read_result(frame, 1), report)
        for serial, error in [
            (b'private stderr', 'GUEST_RESULT_MISSING'),
            (frame + frame, 'GUEST_RESULT_DUPLICATE'),
            (frame.rstrip(), 'GUEST_RESULT_MALFORMED'),
            (frame.rstrip() + b'!\n', 'GUEST_RESULT_MALFORMED'),
            (qa.RESULT_MARKER.encode() + b'eA==\n', 'GUEST_RESULT_MALFORMED'),
            (self.marker({'passed': 'true'}), 'GUEST_RESULT_MALFORMED'),
            (self.marker({'passed': True, 'checks': [], 'checkCount': 0}), 'GUEST_CHECKS_INCOMPLETE'),
            (self.marker(dict(report, systemdVersion='secret')), 'GUEST_RESULT_MALFORMED'),
            (self.marker(dict(report, timeoutObservedSeconds=float('nan'))), 'GUEST_RESULT_MALFORMED'),
        ]:
            with self.subTest(error=error), self.assertRaisesRegex(qa.QualificationFailure, '^' + error + '$'):
                qa.read_result(serial, serial.count(qa.RESULT_MARKER.encode()))
        self.assertNotIn('secret', json.dumps(qa.read_result(self.marker(dict(report, private='secret')), 1)))
        failure = {'passed': False, 'failureStage': 'secret', 'failureCode': 'secret',
                   'completedChecks': ['real_systemd_pid_1', 'secret'], 'journal': 'secret'}
        public = qa.read_result(self.marker(failure), 1)
        self.assertFalse(public['passed'])
        self.assertEqual(public['completedChecks'], ['real_systemd_pid_1'])
        self.assertNotIn('secret', json.dumps(public))

    def test_exit_timeout_signal_and_panic_have_separate_safe_evidence(self):
        for status, timed_out, serial, expected in [
            (0, False, b'Linux version private\nsystemd[1]: private', 'GUEST_RESULT_MISSING'),
            (0, False, b'Kernel panic - not syncing: private', 'GUEST_KERNEL_PANIC'),
            (1, False, b'private', 'QEMU_EXIT_NONZERO'),
            (-9, False, b'private', 'QEMU_TERMINATED_BY_SIGNAL'),
            (-9, True, b'private', 'GUEST_EXCEEDED_660_SECOND_BOUND'),
        ]:
            with self.subTest(expected=expected), tempfile.TemporaryDirectory() as temp, patch.object(qa.subprocess, 'Popen') as launch:
                proc = launch.return_value
                proc.returncode = status
                def start(*args, stdout, **kwargs):
                    stdout.write(serial)
                    return proc
                launch.side_effect = start
                if timed_out:
                    proc.wait.side_effect = [subprocess.TimeoutExpired('private', 660), status]
                report = qa.execute_qemu(['private'], Path(temp) / 'serial')
                self.assertEqual(report['failureCode'], expected)
                self.assertFalse(report['passed'])
                self.assertNotIn('private', json.dumps(report))
                evidence = report['bootDiagnostics']
                self.assertEqual(evidence['exitSignal'], -status if status < 0 else None)
                self.assertEqual(evidence['exitCode'], status if status >= 0 else None)
                self.assertEqual(evidence['kernelObserved'], b'Linux version' in serial)
                self.assertEqual(evidence['systemdObserved'], b'systemd[1]' in serial)
                self.assertEqual(proc.kill.called, timed_out)

    def test_launch_failure_and_unexpected_exceptions_do_not_echo_private_text(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(qa.subprocess, 'Popen', side_effect=OSError('sensitive path')):
            report = qa.execute_qemu(['private'], Path(temp) / 'serial')
            self.assertEqual(report['failureCode'], 'QEMU_START_FAILED')
            self.assertNotIn('sensitive', json.dumps(report))
        self.assertEqual(qa.public_failure_code(RuntimeError('secret')), 'QUALIFICATION_UNEXPECTED_FAILURE')

    def test_probe_failure_is_reportable_even_without_journal_service_or_writable_logs(self):
        with patch.object(qa, 'guest_main', side_effect=qa.QualificationFailure('READINESS_NOT_OBSERVED')), \
                patch.object(Path, 'write_text', side_effect=OSError('sensitive path')), \
                patch.object(qa, 'run', side_effect=AssertionError('report must not depend on a guest service')):
            report = qa.guest_result()
        self.assertEqual(report['failureCode'], 'READINESS_NOT_OBSERVED')
        self.assertFalse(report['passed'])
        self.assertNotIn('sensitive', json.dumps(report))


if __name__ == '__main__':
    unittest.main()
