#!/usr/bin/env python3
"""Private sender collector contract tests using fake ADB and synthetic pixels only."""
import importlib.util
import io
import json
from pathlib import Path
import shutil
import unittest
from unittest.mock import Mock, patch
import zipfile

spec = importlib.util.spec_from_file_location(
    "private_projection", Path(__file__).with_name("collect-private-projection.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class PrivateProjectionCollectorTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent / "build" / "private-projection-contract" / self._testMethodName
        self.root.mkdir(parents=True, exist_ok=True)
        self.client = module.Collector("adb", "authorized-sender")

    def tearDown(self):
        shutil.rmtree(self.root)

    def test_explicit_sender_and_screen_consent_and_private_control(self):
        with patch("sys.stderr", new=io.StringIO()):
            for args in [[], ["--serial", "s", "--output", "frame.zip"],
                         ["--output", "frame.zip", "--allow-private-screen"]]:
                with self.assertRaises(SystemExit):
                    module.parser().parse_args(args)
        with patch.object(self.client, "run",
                          side_effect=[b"1800000000\n", b"", b'data="OK"']) as run:
            self.client.command("start")
        self.assertIn("no_backup/projection-capture/command", run.call_args_list[1].args[0][-1])
        self.assertIn("ProjectionControlReceiver", run.call_args_list[2].args[0][-1])
        request = json.loads(run.call_args_list[1].args[1])
        self.assertEqual(self.client.token, request["token"])
        self.assertEqual("start", request["operation"])

    def test_success_and_failure_always_request_delete_and_never_publish_failed_sample(self):
        for state in ["COMPLETE", "FRAME_TIMEOUT"]:
            with patch.object(self.client, "command") as command, \
                    patch.object(self.client, "state", return_value=state), \
                    patch.object(self.client, "transfer") as transfer:
                if state == "COMPLETE":
                    self.client.collect(self.root / "sample.zip")
                    transfer.assert_called_once()
                else:
                    with self.assertRaises(module.CaptureError):
                        self.client.collect(self.root / "sample.zip")
                    transfer.assert_not_called()
                self.assertEqual(("delete",), command.call_args_list[-1].args)
        with patch.object(self.client, "command") as command, \
                patch.object(self.client, "state", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.client.collect(self.root / "sample.zip")
            self.assertEqual(("delete",), command.call_args_list[-1].args)

    def transfer(self, payloads, output):
        processes = [Mock(stdout=io.BytesIO(payload)) for payload in payloads]
        for process in processes:
            process.wait.return_value = 0
            process.poll.return_value = 0
        with patch.object(module.subprocess, "Popen", side_effect=processes) as popen, \
                patch.object(module.threading, "Timer"):
            self.client.transfer(output)
        for call in popen.call_args_list:
            self.assertEqual(self.client.adb, call.args[0][:3])
            self.assertIn(self.client.root + "/sample-" + self.client.token, call.args[0][-1])
        return processes

    def test_exclusive_binary_zip_and_invalid_or_oversized_transfer_cleanup(self):
        png = b"\x89PNG\r\n\x1a\nsynthetic-no-screen-content"
        metadata = b'{"ptsUs":123}'
        output = self.root / "frame.zip"
        self.transfer([png, png, metadata], output)
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(["input.png", "output.png", "metadata.json"], archive.namelist())
            self.assertEqual(png, archive.read("input.png"))
            self.assertEqual(metadata, archive.read("metadata.json"))
        with self.assertRaises(module.CaptureError):
            self.transfer([png], output)
        output.unlink()
        for payloads in [[b"not png"], [png, png, b"not json"]]:
            with self.assertRaises(module.CaptureError):
                self.transfer(payloads, output)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_name(output.name + ".partial").exists())
        with patch.object(module, "MAX_BYTES", 1), self.assertRaises(module.CaptureError):
            self.transfer([png], output)
        self.assertFalse(output.exists())
        self.assertFalse(output.with_name(output.name + ".partial").exists())

    def test_failed_cleanup_after_success_is_reported_not_silenced(self):
        with patch.object(self.client, "command", side_effect=[None, module.CaptureError("offline")]), \
                patch.object(self.client, "state", return_value="COMPLETE"), \
                patch.object(self.client, "transfer"):
            with self.assertRaisesRegex(module.CaptureError, "cleanup failed"):
                self.client.collect(self.root / "sample.zip")


if __name__ == "__main__":
    unittest.main()
