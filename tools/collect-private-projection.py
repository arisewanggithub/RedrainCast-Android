#!/usr/bin/env python3
"""Explicit debug-only sender GPU snapshot collection over private ADB; never a LAN endpoint."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
import zipfile

spec = importlib.util.spec_from_file_location(
    "private_video", Path(__file__).with_name("collect-private-video.py"))
private = importlib.util.module_from_spec(spec)
spec.loader.exec_module(private)
CaptureError = private.CaptureError
MAX_BYTES = 40 * 1024 * 1024


class Collector(private.Collector):
    root = "no_backup/projection-capture"
    control_component = "dev.redrain.cast.capture.ProjectionControlReceiver"

    def transfer(self, destination):
        destination = Path(destination)
        partial = destination.with_name(destination.name + ".partial")
        if destination.exists():
            raise CaptureError("Output already exists; choose a private destination")
        created = False
        total = 0
        try:
            fd = os.open(partial, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            created = True
            with os.fdopen(fd, "wb") as file, zipfile.ZipFile(file, "w") as archive:
                for suffix, name in [("input.png", "input.png"), ("output.png", "output.png"),
                                     ("metadata.json", "metadata.json")]:
                    process = subprocess.Popen(self.adb + ["exec-out", "run-as", private.PACKAGE, "cat",
                        self.root + "/sample-" + self.token + "-" + suffix],
                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
                    watchdog = threading.Timer(20, process.kill)
                    watchdog.daemon = True
                    watchdog.start()
                    header = bytearray()
                    count = 0
                    try:
                        with archive.open(name, "w") as output:
                            while True:
                                chunk = process.stdout.read(64 * 1024)
                                if not chunk:
                                    break
                                total += len(chunk)
                                count += len(chunk)
                                if total > MAX_BYTES or name.endswith(".json") and count > 64 * 1024:
                                    raise CaptureError("Private snapshot byte limit exceeded")
                                if len(header) < 64 * 1024:
                                    header.extend(chunk[:64 * 1024 - len(header)])
                                output.write(chunk)
                        if process.wait(timeout=12) != 0 or count == 0:
                            raise CaptureError("Private snapshot transfer failed")
                        if name.endswith(".png") and header[:8] != b"\x89PNG\r\n\x1a\n":
                            raise CaptureError("Invalid snapshot PNG")
                        if name.endswith(".json"):
                            json.loads(header)
                    finally:
                        watchdog.cancel()
                        if process.poll() is None:
                            process.kill()
                            process.wait()
                        process.stdout.close()
            os.link(partial, destination)
        except (OSError, ValueError, subprocess.TimeoutExpired) as error:
            raise CaptureError("Private snapshot transfer failed") from error
        finally:
            if created:
                partial.unlink(missing_ok=True)

    def collect(self, output):
        original_error = None
        started = False
        try:
            self.command("start")
            started = True
            deadline = time.monotonic() + 20
            while True:
                state = self.state()
                if state == "COMPLETE":
                    break
                if state != "WAITING_FRAME":
                    raise CaptureError("Sender snapshot did not complete")
                if time.monotonic() >= deadline:
                    raise CaptureError("Sender snapshot deadline exceeded")
                time.sleep(0.1)
            self.transfer(output)
        except BaseException as error:
            original_error = error
            raise
        finally:
            try:
                self.command("delete")
            except CaptureError:
                if started and original_error is None:
                    raise CaptureError("Saved locally; sender cleanup failed. Private copy expires within "
                                       "120 seconds after completion, or at next app start")


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--adb", default=os.environ.get("ADB") or
                        str(Path(os.environ.get("LOCALAPPDATA", "")) /
                            "Android" / "Sdk" / "platform-tools" / "adb.exe"))
    result.add_argument("--serial", required=True, help="Explicit already-authorized sender transport")
    result.add_argument("--output", required=True, type=Path, help="New ZIP path in a private local directory")
    result.add_argument("--allow-private-screen", required=True, action="store_true",
                        help="Consent to copy sender screen pixels; GPU readback may stall the current cast")
    return result


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.output.exists() or args.output.with_name(args.output.name + ".partial").exists():
            raise CaptureError("Output or partial file already exists")
        print("One-frame GPU readback may temporarily stall the active sender.", file=sys.stderr)
        Collector(args.adb, args.serial).collect(args.output)
    except (CaptureError, KeyboardInterrupt) as error:
        print(str(error) if isinstance(error, CaptureError) else "Cancelled", file=sys.stderr)
        return 1
    print("Private input/output PNG pair and transform metadata saved locally. Treat as sensitive media.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
