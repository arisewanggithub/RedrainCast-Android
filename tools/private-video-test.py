#!/usr/bin/env python3
"""Private collector tests. No ADB connection, device, muxer, or third-party service."""
import importlib.util
import io
import json
from pathlib import Path
import shutil
import unittest
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location(
    "private_video", Path(__file__).with_name("collect-private-video.py"))
collector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(collector)


class PrivateCollectorTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent / "build" / "private-video-contract" / self._testMethodName
        self.root.mkdir(parents=True, exist_ok=True)
        self.client = collector.Collector("adb", "already-authorized-serial")

    def tearDown(self):
        shutil.rmtree(self.root)

    def test_explicit_opt_in_serial_and_bounded_duration_required(self):
        with patch("sys.stderr", new=io.StringIO()):
            for args in [
                ["--serial", "s", "--duration", "1", "--output", "sample.mp4"],
                ["--duration", "1", "--output", "sample.mp4", "--allow-private-video"],
                ["--serial", "s", "--duration", "31", "--output", "sample.mp4", "--allow-private-video"],
            ]:
                with self.assertRaises(SystemExit):
                    collector.parser().parse_args(args)
        with self.assertRaises(collector.CaptureError):
            collector.Collector("adb", "-unexpected-option")

    def test_private_one_use_ticket_and_explicit_device_only_shell_control(self):
        responses = [b"1800000000\n", b"", b'Broadcast completed: result=0, data="OK"\n']
        with patch.object(self.client, "run", side_effect=responses) as run:
            self.client.command("start", 3)
        args, data = run.call_args_list[1].args
        ticket = json.loads(data)
        self.assertEqual(3000, ticket["durationMs"])
        self.assertEqual(1800000000000, ticket["issuedMs"])
        self.assertEqual(self.client.token, ticket["token"])
        self.assertIn("run-as", args[-1])
        self.assertIn("command.json", args[-1])
        self.assertIn("CaptureControlReceiver", run.call_args_list[2].args[0][-1])
        with patch.object(self.client, "run", return_value=b'{"token":"wrong","state":"COMPLETE"}'):
            with self.assertRaises(collector.CaptureError):
                self.client.state()

    def test_success_and_failure_always_delete_private_receiver_copy(self):
        for state in ["COMPLETE", "ROTATION_CHANGED"]:
            with patch.object(self.client, "command") as command, \
                    patch.object(self.client, "state", return_value=state), \
                    patch.object(self.client, "transfer") as transfer:
                if state == "COMPLETE":
                    self.client.collect(1, self.root / "sample.mp4")
                    transfer.assert_called_once()
                else:
                    with self.assertRaisesRegex(collector.CaptureError, "ROTATION_CHANGED"):
                        self.client.collect(1, self.root / "sample.mp4")
                    transfer.assert_not_called()
                self.assertEqual(("delete",), command.call_args_list[-1].args)

    def test_ctrl_c_and_transfer_errors_cancel_without_publishing_success(self):
        for error in [KeyboardInterrupt(), collector.CaptureError("transfer failed")]:
            with patch.object(self.client, "command") as command, \
                    patch.object(self.client, "state", return_value="COMPLETE"), \
                    patch.object(self.client, "transfer", side_effect=error):
                with self.assertRaises(type(error)):
                    self.client.collect(1, self.root / "sample.mp4")
                self.assertEqual(("delete",), command.call_args_list[-1].args)

    def transfer(self, payload, output):
        process = Mock(stdout=io.BytesIO(payload))
        process.wait.return_value = 0
        process.poll.return_value = 0
        with patch.object(collector.subprocess, "Popen", return_value=process) as popen, \
                patch.object(collector.threading, "Timer") as watchdog:
            self.client.transfer(output)
        watchdog.assert_called_once_with(20, process.kill)
        watchdog.return_value.cancel.assert_called_once()
        process.wait.assert_called_once_with(timeout=12)
        self.assertEqual(self.client.adb, popen.call_args.args[0][:3])
        self.assertEqual(collector.ROOT + "/sample-" + self.client.token + ".mp4",
                         popen.call_args.args[0][-1])
        return process

    def test_binary_transfer_is_exclusive_and_cleans_partial_on_limits_and_invalid_files(self):
        output = self.root / "sample.mp4"
        payload = b"\x00\x00\x00\x18ftypisom\r\n\x00\xff"
        self.transfer(payload, output)
        self.assertEqual(payload, output.read_bytes())
        self.assertFalse(output.with_name(output.name + ".partial").exists())
        with self.assertRaises(collector.CaptureError):
            self.transfer(payload, output)
        self.assertEqual(payload, output.read_bytes())
        output.unlink()
        with self.assertRaises(collector.CaptureError):
            self.transfer(b"invalid mp4 file contents", output)
        self.assertFalse(output.exists())
        for data in [b"not an mp4 stream", payload]:
            with patch.object(collector, "MAX_FILE_BYTES", 12), self.assertRaises(collector.CaptureError):
                self.transfer(data, output)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_name(output.name + ".partial").exists())

    def test_deadline_requests_deletion_instead_of_waiting_forever(self):
        with patch.object(self.client, "command") as command, \
                patch.object(self.client, "state", return_value="WAITING_KEYFRAME_NO_REQUEST_AVAILABLE"), \
                patch.object(collector.time, "monotonic", side_effect=[0, 23]):
            with self.assertRaisesRegex(collector.CaptureError, "deadline"):
                self.client.collect(1, self.root / "sample.mp4")
            self.assertEqual(("delete",), command.call_args_list[-1].args)

    def test_collection_outlives_individual_adb_timeout_and_then_transfers_and_deletes(self):
        output = self.root / "sample.mp4"
        with patch.object(self.client, "command") as command, \
                patch.object(self.client, "state", side_effect=[
                    "WAITING_KEYFRAME_NO_REQUEST_AVAILABLE", "COMPLETE"]), \
                patch.object(self.client, "transfer") as transfer, \
                patch.object(collector.time, "monotonic", side_effect=[0, 22.999]), \
                patch.object(collector.time, "sleep"):
            self.client.collect(1, output)
            transfer.assert_called_once_with(output)
            self.assertEqual([("start", 1), ("delete",)], [call.args for call in command.call_args_list])
        completed = Mock(returncode=0, stdout=b"private metadata")
        with patch.object(collector.subprocess, "run", return_value=completed) as run:
            self.client.run(["exec-out", "run-as", collector.PACKAGE, "cat", collector.ROOT + "/status.json"])
        self.assertEqual(12, run.call_args.kwargs["timeout"])

    def test_failed_authorization_does_not_cancel_another_capture(self):
        with patch.object(self.client, "command", side_effect=collector.CaptureError("BUSY")) as command:
            with self.assertRaises(collector.CaptureError):
                self.client.collect(1, self.root / "sample.mp4")
            self.assertEqual(("start", 1), command.call_args_list[0].args)
            self.assertEqual(("delete",), command.call_args_list[-1].args)


if __name__ == "__main__":
    unittest.main()
