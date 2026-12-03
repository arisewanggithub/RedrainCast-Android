#!/usr/bin/env python3
"""Explicit debug-only metadata trace control over private ADB; never captures pixels."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import threading

spec = importlib.util.spec_from_file_location(
    "private_video", Path(__file__).with_name("collect-private-video.py"))
private = importlib.util.module_from_spec(spec)
spec.loader.exec_module(private)
CaptureError = private.CaptureError
MAX_BYTES = 84 * 1024 * 1024
ROLLING_CAPACITY = 20_480


class Collector(private.Collector):
    root = "no_backup/geometry-trace"
    control_component = "dev.redrain.cast.capture.GeometryControlReceiver"

    def transfer(self, destination):
        destination = Path(destination)
        partial = destination.with_name(destination.name + ".partial")
        created = False
        process = None
        watchdog = None
        try:
            fd = os.open(partial, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            created = True
            with os.fdopen(fd, "wb") as output:
                process = subprocess.Popen(self.adb + ["exec-out", "run-as", private.PACKAGE, "cat",
                    self.root + "/sample-" + self.token + ".json"],
                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
                watchdog = threading.Timer(60, process.kill)
                watchdog.daemon = True
                watchdog.start()
                count = 0
                while True:
                    chunk = process.stdout.read(64 * 1024)
                    if not chunk:
                        break
                    count += len(chunk)
                    if count > MAX_BYTES:
                        raise CaptureError("Private geometry trace byte limit exceeded")
                    output.write(chunk)
                if process.wait(timeout=12) != 0:
                    raise CaptureError("Private geometry trace transfer failed")
            report = json.loads(partial.read_bytes())
            if not isinstance(report, dict) or report.get("token") != self.token or not isinstance(report.get("events"), list):
                raise CaptureError("Invalid private geometry trace")
            rolling = report.get("mode") == "rolling"
            if rolling and report.get("capacity") != ROLLING_CAPACITY:
                raise CaptureError("Unsupported rolling geometry capacity")
            if len(report["events"]) > (ROLLING_CAPACITY if rolling else 2048):
                raise CaptureError("Private geometry event capacity exceeded")
            if not rolling and count > 4 * 1024 * 1024:
                raise CaptureError("Legacy geometry trace byte limit exceeded")
            os.link(partial, destination)
        except (OSError, ValueError, subprocess.TimeoutExpired) as error:
            raise CaptureError("Private geometry trace transfer failed") from error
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

    def finish(self, output):
        self.command("finish")
        # A failed transfer keeps the bounded private trace available for an explicit retry.
        self.transfer(output)
        try:
            self.command("delete")
        except CaptureError as error:
            raise CaptureError("Saved locally; geometry trace cleanup failed. Retry delete with the same token; "
                               "device copy expires on its bounded retention deadline.") from error


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--adb", default=os.environ.get("ADB") or
                        str(Path(os.environ.get("LOCALAPPDATA", "")) /
                            "Android" / "Sdk" / "platform-tools" / "adb.exe"))
    result.add_argument("--serial", required=True, help="Explicit already-authorized device transport")
    result.add_argument("--action", required=True, choices=["start", "finish", "delete", "capabilities"])
    result.add_argument("--token", help="Token returned by start; required for finish/delete")
    result.add_argument("--rolling", action="store_true", help="Keep latest 20,480 events; start only, requires updated APK")
    result.add_argument("--duration", type=int, help="Safety stop in seconds: bounded 1..60 (default60), rolling 1..900 (default600)")
    result.add_argument("--output", type=Path, help="New private JSON path; finish only")
    result.add_argument("--allow-private-geometry", required=True, action="store_true",
                        help="Consent to collect private geometry, object IDs, PTS and timing; no pixels or readback")
    return result


def main(argv=None):
    args = parser().parse_args(argv)
    duration = args.duration if args.duration is not None else (600 if args.rolling else 60)
    if not 1 <= duration <= (900 if args.rolling else 60):
        parser().error("--duration must be 1..900 for rolling, otherwise 1..60")
    if args.rolling and args.action != "start":
        parser().error("--rolling is only valid for start; finish needs only the token")
    if args.action in ("finish", "delete") and not args.token or args.token is not None and not re.fullmatch("[0-9a-f]{32}", args.token):
        parser().error("finish/delete require a 32-character lowercase hex --token")
    if args.action == "finish" and args.output is None:
        parser().error("finish requires --output")
    try:
        if args.output is not None and (args.output.exists() or args.output.with_name(args.output.name + ".partial").exists()):
            raise CaptureError("Output or partial file already exists")
        collector = Collector(args.adb, args.serial)
        if args.token is not None:
            collector.token = args.token
        if args.action == "start":
            # Print before sending: even a lost acknowledgement must leave the user a cleanup token.
            print("Private geometry trace token: " + collector.token, flush=True)
            if args.rolling:
                collector.command("capabilities")
            collector.command("start-rolling" if args.rolling else "start", duration)
            print("Armed " + ("rolling latest-20,480" if args.rolling else "bounded") +
                  " metadata only; no pixels/readback. Safety stop after " + str(duration) +
                  "s. This command does not wait.")
        elif args.action == "capabilities":
            collector.command("capabilities")
            print("Rolling metadata supported: 20,480 events, maximum900s, default600s. No trace armed.")
        elif args.action == "finish":
            collector.finish(args.output)
            print("Private geometry JSON saved locally; device trace deleted.")
        else:
            collector.command("delete")
    except (CaptureError, KeyboardInterrupt) as error:
        print(str(error) if isinstance(error, CaptureError) else "Cancelled; trace auto-stops/expires", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
