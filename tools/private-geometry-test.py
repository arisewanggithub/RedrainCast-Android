#!/usr/bin/env python3
"""Metadata trace contracts; fake ADB only, no private screen content or device access."""
import importlib.util
import io
import json
from pathlib import Path
import shutil
import unittest
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location(
    "private_geometry", Path(__file__).with_name("collect-private-geometry.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class PrivateGeometryCollectorTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent / "build" / "private-geometry-contract" / self._testMethodName
        self.root.mkdir(parents=True, exist_ok=True)
        self.client = module.Collector("adb", "authorized-device")

    def tearDown(self):
        shutil.rmtree(self.root)

    def test_explicit_consent_selector_and_private_ticket_are_required(self):
        with patch("sys.stderr", new=io.StringIO()):
            for args in [[], ["--serial", "s", "--action", "start"],
                         ["--action", "start", "--allow-private-geometry"]]:
                with self.assertRaises(SystemExit):
                    module.parser().parse_args(args)
            with self.assertRaises(SystemExit):
                module.main(["--serial", "s", "--action", "finish", "--allow-private-geometry"])
        with patch.object(self.client, "run",
                          side_effect=[b"1800000000\n", b"", b'data="OK"']) as run:
            self.client.command("start", 60)
        request = json.loads(run.call_args_list[1].args[1])
        self.assertEqual(60_000, request["durationMs"])
        self.assertIn("no_backup/geometry-trace/command", run.call_args_list[1].args[0][-1])
        self.assertIn("GeometryControlReceiver", run.call_args_list[2].args[0][-1])

    def transfer(self, payload, output):
        process = Mock(stdout=io.BytesIO(payload))
        process.wait.return_value = 0
        process.poll.return_value = 0
        with patch.object(module.subprocess, "Popen", return_value=process) as popen, \
                patch.object(module.threading, "Timer"):
            self.client.transfer(output)
        self.assertEqual(self.client.adb, popen.call_args.args[0][:3])
        self.assertEqual(self.client.root + "/sample-" + self.client.token + ".json", popen.call_args.args[0][-1])

    def test_bounded_exclusive_transfer_checks_token_and_preserves_existing_output(self):
        output = self.root / "trace.json"
        payload = json.dumps({"token": self.client.token, "events": []}).encode()
        self.transfer(payload, output)
        with self.assertRaises(module.CaptureError):
            self.transfer(payload, output)
        self.assertEqual(payload, output.read_bytes())
        output.unlink()
        for invalid in [b"not json", b"[]", b'{"token":"wrong","events":[]}']:
            with self.assertRaises(module.CaptureError):
                self.transfer(invalid, output)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_name(output.name + ".partial").exists())
        with patch.object(module, "MAX_BYTES", 1), self.assertRaises(module.CaptureError):
            self.transfer(payload, output)
        self.assertFalse(output.exists())

    def test_failed_transfer_is_retryable_and_failed_cleanup_is_reported(self):
        with patch.object(self.client, "command") as command, \
                patch.object(self.client, "transfer", side_effect=module.CaptureError("offline")):
            with self.assertRaises(module.CaptureError):
                self.client.finish(self.root / "trace.json")
            command.assert_called_once_with("finish")
        with patch.object(self.client, "command", side_effect=[None, module.CaptureError("offline")]), \
                patch.object(self.client, "transfer"):
            with self.assertRaisesRegex(module.CaptureError, "Saved locally.*cleanup failed"):
                self.client.finish(self.root / "trace.json")

    def test_start_returns_immediately_and_prints_cleanup_token_even_if_acknowledgement_is_lost(self):
        for error in [None, module.CaptureError("lost ack")]:
            with patch.object(module, "Collector", return_value=self.client), \
                    patch.object(self.client, "command", side_effect=error) as command, \
                    patch.object(self.client, "state") as state, \
                    patch("sys.stdout", new=io.StringIO()) as stdout, \
                    patch("sys.stderr", new=io.StringIO()):
                code = module.main(["--serial", "s", "--action", "start", "--duration", "30",
                                    "--allow-private-geometry"])
                self.assertEqual(1 if error else 0, code)
                self.assertIn(self.client.token, stdout.getvalue())
                command.assert_called_once_with("start", 30)
                state.assert_not_called()

    def test_rolling_is_explicit_and_probed_before_arming_with_long_bounded_default(self):
        with patch.object(module, "Collector", return_value=self.client), \
                patch.object(self.client, "command") as command, \
                patch.object(self.client, "state") as state, \
                patch("sys.stdout", new=io.StringIO()):
            self.assertEqual(0, module.main(["--serial", "s", "--action", "start",
                                            "--rolling", "--allow-private-geometry"]))
            self.assertEqual([("capabilities",), ("start-rolling", 600)],
                             [call.args for call in command.call_args_list])
            state.assert_not_called()
        with patch.object(module, "Collector", return_value=self.client), \
                patch.object(self.client, "command",
                             side_effect=module.CaptureError("INVALID_OPERATION")) as command, \
                patch("sys.stdout", new=io.StringIO()), patch("sys.stderr", new=io.StringIO()):
            self.assertEqual(1, module.main(["--serial", "s", "--action", "start",
                                            "--rolling", "--allow-private-geometry"]))
            command.assert_called_once_with("capabilities")
        with patch("sys.stderr", new=io.StringIO()):
            for arguments in [
                ["--action", "start", "--rolling", "--duration", "901"],
                ["--action", "start", "--duration", "61"],
                ["--action", "finish", "--rolling", "--token", self.client.token],
            ]:
                with self.assertRaises(SystemExit):
                    module.main(["--serial", "s", "--allow-private-geometry"] + arguments)

    def test_capability_probe_never_arms_and_rolling_repro_is_stopped_then_transferred(self):
        with patch.object(module, "Collector", return_value=self.client), \
                patch.object(self.client, "command") as command, \
                patch("sys.stdout", new=io.StringIO()):
            self.assertEqual(0, module.main(["--serial", "s", "--action", "capabilities",
                                            "--allow-private-geometry"]))
            command.assert_called_once_with("capabilities")
        output = self.root / "rolling.json"
        payload = json.dumps({"token": self.client.token, "mode": "rolling",
                              "capacity": 20_480, "overwrittenReservations": 99,
                              "oldestRetainedMonotonicNs": 100, "newestRetainedMonotonicNs": 200,
                              "events": [{"sequence": 99, "event": "reproduced"}]}).encode()
        process = Mock(stdout=io.BytesIO(payload))
        process.wait.return_value = 0
        process.poll.return_value = 0
        with patch.object(self.client, "command") as command, \
                patch.object(module.subprocess, "Popen", return_value=process), \
                patch.object(module.threading, "Timer"):
            self.client.finish(output)
            self.assertEqual([("finish",), ("delete",)], [call.args for call in command.call_args_list])
        self.assertEqual(99, json.loads(output.read_bytes())["overwrittenReservations"])

    def test_large_rolling_transfer_is_allowed_but_legacy_bound_and_capacity_are_checked(self):
        data = {"token": self.client.token, "mode": "rolling", "capacity": 20_480,
                "events": [{"sequence": i, "event": "synthetic", "value": "x" * 900}
                           for i in range(5000)]}
        payload = json.dumps(data).encode()
        self.assertGreater(len(payload), 4 * 1024 * 1024)
        output = self.root / "large.json"
        self.transfer(payload, output)
        self.assertEqual(payload, output.read_bytes())
        output.unlink()
        for update in ({"mode": "bounded"}, {"capacity": 2048},
                       {"events": [{}] * 20_481}, {"mode": "bounded", "events": [{}] * 2049}):
            with self.assertRaises(module.CaptureError):
                self.transfer(json.dumps({**data, **update}).encode(), output)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_name(output.name + ".partial").exists())


if __name__ == "__main__":
    unittest.main()
