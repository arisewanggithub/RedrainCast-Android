#!/usr/bin/env python3
"""Explicit, debug-only, private ADB collection of receiver pre-decode video."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import sys
import threading
import time

PACKAGE = "dev.redrain.cast.debug"
ROOT = "no_backup/encoded-capture"
MAX_FILE_BYTES = 65 * 1024 * 1024
KEYFRAME_WAIT_SECONDS = 15
RECORDING_GRACE_SECONDS = 5
COLLECTION_MARGIN_SECONDS = 2
PENDING = {"WAITING_KEYFRAME_NO_REQUEST_AVAILABLE"}


class CaptureError(Exception):
    pass


def duration(value):
    try:
        seconds = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("Duration must be whole seconds, 1..30") from error
    if not 1 <= seconds <= 30:
        raise argparse.ArgumentTypeError("Duration must be whole seconds, 1..30")
    return seconds


class Collector:
    root = ROOT
    control_component = "dev.redrain.cast.capture.CaptureControlReceiver"
    extension = ".mp4"
    media_name = "MP4"
    pending = PENDING
    keyframe_wait_seconds = KEYFRAME_WAIT_SECONDS
    recording_grace_seconds = RECORDING_GRACE_SECONDS
    max_file_bytes = None

    def __init__(self, adb, serial):
        if not serial or serial.startswith("-") or any(c.isspace() for c in serial):
            raise CaptureError("Specify one explicit ADB device serial")
        self.adb = [str(adb), "-s", serial]
        self.token = secrets.token_hex(16)

    def run(self, args, data=None):
        try:
            result = subprocess.run(self.adb + args, input=data, capture_output=True,
                                    timeout=12, check=False)
        except (OSError, subprocess.TimeoutExpired) as error:
            raise CaptureError("ADB command failed or timed out") from error
        if result.returncode:
            raise CaptureError("ADB command failed (debug build, authorized ADB and active cast required)")
        return result.stdout

    def command(self, operation, seconds=0):
        device_time = self.run(["shell", "-T", "date +%s"]).strip()
        if not re.fullmatch(rb"[0-9]{10,12}", device_time):
            raise CaptureError("Cannot establish receiver opt-in expiry")
        request = json.dumps({"token": self.token, "issuedMs": int(device_time) * 1000,
                              "operation": operation, "durationMs": seconds * 1000}).encode("ascii")
        # A shell-only broadcast is insufficient: a matching, one-use app-private ticket is required.
        script = (f"umask 077; test -d {self.root} && cat > {self.root}/command.new && "
                  f"mv {self.root}/command.new {self.root}/command.json")
        remote = " ".join(shlex.quote(arg) for arg in ["run-as", PACKAGE, "sh", "-c", script])
        self.run(["shell", "-T", remote], request)
        reply = self.run(["shell", "-T", "am broadcast -n " + PACKAGE +
                         "/" + self.control_component + " --es token " + self.token])
        if not re.search(rb'data="OK"', reply):
            match = re.search(rb'data="([A-Z_]+)"', reply)
            code = match[1].decode("ascii") if match else "CONTROL_NOT_AVAILABLE"
            raise CaptureError("Receiver refused private capture: " + code)

    def state(self):
        payload = self.run(["exec-out", "run-as", PACKAGE, "cat", self.root + "/status.json"])
        if len(payload) > 1024:
            raise CaptureError("Invalid private capture status")
        try:
            status = json.loads(payload)
        except (ValueError, UnicodeError) as error:
            raise CaptureError("Invalid private capture status") from error
        if not isinstance(status, dict) or status.get("token") != self.token:
            raise CaptureError("Capture ownership changed")
        return status.get("state")

    def validate(self, header, total):
        return total >= 12 and header[4:8] == b"ftyp"

    def wait(self):
        time.sleep(0.1)

    def transfer(self, destination):
        destination = Path(destination)
        partial = destination.with_name(destination.name + ".partial")
        if destination.exists():
            raise CaptureError("Output already exists; choose a new private destination")
        process = None
        watchdog = None
        created = False
        try:
            fd = os.open(partial, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            created = True
            with os.fdopen(fd, "wb") as output:
                # exec-out is binary-safe; payload never passes through a console, log or LAN endpoint.
                process = subprocess.Popen(self.adb + ["exec-out", "run-as", PACKAGE, "cat",
                                                       self.root + "/sample-" + self.token + self.extension],
                                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
                watchdog = threading.Timer(20, process.kill)
                watchdog.daemon = True
                watchdog.start()
                total = 0
                header = b""
                while True:
                    chunk = process.stdout.read(64 * 1024)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > (self.max_file_bytes if self.max_file_bytes is not None else MAX_FILE_BYTES):
                        raise CaptureError("Private file byte limit exceeded")
                    if len(header) < 44:
                        header += chunk[:44 - len(header)]
                    output.write(chunk)
                if process.wait(timeout=12) != 0 or not self.validate(header, total):
                    raise CaptureError("Private " + self.media_name + " transfer failed")
            # Atomic, exclusive publication: never expose an incomplete destination or overwrite it.
            os.link(partial, destination)
        except (OSError, subprocess.TimeoutExpired) as error:
            raise CaptureError("Private " + self.media_name + " transfer failed") from error
        finally:
            if watchdog is not None:
                watchdog.cancel()
            if process is not None:
                if process.poll() is None:
                    process.kill()
                    process.wait()
                process.stdout.close()
            if created:
                partial.unlink(missing_ok=True)

    def collect(self, seconds, output):
        started = False
        original_error = None
        try:
            self.command("start", seconds)
            started = True
            deadline = (time.monotonic() + seconds + self.keyframe_wait_seconds +
                        self.recording_grace_seconds + COLLECTION_MARGIN_SECONDS)
            while True:
                state = self.state()
                if state == "COMPLETE":
                    break
                if state not in self.pending:
                    raise CaptureError("Receiver capture failed: " +
                                       (state if isinstance(state, str) and
                                        re.fullmatch("[A-Z_]+", state) else "INVALID_STATUS"))
                if time.monotonic() >= deadline:
                    raise CaptureError("Capture deadline exceeded")
                self.wait()
            self.transfer(output)
        except BaseException as error:
            original_error = error
            raise
        finally:
            # A lost start acknowledgement can still leave an authorized receiver capture running.
            try:
                self.command("delete")
            except CaptureError:
                if started and original_error is None:
                    raise CaptureError("Saved locally, but receiver cleanup failed; its private copy expires "
                                       "within 120 seconds after capture ends (or at next app process start)")


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--adb", default=os.environ.get("ADB") or
                        str(Path(os.environ.get("LOCALAPPDATA", "")) /
                            "Android" / "Sdk" / "platform-tools" / "adb.exe"))
    result.add_argument("--serial", required=True, help="Explicit already-authorized receiver ADB serial")
    result.add_argument("--duration", required=True, type=duration, help="Video duration in seconds (1..30)")
    result.add_argument("--output", required=True, type=Path, help="Private local MP4 path (must not exist)")
    result.add_argument("--allow-private-video", action="store_true", required=True,
                        help="Consent to copy actual screen content to this PC (not diagnostics)")
    return result


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.output.exists() or args.output.with_name(args.output.name + ".partial").exists():
            raise CaptureError("Output or partial file already exists")
        Collector(args.adb, args.serial).collect(args.duration, args.output)
    except (CaptureError, KeyboardInterrupt) as error:
        print(str(error) if isinstance(error, CaptureError) else "Cancelled", file=sys.stderr)
        return 1
    print("Private pre-decode MP4 saved locally. Treat it as sensitive screen content.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
