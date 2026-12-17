#!/usr/bin/env python3
"""Explicit, debug-only, private ADB collection of receiver incoming PCM audio."""
import argparse
import importlib.util
import os
from pathlib import Path
import struct
import sys
import threading

spec = importlib.util.spec_from_file_location("private_video_collector",
                                             Path(__file__).with_name("collect-private-video.py"))
video = importlib.util.module_from_spec(spec)
spec.loader.exec_module(video)


class Collector(video.Collector):
    root = "no_backup/audio-capture"
    control_component = "dev.redrain.cast.capture.AudioCaptureControlReceiver"
    extension = ".wav"
    media_name = "WAV"
    pending = {"WAITING_PACKET", "RECORDING"}
    keyframe_wait_seconds = 15
    recording_grace_seconds = 5
    max_file_bytes = 8 * 1024 * 1024

    def wait(self):
        threading.Event().wait(0.1)

    def validate(self, header, total):
        if len(header) != 44 or header[:4] != b"RIFF" or header[8:16] != b"WAVEfmt ":
            return False
        if header[36:40] != b"data":
            return False
        riff, fmt, encoding, channels, rate, byte_rate, alignment, bits, data = struct.unpack(
            "<I I H H I I H H I", header[4:8] + header[16:36] + header[40:44])
        return (riff == total - 8 and fmt == 16 and encoding == 1 and channels in (1, 2) and
                rate == 48000 and bits == 16 and alignment == channels * 2 and
                byte_rate == rate * alignment and data == total - 44 and data > 0 and
                data % alignment == 0)


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--adb", default=os.environ.get("ADB") or
                        str(Path(os.environ.get("LOCALAPPDATA", "")) /
                            "Android" / "Sdk" / "platform-tools" / "adb.exe"))
    result.add_argument("--serial", required=True, help="Explicit already-authorized receiver ADB serial")
    result.add_argument("--duration", required=True, type=video.duration, help="Audio duration in seconds (1..30)")
    result.add_argument("--output", required=True, type=Path, help="Private local WAV path (must not exist)")
    result.add_argument("--allow-private-audio", action="store_true", required=True,
                        help="Consent to copy actual received audio to this PC (not diagnostics)")
    return result


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.output.exists() or args.output.with_name(args.output.name + ".partial").exists():
            raise video.CaptureError("Output or partial file already exists")
        Collector(args.adb, args.serial).collect(args.duration, args.output)
    except (video.CaptureError, KeyboardInterrupt) as error:
        print(str(error) if isinstance(error, video.CaptureError) else "Cancelled", file=sys.stderr)
        return 1
    print("Private incoming PCM WAV saved locally. Treat it as sensitive audio content.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
