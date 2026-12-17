#!/usr/bin/env python3
"""Private audio collector tests; no ADB or device."""
import importlib.util
import io
import json
from pathlib import Path
import shutil
import struct
import unittest
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location("private_audio", Path(__file__).with_name("collect-private-audio.py"))
collector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(collector)


class PrivateAudioCollectorTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent / "build" / "private-audio-contract" / self._testMethodName
        self.root.mkdir(parents=True, exist_ok=True)
        self.client = collector.Collector("adb", "receiver")

    def tearDown(self):
        shutil.rmtree(self.root)

    def wav(self, data=b"\x01\x02\x03\x04"):
        return (b"RIFF" + struct.pack("<I", len(data) + 36) + b"WAVEfmt " +
                struct.pack("<IHHIIHH", 16, 1, 2, 48000, 192000, 4, 16) +
                b"data" + struct.pack("<I", len(data)) + data)

    def test_opt_in_serial_duration_and_audio_control(self):
        with patch("sys.stderr", new=io.StringIO()):
            for args in [[], ["--serial", "s", "--duration", "1", "--output", "sample.wav"],
                         ["--serial", "s", "--duration", "31", "--output", "sample.wav", "--allow-private-audio"]]:
                with self.assertRaises(SystemExit):
                    collector.parser().parse_args(args)
        with patch.object(self.client, "run", side_effect=[
                b"1800000000\n", b"", b'Broadcast completed: result=0, data="OK"\n']) as run:
            self.client.command("start", 3)
        self.assertEqual("start", json.loads(run.call_args_list[1].args[1])["operation"])
        self.assertIn("no_backup/audio-capture", run.call_args_list[1].args[0][-1])
        self.assertIn("AudioCaptureControlReceiver", run.call_args_list[2].args[0][-1])

    def test_transfer_validates_wav_and_exclusive_publication(self):
        output = self.root / "sample.wav"
        for payload in [self.wav(), b"invalid wav", self.wav()[:-1]]:
            process = Mock(stdout=io.BytesIO(payload))
            process.wait.return_value = 0
            process.poll.return_value = 0
            with patch.object(collector.video.subprocess, "Popen", return_value=process) as popen, \
                    patch.object(collector.video.threading, "Timer"):
                if payload == self.wav():
                    self.client.transfer(output)
                    self.assertEqual(self.wav(), output.read_bytes())
                    self.assertIn("audio-capture/sample-" + self.client.token + ".wav",
                                  popen.call_args.args[0][-1])
                    output.unlink()
                else:
                    with self.assertRaises(collector.video.CaptureError):
                        self.client.transfer(output)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_name(output.name + ".partial").exists())

    def test_waiting_failure_and_cleanup(self):
        for state in ["COMPLETE", "UNSUPPORTED_CODEC", "WAITING_PACKET", "RECORDING"]:
            with patch.object(self.client, "command") as command, \
                    patch.object(self.client, "state", return_value=state), \
                    patch.object(self.client, "transfer") as transfer, \
                    patch.object(collector.video.time, "monotonic", side_effect=[0, 23]):
                if state == "COMPLETE":
                    self.client.collect(1, self.root / "sample.wav")
                    transfer.assert_called_once()
                else:
                    with self.assertRaises(collector.video.CaptureError):
                        self.client.collect(1, self.root / "sample.wav")
                self.assertEqual(("delete",), command.call_args_list[-1].args)


if __name__ == "__main__":
    unittest.main()
