#!/usr/bin/env python3
"""Collect paired sender/receiver diagnostics from one explicitly enabled sender."""
import argparse
import asyncio
import base64
import binascii
from collections import deque
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import secrets
import socket
import sys
import time
import zlib

MAX_LINE = 16384
MAX_JSON_DEPTH = 11
MAX_INT64 = (1 << 63) - 1
LIVE_FILE_LIMIT = 64 * 1024 * 1024
LIVE_FINAL_RESERVE = 16 * 1024
FETCH_WINDOW_SECONDS = 1.01
MAX_FROZEN_RECORDS = 2 * 4096 + 1024 + 64
MAX_FROZEN_BYTES = 2 * 2 * 1024 * 1024 + 1024 * 2048 + 64 * 12000 + MAX_FROZEN_RECORDS * 512
ENDPOINT_QUERY_PORT = 27184
ENDPOINT_QUERY_SIZE = 256
ENDPOINT_QUERY_PROTOCOL = "redraincast-diagnostics"
FLAGS = {
    "sender": ["session", "recovery", "audio.capture", "audio.transport",
               "audio.queue", "video.progress", "transport.health"],
    "receiver": ["session", "recovery", "audio.transport", "audio.queue",
                 "audio.output", "audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner", "video.progress", "video.timing", "transport.health", "tail.details"],
}


class DiagnosticError(Exception):
    def __init__(self, message, code=None):
        super().__init__(message)
        self.code = code


def exact_long(value):
    if not isinstance(value, str) or not re.fullmatch(r"0|[1-9][0-9]{0,18}", value):
        raise DiagnosticError("Invalid diagnostic int64")
    number = int(value)
    if number > MAX_INT64:
        raise DiagnosticError("Diagnostic int64 overflow")
    return number


def exact_signed_long(value):
    if not isinstance(value, str) or not re.fullmatch(r"0|-?[1-9][0-9]{0,18}", value):
        raise DiagnosticError("Invalid signed diagnostic int64")
    number = int(value)
    if not -(1 << 63) <= number <= MAX_INT64:
        raise DiagnosticError("Signed diagnostic int64 overflow")
    return number


def endpoint(value):
    match = re.fullmatch(r"\[([^\]]+)\]:([0-9]+)", value) if value.startswith("[") else \
        re.fullmatch(r"([^:\s]+):([0-9]+)", value)
    if not match or not 1 <= int(match[2]) <= 65535:
        raise argparse.ArgumentTypeError("Use host:port or [IPv6]:port")
    return match[1], int(match[2])


def parse_flags(value):
    flags = value.split(",")
    if not flags or len(set(flags)) != len(flags) or any(
            flag not in set(FLAGS["sender"] + FLAGS["receiver"]) for flag in flags):
        raise argparse.ArgumentTypeError("Use unique comma-separated diagnostic flag names")
    return flags


def select_flags(role, requested, supported):
    if not isinstance(supported, list) or any(not isinstance(flag, str) for flag in supported):
        raise DiagnosticError("Missing role capabilities")
    selected = [flag for flag in FLAGS[role] if flag in supported] if requested is None else requested
    if requested is None and "tail.details" in selected:
        selected.remove("tail.details")
    if requested is None and "audio.timing" in selected:
        selected.remove("audio.timing")
    if requested is None and "audio.timing.work" in selected:
        selected.remove("audio.timing.work")
    if requested is None and "audio.timing.detail" in selected:
        selected.remove("audio.timing.detail")
    if requested is None and "audio.timing.owner" in selected:
        selected.remove("audio.timing.owner")
    if requested is None and "video.timing" in selected and "video.progress" not in selected:
        selected.remove("video.timing")
    if not selected or any(flag not in supported for flag in selected):
        raise DiagnosticError("Unsupported requested flags")
    if "video.timing" in selected and "video.progress" not in selected:
        raise DiagnosticError("video.timing requires video.progress")
    if "audio.timing.work" in selected and "audio.timing" not in selected:
        raise DiagnosticError("audio.timing.work requires audio.timing")
    if "audio.timing.detail" in selected and "audio.timing.work" not in selected:
        raise DiagnosticError("audio.timing.detail requires audio.timing.work")
    if "audio.timing.owner" in selected and "audio.timing.detail" not in selected:
        raise DiagnosticError("audio.timing.owner requires audio.timing.detail")
    return selected


def strict_json(data, max_depth=MAX_JSON_DEPTH):
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise DiagnosticError("Duplicate diagnostic JSON key")
            result[key] = value
        return result

    def invalid_constant(_):
        raise DiagnosticError("Nonfinite diagnostic number")

    try:
        value = json.loads(data.decode("utf-8"), object_pairs_hook=pairs, parse_constant=invalid_constant)
    except (UnicodeError, ValueError, RecursionError) as error:
        raise DiagnosticError("Malformed diagnostic JSON") from error
    if not isinstance(value, dict):
        raise DiagnosticError("Diagnostic JSON root is not an object")
    check_depth(value, max_depth)
    return value


def check_depth(value, max_depth):
    def check(item, depth):
        if depth > max_depth:
            raise DiagnosticError("Diagnostic nesting exceeds limit")
        if isinstance(item, dict):
            for child in item.values():
                check(child, depth + 1)
        elif isinstance(item, list):
            for child in item:
                check(child, depth + 1)
        elif isinstance(item, float) and not math.isfinite(item):
            raise DiagnosticError("Nonfinite diagnostic number")
    check(value, 0)


def validate_sequence_loss(value):
    if not isinstance(value, dict) or type(value.get("exactRange")) is not bool:
        raise DiagnosticError("Malformed sequence loss")
    count = exact_long(value.get("count"))
    first, last = value.get("firstSeq"), value.get("lastSeq")
    if not count:
        if first is not None or last is not None or value["exactRange"]:
            raise DiagnosticError("Empty loss has a sequence range")
        return count
    first, last = exact_long(first), exact_long(last)
    if first > last or (value["exactRange"] and last - first + 1 != count):
        raise DiagnosticError("Invalid loss sequence range")
    return count


def validate_source_loss(loss, source=None):
    if isinstance(loss, list):
        if len(loss) != 7 or loss[0] != "compact1" or not isinstance(loss[5], list) or len(loss[5]) != 5 or \
                not isinstance(loss[6], list) or len(loss[6]) != 3:
            raise DiagnosticError("Invalid source loss encoding")
        admission = {"total": loss[4]}
        retention = {}
        for reason, values in zip(("routine_capacity", "critical_capacity", "closed_capture",
                                   "expired", "oversized_record"), loss[5]):
            if not isinstance(values, list) or len(values) != 3:
                raise DiagnosticError("Malformed compact admission loss")
            admission[reason] = dict(zip(("count", "firstMonoNs", "lastMonoNs"), values))
        for reason, values in zip(("routine", "critical", "oversized"), loss[6]):
            if not isinstance(values, list) or len(values) != 4:
                raise DiagnosticError("Malformed compact retention loss")
            retention[reason] = dict(zip(("count", "firstSeq", "lastSeq", "exactRange"), values))
        loss = dict(schema="loss_watermarks", publishedSeq=loss[1], oldestRetainedSeq=loss[2],
                    latestRetainedSeq=loss[3], admission=admission, retention=retention)
    if not isinstance(loss, dict) or loss.get("schema") != "loss_watermarks" or "encoding" in loss:
        raise DiagnosticError("Malformed source loss")
    published = exact_long(loss.get("publishedSeq"))
    oldest = exact_long(loss.get("oldestRetainedSeq"))
    latest = exact_long(loss.get("latestRetainedSeq"))
    if latest > published or (oldest and oldest > latest):
        raise DiagnosticError("Invalid source loss watermarks")
    if source is not None and (published != exact_long(source["latestSeq"]) or
                               oldest != exact_long(source["oldestSeq"])):
        raise DiagnosticError("Loss watermarks disagree with source page")
    admission = loss.get("admission")
    retention = loss.get("retention")
    if not isinstance(admission, dict) or "total" not in admission or not isinstance(retention, dict):
        raise DiagnosticError("Missing source loss details")
    total = 0
    for reason in ("routine_capacity", "critical_capacity", "closed_capture", "expired", "oversized_record"):
        detail = admission.get(reason)
        if not isinstance(detail, dict) or not {"count", "firstMonoNs", "lastMonoNs"} <= detail.keys():
            raise DiagnosticError("Missing admission loss reason")
        raw_count = detail.get("count")
        count = None if raw_count is None else exact_long(raw_count)
        first, last = detail.get("firstMonoNs"), detail.get("lastMonoNs")
        if (first is None) != (last is None):
            raise DiagnosticError("Incomplete admission loss range")
        if first is not None:
            if exact_long(first) > exact_long(last):
                raise DiagnosticError("Invalid admission loss range")
        if count == 0 and first is not None:
            raise DiagnosticError("Empty admission loss has a time range")
        if total is not None:
            total = None if count is None or total + count > 9223372036854775807 else total + count
    raw_total = admission.get("total")
    if total != (None if raw_total is None else exact_long(raw_total)):
        raise DiagnosticError("Admission loss totals disagree")
    evicted = sum(validate_sequence_loss(retention.get(reason)) for reason in ("routine", "critical"))
    validate_sequence_loss(retention.get("oversized"))
    if source is not None and "droppedBeforeRetention" not in source:
        raise DiagnosticError("Missing admission loss total")
    dropped = None if source is None or source.get("droppedBeforeRetention") is None else \
        exact_long(source.get("droppedBeforeRetention"))
    if source is not None and (total != dropped or
                               evicted != exact_long(source.get("evictedAfterRetention"))):
        raise DiagnosticError("Loss accounting disagrees with source page")


def validate_receiver_role_state(role):
    if role is not None and (not isinstance(role, dict) or
                             role.get("state") not in ("unavailable", "active", "finishing", "finished")):
        raise DiagnosticError("Invalid receiver role state")


def validate_tail_details(details, truncated):
    if not isinstance(details, dict) or set(details) != {
            "cause", "stage", "unsentFirstSeq", "unsentLastSeq", "observedUnsentCount"}:
        raise DiagnosticError("Invalid terminal tail details")
    cause, stage = details["cause"], details["stage"]
    if truncated:
        if cause not in ("deadline", "budget", "source_pending") or \
                stage != ("source" if cause == "source_pending" else "delivery"):
            raise DiagnosticError("Invalid terminal tail cause")
    elif cause is not None or stage is not None:
        raise DiagnosticError("Unexpected terminal tail cause")
    first, last = details["unsentFirstSeq"], details["unsentLastSeq"]
    count = exact_long(details["observedUnsentCount"])
    if (first is None) != (last is None) or (first is not None and
            (exact_long(first) == 0 or exact_long(first) > exact_long(last))) or \
            (count and first is None) or (not truncated and (first is not None or count)):
        raise DiagnosticError("Invalid terminal tail range")


def validate_audio_timing(value, session):
    fields = {"marker", "retainedBytes", "oldestEventNs", "latestEventNs", "windowStartNs",
              "windowEndNs", "evictedCount", "firstEvictedSeq", "lastEvictedSeq", "tailUnknown"}
    if not isinstance(value, dict) or set(value) != fields or type(value["retainedBytes"]) is not int or \
            not 0 <= value["retainedBytes"] <= 768 * 1024 or value["tailUnknown"] is not True:
        raise DiagnosticError("Invalid audio timing retention")
    marker = value["marker"]
    if marker is not None:
        if not isinstance(marker, dict) or set(marker) != {"monoNs", "session", "generation", "reason"} or \
                marker["session"] != session or type(marker["generation"]) is not int or \
                not 1 <= marker["generation"] <= 2147483647 or \
                type(marker["reason"]) is not int or marker["reason"] not in range(5):
            raise DiagnosticError("Invalid audio pressure marker")
        ns = exact_long(marker["monoNs"])
        if exact_long(value["windowStartNs"]) != max(0, ns - 5_000_000_000) or \
                exact_long(value["windowEndNs"]) != min(MAX_INT64, ns + 10_000_000_000):
            raise DiagnosticError("Invalid audio timing window")
    elif value["windowStartNs"] is not None or value["windowEndNs"] is not None:
        raise DiagnosticError("Window without audio pressure marker")
    oldest, latest = value["oldestEventNs"], value["latestEventNs"]
    if (oldest is None) != (latest is None) or oldest is not None and exact_long(oldest) > exact_long(latest):
        raise DiagnosticError("Invalid audio timing bounds")
    count = exact_long(value["evictedCount"])
    first, last = value["firstEvictedSeq"], value["lastEvictedSeq"]
    if (count == 0 and (first is not None or last is not None)) or \
            (count > 0 and (first is None or last is None or exact_long(first) == 0 or
                            exact_long(first) > exact_long(last))):
        raise DiagnosticError("Invalid audio timing eviction bounds")


def validate_audio_batch(data, work_selected=False, detail_selected=False, owner_selected=False):
    if set(data) != {"schema", "events", "attempted", "dropped", "droppedBeforeSequence", "batchDropped"} or \
            data["schema"] not in ("audio_timing_v1", "audio_timing_v2", "audio_timing_v3", "audio_timing_v4"):
        raise DiagnosticError("Invalid audio timing batch")
    if data["schema"] != "audio_timing_v1" and not work_selected:
        raise DiagnosticError("Unsolicited audio timing work")
    if data["schema"] in ("audio_timing_v3", "audio_timing_v4") and not detail_selected:
        raise DiagnosticError("Unsolicited audio timing detail")
    if data["schema"] == "audio_timing_v4" and not owner_selected:
        raise DiagnosticError("Unsolicited audio timing owner")
    attempted = exact_long(data["attempted"])
    if exact_long(data["dropped"]) > attempted or exact_long(data["batchDropped"]) > attempted:
        raise DiagnosticError("Invalid audio timing loss")
    exact_long(data["droppedBeforeSequence"])
    if not isinstance(data["events"], list) or not 1 <= len(data["events"]) <= 8:
        raise DiagnosticError("Invalid audio timing events")
    seen = set()
    for event in data["events"]:
        if not isinstance(event, list) or len(event) != 7:
            raise DiagnosticError("Invalid audio timing event")
        sequence = exact_long(event[0])
        exact_long(event[1])
        if sequence == 0 or sequence > attempted or sequence in seen or \
                type(event[2]) is not int or not 1 <= event[2] <= 2147483647 or \
                type(event[4]) is not int or not 1 <= event[4] <= (31 if data["schema"] == "audio_timing_v4" else 29 if data["schema"] == "audio_timing_v3" else 24 if data["schema"] == "audio_timing_v2" else 21):
            raise DiagnosticError("Invalid audio timing event values")
        seen.add(sequence)
        exact_long(event[3])
        exact_signed_long(event[5])
        exact_signed_long(event[6])
        if 22 <= event[4] <= 24 and (not 1 <= int(event[5]) <= (14 if data["schema"] in ("audio_timing_v3", "audio_timing_v4") else 12) or int(event[6]) < -1):
            raise DiagnosticError("Invalid audio timing work boundary")
        if 30 <= event[4] <= 31 and (int(event[5]) <= 0 or int(event[6]) <= 0):
            raise DiagnosticError("Invalid audio timing owner boundary")


def validate_page(page, pair_id, cursors, identity=None, flags=None):
    if not isinstance(page, dict) or page.get("pairId") != pair_id:
        raise DiagnosticError("FETCH pair identity mismatch")
    if page.get("state") not in ("armed", "binding", "covered", "draining", "frozen"):
        raise DiagnosticError("Invalid pair state")
    validate_receiver_role_state(page.get("receiverRole"))
    if "setupFailureAvailable" in page and type(page["setupFailureAvailable"]) is not bool:
        raise DiagnosticError("Invalid setup failure summary")
    if page.get("setupFailureAvailable") and \
            (page["state"] != "frozen" or page.get("endReason") != "setup_failed"):
        raise DiagnosticError("Setup failure summary has invalid state")
    exact_long(page.get("armGeneration"))
    if identity is not None:
        for key in ("armGeneration", "senderCaptureId", "senderClockId",
                    "session", "receiverCaptureId", "receiverClockId"):
            value = page.get(key)
            if identity.get(key) is not None and value != identity[key]:
                raise DiagnosticError("FETCH pair identity changed")
            if value is not None:
                identity[key] = value
    session = page.get("session")
    if session is not None:
        exact_long(session)
    records = page.get("records")
    if not isinstance(records, list) or len(records) > 32:
        raise DiagnosticError("Malformed FETCH records")
    previous = dict(cursors)
    for role in FLAGS:
        capture = page.get(role + "CaptureId")
        clock = page.get(role + "ClockId")
        source = page.get(role)
        if role == "receiver" and capture is None and clock is None and source is None:
            continue
        if not isinstance(capture, str) or not capture or not isinstance(clock, str) or not clock:
            raise DiagnosticError("Missing source identity")
        if not isinstance(source, dict) or type(source.get("hasMore")) is not bool:
            raise DiagnosticError("Malformed source cursor")
        for key in ("oldestSeq", "latestSeq", "nextAfterSeq"):
            exact_long(source.get(key))
        if type(source.get("pendingRecords")) is not int or not 0 <= source["pendingRecords"] <= 1024:
            raise DiagnosticError("Malformed source staging count")
        if role == "sender":
            validate_source_loss(source.get("lossWatermarks"), source)
        else:
            for name in ("intakeLoss", "forcedLoss", "retentionLoss"):
                validate_sequence_loss(source.get(name))
            if source.get("sourceLoss") is not None:
                validate_source_loss(source["sourceLoss"])
            if type(source.get("endConfirmed")) is not bool:
                raise DiagnosticError("Malformed receiver terminal state")
            terminal = source.get("terminal")
            if isinstance(terminal, dict) and "tailDetails" in terminal:
                validate_tail_details(terminal["tailDetails"], terminal.get("tailTruncated"))
            selected = "audio.timing" in (flags.get(role, []) if flags is not None else page.get(role + "Flags", []))
            if selected:
                validate_audio_timing(source.get("audioTiming"), session)
            elif "audioTiming" in source:
                raise DiagnosticError("Unsolicited audio timing retention")
    for item in records:
        if not isinstance(item, dict) or set(item) != {"role", "session", "captureId", "clockId", "record"}:
            raise DiagnosticError("Malformed FETCH envelope")
        role = item.get("role")
        if role not in FLAGS or item["captureId"] != page.get(role + "CaptureId") or \
                item["clockId"] != page.get(role + "ClockId"):
            raise DiagnosticError("FETCH source identity mismatch")
        record = item["record"]
        if not isinstance(record, dict):
            raise DiagnosticError("Malformed source record")
        check_depth(record, 7)
        required = {"captureId", "seq", "monoNs", "kind", "data"}
        allowed = required | {"role", "session", "track", "generation"}
        if not required <= set(record) or not set(record) <= allowed or record["captureId"] != item["captureId"]:
            raise DiagnosticError("Malformed source record fields")
        if not isinstance(record["kind"], str) or not record["kind"] or not isinstance(record["data"], dict):
            raise DiagnosticError("Malformed source event")
        encoded = json.dumps(record, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        metrics = record["data"].get("metrics")
        role_flags = flags.get(role, []) if flags is not None else page.get(role + "Flags", [])
        timing = (record["kind"] == "VIDEO_PROGRESS" and isinstance(metrics, dict) and
                  metrics.get("schema") == "video_frame_timing" and
                  "video.timing" in role_flags)
        if len(encoded) > (12000 if timing else 2048):
            raise DiagnosticError("Oversized source record")
        sequence = exact_long(record["seq"])
        exact_long(record["monoNs"])
        if sequence <= previous[role] or sequence > exact_long(page[role]["latestSeq"]):
            raise DiagnosticError("Source sequence did not advance")
        bound = "role" in record
        if bound != ("session" in record) or (bound and
                (record["role"] != role or record["session"] != session or item["session"] != session)) or \
                (not bound and item["session"] is not None) or (record["kind"] == "SESSION_BOUND" and not bound):
            raise DiagnosticError("Source session mismatch")
        if bound:
            exact_long(record["session"])
        if ("track" in record) != ("generation" in record) or (
                "track" in record and (type(record["track"]) is not int or type(record["generation"]) is not int)):
            raise DiagnosticError("Malformed source track")
        data = record["data"]
        if record["kind"] == "AUDIO_TIMING":
            if role != "receiver" or "audio.timing" not in role_flags or not bound:
                raise DiagnosticError("Unsolicited audio timing batch")
            validate_audio_batch(data, work_selected="audio.timing.work" in role_flags,
                                 detail_selected="audio.timing.detail" in role_flags,
                                 owner_selected="audio.timing.owner" in role_flags)
        if record["kind"] == "CAPTURE_ENDED":
            summary = data.get("audioTiming")
            selected = role == "receiver" and "audio.timing" in role_flags
            if (summary is not None) != selected:
                raise DiagnosticError("Invalid audio timing terminal selection")
            if selected:
                fields = {"attempted", "dropped", "droppedBeforeSequence", "batchDropped",
                          "producersAtClose", "pendingProducers"}
                if not isinstance(summary, dict) or set(summary) != fields:
                    raise DiagnosticError("Invalid audio timing terminal")
                attempted = exact_long(summary["attempted"])
                if exact_long(summary["dropped"]) > attempted or exact_long(summary["batchDropped"]) > attempted:
                    raise DiagnosticError("Invalid audio timing terminal loss")
                for key in ("droppedBeforeSequence", "producersAtClose", "pendingProducers"):
                    exact_long(summary[key])
        if "operationId" in data:
            exact_long(data["operationId"])
        if "inFlight" in data:
            if not isinstance(data["inFlight"], list):
                raise DiagnosticError("Malformed in-flight operations")
            for operation in data["inFlight"]:
                if not isinstance(operation, dict):
                    raise DiagnosticError("Malformed in-flight operation")
                exact_long(operation.get("operationId"))
        if metrics is not None:
            if not isinstance(metrics, dict):
                raise DiagnosticError("Malformed metrics")
            if metrics.get("slowExampleOperationId") is not None:
                exact_long(metrics["slowExampleOperationId"])
        previous[role] = sequence
    for role in FLAGS:
        source = page.get(role)
        if source is not None and exact_long(source["nextAfterSeq"]) != previous[role]:
            raise DiagnosticError("Source cursor does not match records")
    if not records and any(page.get(role) and page[role]["hasMore"] for role in FLAGS):
        raise DiagnosticError("FETCH claims backlog without progress")
    return records, previous


class Client:
    def __init__(self, reader, writer):
        self.reader, self.writer, self.serial = reader, writer, 0
        self.last_bytes = 0

    @classmethod
    async def connect_lan(cls, address, *, required_capability="pairedNextCast"):
        feature = {"pairedNextCast": "paired diagnostics", "liveTelemetry": "live telemetry",
                   "liveRecordProxy": "live record proxy",
                   "liveIsolationInspection": "passive isolation inspection"}[required_capability]
        reader, writer = await asyncio.wait_for(asyncio.open_connection(*address, limit=MAX_LINE + 2), 8)
        client = cls(reader, writer)
        try:
            hello = await client.request("HELLO")
            capability = required_capability
            if capability not in hello:
                raise DiagnosticError("Sender lacks " + feature)
            version = hello[capability]
            if type(version) is not int or version <= 0:
                raise DiagnosticError("Malformed " + capability + " capability")
            if version != 1:
                raise DiagnosticError("Sender lacks " + feature)
            if not isinstance(hello.get("clockId"), str):
                raise DiagnosticError("Invalid diagnostic clock identity")
            return client, hello
        except BaseException:
            writer.close()
            raise

    async def request(self, operation, arguments=None):
        self.serial += 1
        request_id = "r" + str(self.serial)
        data = json.dumps({"v": 2, "id": request_id, "op": operation,
                           "args": arguments or {}}, separators=(",", ":")).encode("utf-8")
        if len(data) > MAX_LINE:
            raise DiagnosticError("Command exceeds frame limit")
        check_depth(json.loads(data), 8)

        async def exchange():
            self.writer.write(data + b"\n")
            await self.writer.drain()
            try:
                line = await self.reader.readline()
            except (ValueError, asyncio.LimitOverrunError) as error:
                raise DiagnosticError("Peer exceeded diagnostic frame limit") from error
            if not line or not line.endswith(b"\n") or len(line) - 1 > MAX_LINE:
                raise DiagnosticError("Invalid diagnostic frame length")
            if operation == "LIVE_ISOLATION_INSPECT" and len(line) - 1 > 8192:
                raise DiagnosticError("Isolation inspection envelope exceeds 8192 UTF-8 bytes")
            self.last_bytes = len(line)
            reply = strict_json(line[:-1])
            if type(reply.get("v")) is not int or reply["v"] != 2 or \
                    reply.get("id") != request_id or reply.get("op") != operation:
                raise DiagnosticError("Diagnostic response identity mismatch")
            if type(reply.get("ok")) is not bool:
                raise DiagnosticError("Malformed diagnostic response status")
            if not reply["ok"]:
                error = reply.get("error")
                code = error.get("code") if isinstance(error, dict) else None
                if not isinstance(code, str) or not re.fullmatch(r"[A-Z_]{1,64}", code):
                    raise DiagnosticError("Malformed diagnostic error")
                raise DiagnosticError(operation + " rejected: " + code, code=code)
            if "error" in reply or not isinstance(reply.get("result"), dict):
                raise DiagnosticError("Malformed diagnostic success")
            return reply["result"]
        return await asyncio.wait_for(exchange(), 10)

    def close(self):
        self.writer.close()


class FetchBudget:
    def __init__(self):
        self.deliveries = deque()

    async def reserve(self, deadline):
        loop = asyncio.get_running_loop()
        while True:
            now = loop.time()
            while self.deliveries and now - self.deliveries[0][0] >= FETCH_WINDOW_SECONDS:
                self.deliveries.popleft()
            if now >= deadline:
                return False
            if (sum(item[1] for item in self.deliveries) + 32 <= 256 and
                    sum(item[2] for item in self.deliveries) + MAX_LINE + 1 <= 131072):
                return True
            wait = self.deliveries[0][0] + FETCH_WINDOW_SECONDS - now
            await asyncio.sleep(min(max(wait, 0.001), deadline - now))

    def commit(self, records, size):
        self.deliveries.append((asyncio.get_running_loop().time(), records, size))


async def fetch_page(client, arguments, budget, deadline):
    for attempt in range(2):
        if not await budget.reserve(deadline):
            return None
        try:
            page = await client.request("FETCH", arguments)
            budget.commit(len(page.get("records", [])), client.last_bytes)
            return page
        except DiagnosticError as error:
            if str(error) != "FETCH rejected: RATE_LIMITED" or attempt:
                raise
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                return None
            await asyncio.sleep(min(FETCH_WINDOW_SECONDS, remaining))


def emit(output, kind, value):
    output.write(json.dumps({"type": kind, "value": value}, separators=(",", ":")) + "\n")
    output.flush()


class LiveFileLimit(DiagnosticError):
    pass


class LiveFile:
    """Count encoded bytes, reserving part of the limit for final metadata."""

    def __init__(self, path, limit=LIVE_FILE_LIMIT, reserve=LIVE_FINAL_RESERVE):
        if not 0 < reserve < limit:
            raise ValueError("Invalid live file reserve")
        flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOINHERIT", 0)
        fd = os.open(path, flags, 0o600)
        try:
            self.file = os.fdopen(fd, "wb", buffering=0)
        except BaseException:
            os.close(fd)
            raise
        self.limit, self.reserve, self.size = limit, reserve, 0
        self.finalized = False
        self.failure = None

    def _write(self, data, ceiling):
        if self.failure is not None:
            raise self.failure
        if len(data) > ceiling - self.size:
            raise LiveFileLimit("Live evidence file limit reached")
        remaining = memoryview(data)
        try:
            while remaining:
                written = self.file.write(remaining)
                if written is None or written <= 0 or written > len(remaining):
                    raise OSError("Short diagnostic file write")
                self.size += written
                remaining = remaining[written:]
        except OSError as error:
            self.failure = error
            raise

    def write(self, text):
        if self.failure is not None:
            raise self.failure
        if self.finalized:
            raise DiagnosticError("Live evidence file already finalized")
        self._write(text.encode("utf-8"), self.limit - self.reserve)

    def flush(self):
        if self.failure is not None:
            raise self.failure
        try:
            self.file.flush()
        except OSError as error:
            self.failure = error
            raise

    def final(self, value):
        if self.failure is not None:
            raise self.failure
        if self.finalized:
            raise DiagnosticError("Live evidence file already finalized")
        self.finalized = True
        data = (json.dumps({"type": "live_final", "value": value}, separators=(",", ":")) + "\n").encode("utf-8")
        if len(data) > self.reserve:
            raise DiagnosticError("Live final metadata exceeds reserve")
        self._write(data, self.limit)
        self.flush()

    def close(self):
        self.file.close()


class SequenceCompleteness:
    """Track gaps in delivered source tickets, not source retention evictions."""

    def __init__(self):
        self.last = {role: 0 for role in FLAGS}
        self.missing = {role: 0 for role in FLAGS}
        self.ranges = {role: [] for role in FLAGS}
        self.omitted_ranges = {role: 0 for role in FLAGS}

    def gap(self, role, first, last):
        if first > last:
            return
        self.missing[role] += last - first + 1
        if len(self.ranges[role]) < 32:
            self.ranges[role].append([str(first), str(last)])
        else:
            self.omitted_ranges[role] += 1

    def observe(self, records):
        for item in records:
            role = item["role"]
            seq = exact_long(item["record"]["seq"])
            self.gap(role, self.last[role] + 1, seq - 1)
            self.last[role] = seq

    def finish(self, page):
        result = {}
        for role in FLAGS:
            source = page.get(role)
            if source is None:
                result[role] = None
                continue
            latest = exact_long(source["latestSeq"])
            if role == "receiver" and source.get("sourceLoss") is not None:
                loss = source["sourceLoss"]
                published = loss[1] if isinstance(loss, list) else loss["publishedSeq"]
                latest = max(latest, exact_long(published))
            self.gap(role, self.last[role] + 1, latest)
            self.last[role] = max(self.last[role], latest)
            result[role] = dict(sequenceComplete=self.missing[role] == 0,
                                missingCount=str(self.missing[role]),
                                missingRanges=self.ranges[role],
                                omittedRanges=self.omitted_ranges[role])
        return result


async def drain_frozen(client, pair_id, cursors, budget, deadline, output, identity=None, first_page=None,
                       flags=None, completeness=None):
    count = 0
    size = 0
    page = first_page
    while True:
        if page is None:
            page = await fetch_page(client, {"pairId": pair_id, "afterSenderSeq": str(cursors["sender"]),
                "afterReceiverSeq": str(cursors["receiver"]), "limit": 32}, budget, deadline)
        if page is None or asyncio.get_running_loop().time() >= deadline:
            raise DiagnosticError("Frozen capture drain exceeded its deadline")
        if page.get("state") != "frozen":
            raise DiagnosticError("Frozen pair changed state")
        records, cursors = validate_page(page, pair_id, cursors, identity, flags)
        if completeness is not None:
            completeness.observe(records)
        count += len(records)
        size += sum(len(json.dumps(item, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
                    for item in records)
        if count > MAX_FROZEN_RECORDS or size > MAX_FROZEN_BYTES:
            raise DiagnosticError("Frozen capture exceeds bounded retention")
        for record in records:
            emit(output, "event", record)
        emit(output, "retention", {key: value for key, value in page.items() if key != "records"})
        pending = any(source and (source["hasMore"] or source["pendingRecords"])
                      for source in (page.get("sender"), page.get("receiver")))
        if not pending:
            return page, cursors
        if not any(source and source["hasMore"] for source in (page.get("sender"), page.get("receiver"))):
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                raise DiagnosticError("Frozen capture drain exceeded its deadline")
            await asyncio.sleep(min(0.25, remaining))
        page = None


async def record_clock(client, output, role, pair_id=None):
    sent = time.perf_counter_ns()
    args = {"role": role, "clientSendNs": str(sent)}
    if role == "receiver":
        args["pairId"] = pair_id
    sample = await client.request("CLOCK", args)
    received = time.perf_counter_ns()
    if sample.get("clientSendNs") != str(sent):
        raise DiagnosticError("CLOCK echo mismatch")
    device_received, device_sent = exact_long(sample.get("receiveNs")), exact_long(sample.get("sendNs"))
    lower, upper = device_sent - received, device_received - sent
    if device_sent < device_received or upper < lower:
        raise DiagnosticError("CLOCK interval is inconsistent")
    sample.update(role=role, clientReceiveNs=str(received), offsetLowerNs=str(lower),
                  offsetUpperNs=str(upper), uncertaintyNs=str(upper - lower))
    emit(output, "clock_sample", sample)


async def record_status(client, output, pair_id, identity, deadline, budget):
    if not await budget.reserve(deadline):
        raise DiagnosticError("Status retrieval exceeded its deadline")
    for attempt in range(2):
        remaining = deadline - asyncio.get_running_loop().time()
        if remaining <= 0:
            raise DiagnosticError("Status retrieval exceeded its deadline")
        try:
            status = await asyncio.wait_for(client.request("STATUS", {"pairId": pair_id}), remaining)
            budget.commit(0, client.last_bytes)
            break
        except asyncio.TimeoutError as error:
            raise DiagnosticError("Status retrieval exceeded its deadline") from error
        except DiagnosticError as error:
            if str(error) != "STATUS rejected: RATE_LIMITED" or attempt:
                raise
            await asyncio.sleep(min(FETCH_WINDOW_SECONDS, max(0, deadline - asyncio.get_running_loop().time())))
    if not isinstance(status, dict) or status.get("pairId") != pair_id or \
            status.get("state") not in ("armed", "binding", "covered", "draining", "frozen"):
        raise DiagnosticError("Invalid pair status")
    failure = status.get("setupFailure")
    if failure is not None:
        if not isinstance(failure, dict) or set(failure) != {"code", "provenance", "reason"} or \
                failure["code"] not in ("VERSION", "BUSY", "UNSUPPORTED_CONFIG", "PROTOCOL",
                    "CAPTURE_FAILED", "AUDIO_FAILED", "DECODER_FAILED", "TIMEOUT", "CONGESTION", "INTERNAL") or \
                (failure["provenance"], failure["reason"]) not in (
                    ("receiver_control", "receiver_reported"), ("sender_local", "timeout"),
                    ("sender_local", "eof"), ("sender_local", "connect"), ("sender_local", "setup")) or \
                status.get("state") != "frozen" or status.get("endReason") != "setup_failed":
            raise DiagnosticError("Invalid setup failure")
    for key in ("armGeneration", "senderCaptureId", "senderClockId",
                "session", "receiverCaptureId", "receiverClockId"):
        value = status.get(key)
        if identity.get(key) is not None and value != identity[key]:
            raise DiagnosticError("STATUS pair identity changed")
        if value is not None:
            identity[key] = value
    bootstrap = status.get("bootstrap")
    if bootstrap is not None:
        stages = ("socket_accepted", "hello_received", "hello_validated", "hello_reply_queued",
                  "request_received", "owner_admitted", "capture_started", "lane_admitted")
        if not isinstance(bootstrap, dict) or set(bootstrap) != {
                "session", "pairId", "captureId", "clockId", "complete", "loss", "stages"} or \
                bootstrap.get("pairId") != pair_id or bootstrap.get("session") != identity.get("session") or \
                bootstrap.get("captureId") != identity.get("receiverCaptureId") or \
                bootstrap.get("clockId") != identity.get("receiverClockId") or \
                bootstrap.get("complete") is not True or bootstrap.get("loss") is not False or \
                not isinstance(bootstrap.get("stages"), list) or len(bootstrap["stages"]) != len(stages):
            raise DiagnosticError("Invalid receiver bootstrap")
        previous = -1
        for expected, stage in zip(stages, bootstrap["stages"]):
            if not isinstance(stage, dict) or set(stage) != {"stage", "monoNs"} or stage["stage"] != expected:
                raise DiagnosticError("Invalid receiver bootstrap stage")
            timestamp = exact_long(stage["monoNs"])
            if timestamp < previous:
                raise DiagnosticError("Invalid receiver bootstrap stage order")
            previous = timestamp
    receiver_role = status.get("receiverRole")
    validate_receiver_role_state(receiver_role)
    if receiver_role is not None:
        outcome = receiver_role.get("outcome")
        if outcome is not None:
            if not isinstance(outcome, dict) or bootstrap is None or receiver_role.get("state") != "finished":
                raise DiagnosticError("Invalid receiver outcome")
            capture_end = outcome.get("captureEnd")
            if not isinstance(capture_end, dict) or set(capture_end) != {"atNs", "reason", "complete", "truncated"}:
                raise DiagnosticError("Invalid receiver outcome")
            if outcome.get("confirmed") is False:
                if set(outcome) != {"confirmed", "reason", "endedNs", "mediaRetirement", "ownershipCleanup",
                                   "tailTruncated", "captureEnd"} or outcome["confirmed"] is not False or \
                        outcome["reason"] is not None or outcome["endedNs"] is not None or \
                        outcome["mediaRetirement"] != "unknown" or outcome["ownershipCleanup"] != "unknown" or \
                        outcome["tailTruncated"] is not True or capture_end["atNs"] is not None or \
                        capture_end["reason"] is not None or capture_end["complete"] is not False or \
                        capture_end["truncated"] is not True:
                    raise DiagnosticError("Invalid unconfirmed receiver outcome")
            else:
                confirmed_fields = {"reason", "endedNs", "mediaRetirement", "ownershipCleanup",
                                    "tailTruncated", "captureEnd"}
                if set(outcome) not in (confirmed_fields, confirmed_fields | {"confirmed"},
                                        confirmed_fields | {"tailDetails"},
                                        confirmed_fields | {"confirmed", "tailDetails"}) or \
                        outcome.get("confirmed", True) is not True or \
                        outcome["reason"] not in ("receiver_retired_stop", "receiver_retired_fatal") or \
                        outcome["mediaRetirement"] not in ("succeeded", "failed") or \
                        outcome["ownershipCleanup"] != "unknown" or type(outcome["tailTruncated"]) is not bool or \
                        capture_end["reason"] != outcome["reason"] or \
                        type(capture_end["complete"]) is not bool or type(capture_end["truncated"]) is not bool or \
                        capture_end["truncated"] != outcome["tailTruncated"] or \
                        capture_end["complete"] == capture_end["truncated"]:
                    raise DiagnosticError("Invalid confirmed receiver outcome")
                exact_long(outcome["endedNs"])
                exact_long(capture_end["atNs"])
                if "tailDetails" in outcome:
                    validate_tail_details(outcome["tailDetails"], outcome["tailTruncated"])
    emit(output, "status", status)
    return status


async def collect_pair(address, sender_flags, receiver_flags, duration, output_path):
    client = None
    pair_id = None
    ended = False
    with output_path.open("x", encoding="utf-8", newline="\n") as output:
        try:
            client, hello = await Client.connect_lan(address)
            sender_flags = select_flags("sender", sender_flags, hello.get("senderFlags"))
            receiver_flags = select_flags("receiver", receiver_flags, hello.get("receiverFlags"))
            flags = {"sender": sender_flags, "receiver": receiver_flags}
            emit(output, "capture_metadata", {"protocol": 2, "access": "unauthenticated_lan",
                                              "senderFlags": sender_flags, "receiverFlags": receiver_flags})
            await record_clock(client, output, "sender")
            result = await client.request("START", {"target": {"nextSession": True},
                "senderFlags": sender_flags, "receiverFlags": receiver_flags,
                "durationMs": duration * 1000, "samplePeriodMs": 1000})
            pair_id = result.get("pairId")
            if not isinstance(pair_id, str) or not pair_id or result.get("state") != "armed":
                raise DiagnosticError("START lacks paired arm")
            exact_long(result.get("armGeneration"))
            exact_long(result.get("startedNs"))
            exact_long(result.get("expiresNs"))
            identity = {key: result.get(key) for key in
                        ("armGeneration", "senderCaptureId", "senderClockId",
                         "session", "receiverCaptureId", "receiverClockId")}
            if not all(isinstance(identity[key], str) and identity[key]
                       for key in ("senderCaptureId", "senderClockId")):
                raise DiagnosticError("START lacks sender identity")
            emit(output, "started", result)
            print("Capture armed; start the cast now.", flush=True)
            cursors = {"sender": 0, "receiver": 0}
            deadline = asyncio.get_running_loop().time() + duration
            receiver_clock = False
            bootstrap_saved = False
            frozen_deadline = None
            budget = FetchBudget()
            completeness = SequenceCompleteness()
            while True:
                now = asyncio.get_running_loop().time()
                if frozen_deadline is None and now >= deadline:
                    emit(output, "end_requested", await client.request("END", {"pairId": pair_id}))
                    frozen_deadline = now + 120
                page = await fetch_page(client, {"pairId": pair_id,
                    "afterSenderSeq": str(cursors["sender"]), "afterReceiverSeq": str(cursors["receiver"]),
                    "limit": 32}, budget, frozen_deadline or deadline)
                if page is None:
                    if frozen_deadline is not None:
                        raise DiagnosticError("Frozen capture drain exceeded its deadline")
                    continue
                if page.get("receiverCaptureId") and not bootstrap_saved:
                    status_deadline = frozen_deadline or deadline
                    if page.get("state") == "frozen" and frozen_deadline is None:
                        frozen_deadline = asyncio.get_running_loop().time() + 120
                        status_deadline = frozen_deadline
                    status = await record_status(client, output, pair_id, identity, status_deadline, budget)
                    if status.get("bootstrap") is None:
                        raise DiagnosticError("Receiver bootstrap unavailable")
                    bootstrap_saved = True
                if page.get("state") == "frozen":
                    if frozen_deadline is None:
                        frozen_deadline = asyncio.get_running_loop().time() + 120
                    page, cursors = await drain_frozen(client, pair_id, cursors, budget, frozen_deadline,
                                                       output, identity, page, flags, completeness)
                    final_status = await record_status(client, output, pair_id, identity, frozen_deadline, budget)
                    if final_status.get("state") != "frozen":
                        raise DiagnosticError("Final pair status is not frozen")
                    if "setupFailureAvailable" in page and \
                            page["setupFailureAvailable"] != (final_status.get("setupFailure") is not None):
                        raise DiagnosticError("Setup failure summary disagrees with final status")
                    emit(output, "sequence_completeness", completeness.finish(page))
                    emit(output, "ended", page)
                    ended = True
                    bootstrap = final_status.get("bootstrap")
                    terminal = page.get("receiver", {}).get("terminal") if isinstance(page.get("receiver"), dict) else None
                    receiver_role = final_status.get("receiverRole")
                    outcome = receiver_role.get("outcome") if isinstance(receiver_role, dict) else None
                    if (not page.get("receiverCaptureId") or not isinstance(bootstrap, dict) or
                            bootstrap.get("complete") is not True or bootstrap.get("loss") is not False or
                            not isinstance(page.get("receiver"), dict) or
                            page["receiver"].get("endConfirmed") is not True or
                            not isinstance(terminal, dict) or terminal.get("tailTruncated") is not False or
                            not isinstance(outcome, dict) or outcome.get("tailTruncated") is not False or
                            outcome.get("reason") != terminal.get("reason") or
                            page.get("endReason") not in ("requested", "session_ended", "lease_expired")):
                        raise DiagnosticError("Paired capture ended without confirmed receiver coverage: " +
                                              str(page.get("endReason")))
                    return
                records, cursors = validate_page(page, pair_id, cursors, identity, flags)
                completeness.observe(records)
                for record in records:
                    emit(output, "event", record)
                emit(output, "retention", {key: value for key, value in page.items() if key != "records"})
                state = page.get("state")
                if state == "covered" and not receiver_clock:
                    try:
                        await record_clock(client, output, "receiver", pair_id)
                    except DiagnosticError as error:
                        if str(error) != "CLOCK rejected: CLOCK_UNAVAILABLE":
                            raise
                        emit(output, "clock_unavailable", {"role": "receiver"})
                    receiver_clock = True
                more = any(source and source["hasMore"] for source in (page.get("sender"), page.get("receiver")))
                if not more:
                    await asyncio.sleep(0.25)
        finally:
            if client:
                try:
                    if pair_id and not ended and sys.exc_info()[0] is None:
                        await client.request("END", {"pairId": pair_id})
                finally:
                    client.close()


def discovery_ipv4(value):
    try:
        address = ipaddress.IPv4Address(value)
    except ipaddress.AddressValueError as error:
        raise argparse.ArgumentTypeError("Use the device's unicast LAN or VPN IPv4 address") from error
    if not 1 <= address.packed[0] <= 223 or address.is_loopback or address.is_link_local:
        raise argparse.ArgumentTypeError("Use the device's unicast LAN or VPN IPv4 address")
    return str(address)


def sender_discovery_endpoint(data, nonce, host):
    if len(data) > ENDPOINT_QUERY_SIZE:
        raise DiagnosticError("Oversized endpoint discovery response")
    value = strict_json(data)
    hint = value.get("diagnostic")
    if (value.get("protocol") != ENDPOINT_QUERY_PROTOCOL or type(value.get("version")) is not int or
            value["version"] != 1 or value.get("nonce") != nonce or not isinstance(hint, dict) or
            type(hint.get("version")) is not int or hint["version"] != 2 or hint.get("access") != "lan" or
            type(hint.get("port")) is not int or not 1 <= hint["port"] <= 65535):
        raise DiagnosticError("Invalid endpoint discovery response")
    return host + ":" + str(hint["port"])


async def discover_sender(host, seconds):
    host = discovery_ipv4(host)
    nonce = secrets.token_hex(16)
    request = json.dumps(dict(protocol=ENDPOINT_QUERY_PROTOCOL, version=1, nonce=nonce),
                         separators=(",", ":")).encode().ljust(ENDPOINT_QUERY_SIZE, b" ")
    transport = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        transport.connect((host, ENDPOINT_QUERY_PORT))
        transport.setblocking(False)
        loop = asyncio.get_running_loop()
        deadline = loop.time() + seconds
        await asyncio.wait_for(loop.sock_sendall(transport, request), seconds)
        while loop.time() < deadline:
            try:
                data = await asyncio.wait_for(loop.sock_recv(transport, ENDPOINT_QUERY_SIZE + 1),
                                              deadline - loop.time())
            except TimeoutError:
                break
            try:
                address = sender_discovery_endpoint(data, nonce, host)
            except DiagnosticError:
                continue
            print("Sender diagnostics: " + address + " (untrusted LAN/VPN hint)", flush=True)
            return address
    finally:
        transport.close()
    raise DiagnosticError("No enabled diagnostic endpoint replied")


LIVE_DISCOVERY_PROTOCOL = "redraincast-live-summary-discovery"
LIVE_DISCOVERY_PORT = 27186
# Draft 13 is not bilateral agreement or authorization to deploy the wire.
LIVE_WIRE_AUTHORIZED = False
LIVE_ROLES = ("sender", "receiver")
LIVE_STAGES = set(("encoded source_dropped queued queue_removed queue_dropped write_started "
                   "written write_failed received admitted rejected decoder_input decoded skipped "
                   "released rendered").split())
LIVE_ERRORS = set(("INVALID_ARGUMENT RATE_LIMITED DUPLICATE_ID UNKNOWN_OPERATION HELLO_REQUIRED "
                   "UNSUPPORTED_VERSION STATE_UNAVAILABLE RECORD_TOO_LARGE INTERNAL PERMISSION_REQUIRED "
                   "UNSUPPORTED BUSY SESSION_ENDED EPOCH_EXHAUSTED PROTOCOL IO_ERROR "
                   "ATTACH_UNCONFIRMED").split())


class LiveFailure(DiagnosticError):
    def __init__(self, code):
        super().__init__(code, code)


class LiveRejected(LiveFailure):
    pass


def live_require(condition):
    if not condition:
        raise LiveFailure("protocol")


def live_keys(value, required, optional=(), extensions=False):
    live_require(isinstance(value, dict) and set(required) <= set(value))
    extra = set(value) - set(required) - set(optional)
    if extensions:
        live_require(all(re.fullmatch(r"[A-Za-z][A-Za-z0-9_]{0,63}", key) for key in extra))
    else:
        live_require(not extra)
    return extra


def live_number(value, positive=False, signed=False, nullable=False):
    if nullable and value is None:
        return None
    try:
        number = exact_signed_long(value) if signed else exact_long(value)
    except DiagnosticError as error:
        raise LiveFailure("protocol") from error
    live_require(not positive or number > 0)
    return number


def live_j(value, low=0, high=2147483647, nullable=False):
    if nullable and value is None:
        return
    live_require(type(value) is int and low <= value <= high)


def live_bool(value, nullable=False):
    live_require(type(value) is bool or nullable and value is None)


def live_identifier(value, nullable=False):
    live_require(nullable and value is None or isinstance(value, str) and
                 re.fullmatch(r"[A-Za-z0-9_-]{1,64}", value) is not None)


def live_encode(value):
    try:
        return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
    except (UnicodeError, ValueError) as error:
        raise LiveFailure("protocol") from error


def live_depth(value, maximum):
    def visit(item, depth):
        if isinstance(item, (dict, list)):
            live_require(depth < maximum)
            for child in (item.values() if isinstance(item, dict) else item):
                visit(child, depth + 1)
    visit(value, 0)


def live_json(data, maximum=MAX_LINE, depth=11):
    live_require(0 < len(data) <= maximum)
    try:
        value = strict_json(data)
    except DiagnosticError as error:
        raise LiveFailure("protocol") from error
    live_depth(value, depth)
    return value


def live_wire_record_sizes(data):
    # Whitespace within a source wrapper is part of its actual wire byte budget.
    text = data.decode("utf-8")
    decoder = json.JSONDecoder()
    position = 0
    while position < len(text):
        if text[position] != '"':
            position += 1
            continue
        key, end = decoder.raw_decode(text, position)
        position = end
        if key != "record":
            continue
        cursor = end
        while cursor < len(text) and text[cursor] in " \t\r\n":
            cursor += 1
        if cursor >= len(text) or text[cursor] != ":":
            continue
        cursor += 1
        while cursor < len(text) and text[cursor] in " \t\r\n":
            cursor += 1
        if cursor >= len(text) or text[cursor] != "{":
            continue
        start, nesting = cursor, 0
        while cursor < len(text):
            token = text[cursor]
            if token == '"':
                _, cursor = decoder.raw_decode(text, cursor)
                continue
            if token in "{[":
                nesting += 1
            elif token in "}]":
                nesting -= 1
            cursor += 1
            if nesting == 0:
                break
        live_require(len(text[start:cursor].encode("utf-8")) <= 2048)


def live_mask(value):
    live_keys(value, ("video", "audio"))
    live_require(all(item in ("enabled", "disabled", "unknown") for item in value.values()))


def live_bounds(count, first, last, sequence=False, exact=False):
    count = live_number(count, nullable=True)
    a = live_number(first, positive=sequence, signed=not sequence, nullable=True)
    b = live_number(last, positive=sequence, signed=not sequence, nullable=True)
    live_require((a is None) == (b is None))
    live_require(a is None or a <= b)
    live_require(count != 0 or a is None)
    if sequence:
        live_bool(exact)
        live_require(not exact or count is not None and count > 0 and a is not None and
                     b - a + 1 <= MAX_INT64 and b - a + 1 == count)
    return count


def live_source_loss(value):
    if value is None:
        return
    live_require(isinstance(value, list) and len(value) == 7 and value[0] == "live1")
    published, oldest, latest, total = [live_number(v, nullable=True) for v in value[1:5]]
    live_require((oldest is None) == (latest is None))
    live_require(oldest is None or oldest == latest == 0 or
                 0 < oldest <= latest and (published is None or latest <= published))
    live_require(published != 0 or oldest == latest == 0)
    live_require(isinstance(value[5], list) and len(value[5]) == 5 and
                 isinstance(value[6], list) and len(value[6]) == 3)
    counts = []
    for detail in value[5]:
        live_require(isinstance(detail, list) and len(detail) == 3)
        counts.append(live_bounds(*detail))
    computed = None if None in counts else sum(counts)
    if computed is not None and computed > MAX_INT64:
        computed = None
    live_require(total == computed)
    for detail in value[6]:
        live_require(isinstance(detail, list) and len(detail) == 4)
        live_bounds(*detail[:3], sequence=True, exact=detail[3])


def live_proxy_loss(value):
    live_keys(value, ("intake", "forced", "retention"))
    for detail in value.values():
        if detail is not None:
            live_keys(detail, ("count", "firstSeq", "lastSeq", "exactRange"))
            live_bounds(detail["count"], detail["firstSeq"], detail["lastSeq"],
                        sequence=True, exact=detail["exactRange"])


def live_true_flags(value, names):
    for name in names:
        if name in value:
            live_require(value[name] is True)


def live_audio(value):
    required = ("producer epoch generation sampleId sampleRate mode fromNs toNs baselineNs partial "
                "missedSamples silenceFrames silenceEpisodes discardedFrames zeroWrites nativeAvailable "
                "nativeReadNs nativeBaselineNs nativeFromNs nativeToNs nativeUnderruns nativeResetsObserved").split()
    optional = ("attachGap", "nativeAttachGap", "workerChanged", "sourceError")
    extra = live_keys(value, required, optional, extensions=True)
    live_identifier(value["producer"])
    for key in ("epoch", "sampleId"):
        live_number(value[key], positive=True)
    for key in ("generation", "sampleRate"):
        live_j(value[key], low=1)
    live_require(value["mode"] in ("playback_output", "virtual_discard"))
    for key in ("fromNs", "toNs", "baselineNs", "nativeReadNs", "nativeBaselineNs",
                "nativeFromNs", "nativeToNs"):
        live_number(value[key], signed=True, nullable=key != "toNs")
    for key in ("missedSamples", "silenceFrames", "silenceEpisodes", "discardedFrames",
                "zeroWrites", "nativeUnderruns", "nativeResetsObserved"):
        live_number(value[key], nullable=True)
    live_bool(value["partial"])
    live_bool(value["nativeAvailable"])
    native = ("nativeReadNs", "nativeBaselineNs", "nativeFromNs", "nativeToNs",
              "nativeUnderruns", "nativeResetsObserved")
    if value["mode"] == "virtual_discard":
        live_require(value["nativeAvailable"] is False)
    if not value["nativeAvailable"]:
        live_require(all(value[key] is None for key in native))
    else:
        live_require(value["nativeReadNs"] is not None)
    live_true_flags(value, optional)
    return extra


def live_video(value):
    required = ("generation baselineFromNs baselineThroughNs sampledFromNs sampledThroughNs partial "
                "previousGenerationTailUnknown replacements unsampledEarlierGenerationUnknown "
                "concurrentGenerationChange contentionDrops counterOverflow stages").split()
    extra = live_keys(value, required, ("generationContentionDrops", "generationCoverageUnknown"),
                      extensions=True)
    live_j(value["generation"], low=1)
    for key in ("baselineFromNs", "baselineThroughNs", "sampledFromNs", "sampledThroughNs"):
        live_number(value[key], signed=True, nullable=True)
    for key in ("partial", "previousGenerationTailUnknown", "unsampledEarlierGenerationUnknown",
                "concurrentGenerationChange"):
        live_bool(value[key])
    for key in ("replacements", "contentionDrops", "counterOverflow", "generationContentionDrops"):
        if key in value:
            live_number(value[key], nullable=True)
    live_true_flags(value, ("generationCoverageUnknown",))
    live_require(isinstance(value["stages"], dict) and set(value["stages"]) <= LIVE_STAGES)
    for item in value["stages"].values():
        live_number(item, nullable=True)
    return extra


def live_queue(value, role):
    live_keys(value, ("video", "audio"))
    for entry in value.values():
        if entry is None:
            continue
        live_require(isinstance(entry, dict))
        status = entry.get("status")
        if status in ("unavailable", "worker_changed", "source_error", "request_exhausted"):
            live_keys(entry, ("status",))
            continue
        live_require(status in ("available", "stale"))
        maximum = "maxMediaBytes" if role == "sender" else "maxBytes"
        live_keys(entry, ("status", "generation", "observedAtNs", "ageNs", "requestId",
                          "entries", "entryUnit", "bytes", "oldestAtNs", "maxEntries", maximum),
                  ("workerChanged",), extensions=True)
        live_j(entry["generation"], low=1)
        live_number(entry["observedAtNs"], signed=True)
        age = live_number(entry["ageNs"], nullable=True)
        live_require(status != "available" or age is None or age < 5_000_000_000)
        live_number(entry["requestId"], positive=True)
        live_require(entry["entryUnit"] == ("messages" if role == "sender" else "packets"))
        for key in ("entries", "bytes", "maxEntries", maximum):
            live_j(entry[key], nullable=True)
        live_number(entry["oldestAtNs"], signed=True, nullable=True)
        live_true_flags(entry, ("workerChanged",))


def live_anomalies(value, audio):
    if value is None:
        return
    live_keys(value, ("window", "examples", "suppressedExamples"))
    live_require(isinstance(value["examples"], list) and len(value["examples"]) <= 4)
    live_number(value["suppressedExamples"], nullable=True)
    window = value["window"]
    if window is None:
        live_require(value["examples"] == [] and value["suppressedExamples"] is None)
        return
    live_keys(window, ("source", "producer", "epoch", "fromNs", "toNs"))
    live_require(window["source"] in ("audio", "video", "queue", "system"))
    live_identifier(window["producer"])
    live_number(window["epoch"], positive=True)
    first = live_number(window["fromNs"], signed=True)
    last = live_number(window["toNs"], signed=True)
    live_require(0 <= last - first <= MAX_INT64)
    if window["source"] == "audio":
        live_require(audio is not None and window["producer"] == audio["producer"] and
                     window["epoch"] == audio["epoch"])
    for example in value["examples"]:
        live_keys(example, ("reason", "observedAtNs"))
        live_require(example["reason"] in ("source_error", "worker_changed", "native_counter_reset",
                                         "queue_pressure", "admission_drop"))
        live_number(example["observedAtNs"], signed=True, nullable=True)
        live_require(len(live_encode(example)) <= 192)


def live_summary(data, role, mask):
    required = ("schema startedNs sampledAtNs final video audio queue videoProducersPending "
                "videoTailUnknown audioCoverage audioTailUnknown nativeTailUnknown admissionDrops").split()
    live_require(isinstance(data, dict) and type(data.get("final")) is bool)
    if data["final"]:
        required += ["audioStopNs", "audioFenceAcknowledged"]
    optional = ("queueSizeOmitted", "videoSizeOmitted", "anomalies")
    extra = live_keys(data, required, optional, extensions=True)
    # Final-only fields cannot be smuggled into the metric extension namespace.
    live_require(data["final"] or not {"audioStopNs", "audioFenceAcknowledged"} & set(data))
    live_require(data["schema"] == "live_summary_v1")
    live_number(data["startedNs"], signed=True)
    live_number(data["sampledAtNs"], signed=True)
    for key in ("videoProducersPending", "admissionDrops"):
        live_number(data[key], nullable=True)
    for key in ("videoTailUnknown", "audioTailUnknown", "nativeTailUnknown"):
        live_bool(data[key])
    live_require(data["audioCoverage"] in ("not_applicable", "unavailable", "source_error",
                 "worker_changed", "baseline", "delta", "discontinuity", "no_new_sample", "size_error"))
    if data["final"]:
        live_number(data["audioStopNs"], signed=True, nullable=True)
        live_bool(data["audioFenceAcknowledged"], nullable=True)
    live_true_flags(data, optional[:2])
    if data.get("queueSizeOmitted"):
        live_require(data["queue"] is None)
    if data.get("videoSizeOmitted"):
        live_require(data["video"] is None and data["videoTailUnknown"] is True)
    if data["video"] is not None:
        live_video(data["video"])
    if data["audio"] is not None:
        live_audio(data["audio"])
        attached = int(data["startedNs"])
        source_audio = data["audio"]
        if source_audio["baselineNs"] is not None:
            live_require(int(source_audio["baselineNs"]) >= attached)
        if source_audio["nativeBaselineNs"] is not None:
            live_require(int(source_audio["nativeBaselineNs"]) >= attached and
                         source_audio["nativeReadNs"] is not None and
                         int(source_audio["nativeReadNs"]) >= attached)
        if source_audio["nativeReadNs"] is not None and int(source_audio["nativeReadNs"]) < attached:
            live_require(all(source_audio[key] is None for key in
                             ("nativeBaselineNs", "nativeFromNs", "nativeToNs",
                              "nativeUnderruns", "nativeResetsObserved")))
    if data["queue"] is not None:
        live_queue(data["queue"], role)
    if "anomalies" in data:
        live_anomalies(data["anomalies"], data["audio"])
    for track in ("video", "audio"):
        if mask[track] == "disabled":
            live_require(data[track] is None and
                         (data["queue"] is None or data["queue"][track] is None))
    if mask["audio"] == "disabled":
        live_require(data["audioCoverage"] == "not_applicable" and
                     data["audioTailUnknown"] is False and data["nativeTailUnknown"] is False)
        if data["final"]:
            live_require(data["audioStopNs"] is None and data["audioFenceAcknowledged"] is None)
    elif role == "receiver":
        live_require(data["audioCoverage"] != "not_applicable")
    return extra


def live_source(record, role, identity, mask):
    live_keys(record, ("captureId", "seq", "monoNs", "kind", "data", "role", "session"))
    live_depth(record, 7)
    live_require(len(live_encode(record)) <= 2048 and record["role"] == role and
                 record["captureId"] == identity["captureId"] and record["session"] == identity["session"])
    live_number(record["seq"], positive=True)
    live_number(record["monoNs"], signed=True)
    if record["kind"] == "LIVE_SUMMARY":
        live_summary(record["data"], role, mask)
    else:
        live_require(record["kind"] == "diagnostic_stopped")
        data = record["data"]
        live_keys(data, ("reason", "pendingProducers", "tailTruncated"))
        live_require(data["reason"] in ("requested", "lease_expired", "owner_revoked",
                                      "session_ended", "source_error"))
        live_number(data["pendingProducers"], nullable=True)
        live_bool(data["tailTruncated"], nullable=True)


def live_discovery_reply(data, nonce, host):
    value = live_json(data, maximum=256)
    live_keys(value, ("protocol", "version", "nonce", "diagnostic", "liveSummary"))
    live_require(value["protocol"] == LIVE_DISCOVERY_PROTOCOL and value["nonce"] == nonce)
    live_j(value["version"], 1, 1)
    live_keys(value["diagnostic"], ("version", "port", "access"))
    live_j(value["diagnostic"]["version"], 2, 2)
    live_j(value["diagnostic"]["port"], 1, 65535)
    live_require(value["diagnostic"]["access"] == "lan")
    live_keys(value["liveSummary"], ("version",))
    live_j(value["liveSummary"]["version"], 1, 1)
    return host, value["diagnostic"]["port"]


class LiveClock:
    def __init__(self, sample=time.monotonic_ns):
        self.sample, self.last = sample, None

    def now(self):
        now = self.sample()
        if type(now) is not int or not -(1 << 63) <= now <= MAX_INT64 or \
                self.last is not None and now < self.last:
            raise LiveFailure("io")
        self.last = now
        return now

    def deadline(self, milliseconds):
        end = self.now() + milliseconds * 1_000_000
        if end > MAX_INT64:
            raise LiveFailure("io")
        return end

    def remaining(self, deadline, code):
        remaining = deadline - self.now()
        if not 0 < remaining <= MAX_INT64:
            raise LiveFailure(code)
        return remaining / 1_000_000_000


async def live_wait(factory, deadline, clock, code, waiter=asyncio.wait_for):
    seconds = clock.remaining(deadline, code)
    try:
        result = await waiter(factory(), seconds)
    except TimeoutError as error:
        raise LiveFailure(code) from error
    except (OSError, ValueError, asyncio.LimitOverrunError) as error:
        raise LiveFailure("io") from error
    clock.remaining(deadline, code)
    return result


def live_wire_gate():
    if not LIVE_WIRE_AUTHORIZED:
        raise LiveFailure("wire_not_authorized")


async def discover_live_sender(host):
    live_wire_gate()
    host = discovery_ipv4(host)
    clock = LiveClock()
    deadline = clock.deadline(1000)
    transport = None
    try:
        nonce = secrets.token_hex(16)
        request = live_encode(dict(protocol=LIVE_DISCOVERY_PROTOCOL, version=1, nonce=nonce))
        live_require(len(request) <= 256)
        transport = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        transport.setblocking(False)
        transport.connect((host, LIVE_DISCOVERY_PORT))
        loop = asyncio.get_running_loop()
        await live_wait(lambda: loop.sock_sendall(transport, request.ljust(256, b" ")),
                        deadline, clock, "read_timeout")
        # One receive, with an extra byte to detect oversize/truncation. No retries.
        data = await live_wait(lambda: loop.sock_recv(transport, 257), deadline, clock, "read_timeout")
        result = live_discovery_reply(data, nonce, host)
        clock.remaining(deadline, "read_timeout")
    except (OSError, DiagnosticError, argparse.ArgumentTypeError) as error:
        raise LiveFailure("discovery_unknown") from error
    finally:
        if transport is not None:
            transport.close()
    clock.remaining(deadline, "discovery_unknown")
    return result


def live_cast_identity(value):
    live_keys(value, ("session", "peer"))
    live_number(value["session"], positive=True)
    peer = value["peer"]
    live_keys(peer, ("senderClockId", "senderCastId", "receiverClockId", "receiverCastId"))
    for key in ("senderClockId", "receiverClockId", "receiverCastId"):
        live_identifier(peer[key])
    live_require(isinstance(peer["senderCastId"], str) and
                 re.fullmatch(r"[0-9a-f]{32}", peer["senderCastId"]) is not None)


def live_attach_result(value):
    live_keys(value, ("pairId", "captureEpoch", "state", "sender", "receiver",
                      "trackApplicability", "leaseMs", "identity"))
    live_cast_identity(value["identity"])
    live_identifier(value["pairId"])
    live_number(value["captureEpoch"], positive=True)
    live_require(value["state"] == "active")
    live_j(value["leaseMs"], 60000, 60000)
    live_mask(value["trackApplicability"])
    for role in LIVE_ROLES:
        live_keys(value[role], ("session", "captureId", "clockId"))
        live_number(value[role]["session"], positive=True)
        live_identifier(value[role]["captureId"])
        live_identifier(value[role]["clockId"])
    live_require(value["sender"]["session"] == value["receiver"]["session"])
    live_require(value["sender"]["session"] == value["identity"]["session"] and
                 value["sender"]["clockId"] == value["identity"]["peer"]["senderClockId"] and
                 value["receiver"]["clockId"] == value["identity"]["peer"]["receiverClockId"])


class LiveClient:
    """A single serial reader; injectable streams/clock allow socket-free fixtures."""

    def __init__(self, reader, writer, clock=None, waiter=asyncio.wait_for, hello_deadline=None,
                 transport_check=None):
        self.reader, self.writer = reader, writer
        self.clock, self.waiter = clock or LiveClock(), waiter
        self.serial, self.busy, self.closed = 0, False, False
        self.negotiated, self.binding, self.drain_deadline = False, None, None
        self.hello_deadline = self.clock.deadline(5000) if hello_deadline is None else hello_deadline
        self.lease_deadline = None
        self.pre_attach_deadline = None
        self.sender_clock_id = None
        self.inspected_identity = None
        self.transport_check = transport_check

    @classmethod
    async def connect(cls, address):
        live_wire_gate()
        # Live endpoints are explicit IPv4 literals: no DNS or peer-provided redirect.
        host = discovery_ipv4(address[0])
        advertised = await discover_live_sender(host)
        if advertised != (host, address[1]):
            raise LiveFailure("discovery_unknown")
        clock = LiveClock()
        deadline = clock.deadline(5000)
        connection = None
        hello_deadline = None
        async def open_live():
            nonlocal connection, hello_deadline
            connection = await asyncio.open_connection(host, address[1], limit=MAX_LINE)
            hello_deadline = clock.deadline(5000)
            return connection
        try:
            reader, writer = await live_wait(open_live, deadline, clock, "read_timeout")
            client = cls(reader, writer, clock, hello_deadline=hello_deadline)
            await client.request("HELLO", {"liveSummary": True}, deadline=client.hello_deadline)
            return client
        except BaseException:
            if connection is not None:
                connection[1].close()
            raise

    def close(self):
        self.closed = True
        self.writer.close()

    def validate_result(self, operation, value, args):
        if operation == "HELLO":
            live_keys(value, ("access", "clockId", "liveSummary", "delivery", "testIdentity"))
            live_identifier(value["clockId"])
            live_j(value["liveSummary"], 1, 1)
            live_require(value["access"] == "lan" and value["delivery"] == "fetch")
            live_j(value["testIdentity"], 1, 1)
        elif operation == "INSPECT":
            live_cast_identity(value)
            live_require(self.sender_clock_id == value["peer"]["senderClockId"])
        elif operation == "ATTACH":
            live_attach_result(value)
            live_require(value["identity"] == args["expected"])
        elif operation == "PING":
            live_keys(value, ("alive",))
            live_require(value["alive"] is True)
        elif operation in ("STOP", "RENEW", "STATUS"):
            base = ("pairId", "captureEpoch", "state")
            if operation == "STOP":
                nullable = ("terminal", "receiverTerminalConfirmed", "pendingProducers", "tailTruncated")
                live_keys(value, base + nullable)
                live_require(value["state"] == "draining" and all(value[key] is None for key in nullable))
            else:
                live_keys(value, base + ("leaseMs",))
                live_require(value["state"] in ("active", "draining"))
                live_j(value["leaseMs"], 1, 60000)
            live_require(all(value[key] == args[key] for key in ("pairId", "captureEpoch")))
        else:
            live_require(operation == "FETCH")

    async def request(self, operation, args=None, deadline=None, validator=None):
        try:
            live_require(not self.busy and not self.closed)
            if not self.negotiated:
                live_require(operation == "HELLO" and args == {"liveSummary": True})
                request_id = "r1"
            else:
                live_require(operation in ("INSPECT", "ATTACH", "PING", "RENEW", "STATUS", "FETCH", "STOP"))
                live_require(self.serial < MAX_INT64)
                self.serial += 1
                request_id = str(self.serial)
            args = {} if args is None else args
            if operation in ("INSPECT", "PING"):
                live_keys(args, ())
                if operation == "INSPECT":
                    live_require(self.binding is None)
            elif operation == "ATTACH":
                live_keys(args, ("expected",))
                live_cast_identity(args["expected"])
                live_require(self.inspected_identity is not None and
                             args["expected"] == self.inspected_identity and self.binding is None)
            elif operation in ("STOP", "RENEW", "STATUS", "FETCH"):
                fields = ("pairId", "captureEpoch")
                live_keys(args, fields + (("afterSenderSeq", "afterReceiverSeq", "limit")
                                         if operation == "FETCH" else ()))
                live_require(self.binding is not None and
                             all(args[key] == self.binding[key] for key in fields))
                if operation == "FETCH":
                    live_number(args["afterSenderSeq"])
                    live_number(args["afterReceiverSeq"])
                    live_j(args["limit"], 1, 32)
                    live_require(validator is not None)
            self.busy = True
            applicable = [end for end in (deadline, self.drain_deadline, self.lease_deadline)
                          if end is not None]
            if self.pre_attach_deadline is not None:
                self.clock.remaining(self.pre_attach_deadline, "read_timeout")
                if operation != "ATTACH":
                    applicable.append(self.pre_attach_deadline)
            if operation == "HELLO":
                applicable.append(self.hello_deadline)
            write_deadline = min([self.clock.deadline(2000)] + applicable)
            # A local conservative watchdog, not a comparison with either peer's lease clock.
            renewal_deadline = self.clock.deadline(55000) if operation in (
                "ATTACH", "FETCH", "RENEW", "STATUS") else None
            data = live_encode(dict(v=2, id=request_id, op=operation, args=args))
            live_require(len(data) <= MAX_LINE)
            if self.transport_check is not None:
                self.transport_check()
            self.clock.remaining(write_deadline, "write_timeout")
            self.writer.write(data + b"\n")
            await live_wait(self.writer.drain, write_deadline, self.clock, "write_timeout", self.waiter)
            response_deadline = min([self.clock.deadline(5000)] + applicable)
            frame = bytearray()
            while True:
                byte = await live_wait(lambda: self.reader.read(1), response_deadline,
                                       self.clock, "read_timeout", self.waiter)
                if not byte:
                    raise LiveFailure("eof")
                live_require(len(byte) == 1 and len(frame) < MAX_LINE)
                frame.extend(byte)
                if byte == b"\n":
                    break
            reply = live_json(bytes(frame[:-1]))
            live_wire_record_sizes(bytes(frame[:-1]))
            live_bool(reply.get("ok"))
            live_keys(reply, ("v", "id", "op", "ok", "result" if reply["ok"] else "error"))
            live_j(reply["v"], 2, 2)
            live_require(reply["id"] == request_id and reply["op"] == operation)
            if not reply["ok"]:
                error = reply["error"]
                live_keys(error, ("code", "message"))
                live_require(error["code"] in LIVE_ERRORS and error["message"] == error["code"])
                self.clock.remaining(response_deadline, "read_timeout")
                raise LiveRejected(error["code"])
            value = reply["result"]
            self.validate_result(operation, value, args)
            if validator is not None:
                validator(value)
            if self.transport_check is not None:
                self.transport_check()
            self.clock.remaining(response_deadline, "read_timeout")
            if operation == "HELLO":
                self.negotiated = True
                self.sender_clock_id = value["clockId"]
                self.pre_attach_deadline = self.clock.deadline(60000)
            elif operation == "INSPECT":
                self.inspected_identity = json.loads(json.dumps(value))
            elif operation == "ATTACH":
                self.binding = value
                self.pre_attach_deadline = None
            elif operation == "STOP" and self.drain_deadline is None:
                self.drain_deadline = self.clock.deadline(30000)
            if renewal_deadline is not None:
                self.lease_deadline = renewal_deadline
            if self.serial == MAX_INT64:
                self.close()
            return value
        except BaseException:
            self.close()
            raise
        finally:
            self.busy = False


class LiveEvidence:
    def __init__(self):
        self.binding = None
        self.mask = {"video": "unknown", "audio": "unknown"}
        self.cursors = dict.fromkeys(LIVE_ROLES, 0)
        self.pages = dict.fromkeys(LIVE_ROLES)
        self.terminals = dict.fromkeys(LIVE_ROLES)
        self.confirmed = dict.fromkeys(LIVE_ROLES)
        self.gaps = {role: [] for role in LIVE_ROLES}
        self.omitted = dict.fromkeys(LIVE_ROLES, 0)
        self.observed = dict.fromkeys(LIVE_ROLES, False)
        self.started = dict.fromkeys(LIVE_ROLES)
        self.anomaly_windows = {}

    def attach(self, binding):
        live_attach_result(binding)
        self.binding = binding
        self.mask = binding["trackApplicability"]

    def validate_page(self, page, limit=32):
        live_require(self.binding is not None)
        live_keys(page, ("pairId", "captureEpoch", "state", "trackApplicability", "roles", "records"))
        live_require(page["pairId"] == self.binding["pairId"] and
                     page["captureEpoch"] == self.binding["captureEpoch"] and
                     page["trackApplicability"] == self.mask and
                     page["state"] in ("active", "draining", "stopped"))
        live_mask(page["trackApplicability"])
        live_keys(page["roles"], LIVE_ROLES)
        live_require(isinstance(page["records"], list) and len(page["records"]) <= limit)
        previous = dict(self.cursors)
        terminal_records = dict(self.terminals)
        starts = dict(self.started)
        windows = dict(self.anomaly_windows)
        for item in page["records"]:
            live_keys(item, ("role", "session", "captureId", "clockId", "record"))
            role = item["role"]
            live_require(role in LIVE_ROLES)
            identity = self.binding[role]
            live_require(all(item[key] == identity[key] for key in ("session", "captureId", "clockId")))
            live_require(all(page["roles"][role].get(key) == item[key]
                             for key in ("session", "captureId", "clockId")))
            record = item["record"]
            live_source(record, role, identity, self.mask)
            seq = live_number(record["seq"], positive=True)
            live_require(seq > previous[role] and terminal_records[role] is None)
            previous[role] = seq
            if record["kind"] == "diagnostic_stopped":
                terminal_records[role] = record
            else:
                data = record["data"]
                live_require(starts[role] is None or starts[role] == data["startedNs"])
                starts[role] = data["startedNs"]
                anomalies = data.get("anomalies")
                if anomalies is not None and anomalies["window"] is not None:
                    window = anomalies["window"]
                    key = (role,) + tuple(window[field] for field in
                                          ("source", "producer", "epoch", "fromNs", "toNs"))
                    live_require(key in windows or len(windows) < 4096)
                    windows[key] = windows.get(key, 0) + len(anomalies["examples"])
                    live_require(windows[key] <= 4)
        for role in LIVE_ROLES:
            source = page["roles"][role]
            live_keys(source, ("session", "captureId", "clockId", "nextAfterSeq", "hasMore",
                               "terminalConfirmed", "terminal", "pendingProducers", "tailTruncated",
                               "sourceLoss", "proxyLoss"))
            for key in ("session", "captureId", "clockId"):
                value = source[key]
                live_require(value is None or value == self.binding[role][key])
            live_number(source["nextAfterSeq"])
            live_require(int(source["nextAfterSeq"]) == previous[role])
            live_bool(source["hasMore"], nullable=True)
            live_bool(source["terminalConfirmed"], nullable=True)
            live_number(source["pendingProducers"], nullable=True)
            live_bool(source["tailTruncated"], nullable=True)
            live_source_loss(source["sourceLoss"])
            live_proxy_loss(source["proxyLoss"])
            terminal = source["terminal"]
            if terminal is not None:
                live_keys(terminal, ("seq", "kind"))
                live_number(terminal["seq"], positive=True)
                live_require(terminal["kind"] == "diagnostic_stopped")
            if source["terminalConfirmed"] is True:
                live_require(terminal is not None and source["sourceLoss"] is not None and
                             all(source[key] == self.binding[role][key] for key in
                                 ("session", "captureId", "clockId")))
                loss = source["sourceLoss"]
                terminal_seq = int(terminal["seq"])
                live_require(loss[1] is not None and int(loss[1]) >= terminal_seq and
                             loss[2] is not None and 0 < int(loss[2]) <= terminal_seq <= int(loss[3]))
                facts = (terminal["seq"], source["pendingProducers"], source["tailTruncated"])
                live_require(self.confirmed[role] is None or self.confirmed[role] == facts)
                actual = terminal_records[role]
                if actual is not None:
                    live_require(actual["seq"] == terminal["seq"] and
                                 actual["data"]["pendingProducers"] == source["pendingProducers"] and
                                 actual["data"]["tailTruncated"] == source["tailTruncated"])
                else:
                    live_require(terminal_seq > previous[role] and source["hasMore"] is True)
            else:
                live_require(source["pendingProducers"] is None and source["tailTruncated"] is None and
                             self.confirmed[role] is None)
            actual = terminal_records[role]
            if actual is not None:
                live_require(terminal is not None and terminal["seq"] == actual["seq"] and
                             source["terminalConfirmed"] is True)

    def persist_page(self, page, output):
        # Validate the entire page before any append, but commit cursors one successful write at a time.
        self.validate_page(page)
        for item in page["records"]:
            role, record = item["role"], item["record"]
            exported = live_redact_record(record)
            output.append(dict(type="record", role=role, session=item["session"],
                               captureId=item["captureId"], clockId=item["clockId"], record=exported))
            seq = int(record["seq"])
            if seq > self.cursors[role] + 1:
                if len(self.gaps[role]) < 32:
                    self.gaps[role].append([str(self.cursors[role] + 1), str(seq - 1)])
                else:
                    count = self.omitted[role]
                    self.omitted[role] = None if count is None or count == MAX_INT64 else count + 1
            self.cursors[role] = seq
            self.observed[role] = True
            if record["kind"] == "diagnostic_stopped":
                self.terminals[role] = record
            else:
                data = record["data"]
                self.started[role] = data["startedNs"]
                anomalies = data.get("anomalies")
                if anomalies is not None and anomalies["window"] is not None:
                    window = anomalies["window"]
                    key = (role,) + tuple(window[field] for field in
                                          ("source", "producer", "epoch", "fromNs", "toNs"))
                    self.anomaly_windows[key] = self.anomaly_windows.get(key, 0) + len(anomalies["examples"])
        for role in LIVE_ROLES:
            source = page["roles"][role]
            self.pages[role] = source
            if source["terminalConfirmed"] is True:
                self.confirmed[role] = (source["terminal"]["seq"], source["pendingProducers"],
                                        source["tailTruncated"])

    def drained(self):
        return all(self.pages[role] is not None and self.pages[role]["hasMore"] is False and
                   self.pages[role]["terminalConfirmed"] is True and self.terminals[role] is not None and
                   self.cursors[role] >= int(self.pages[role]["terminal"]["seq"])
                   for role in LIVE_ROLES)

    def final(self, file_error=None, transport_error=None):
        roles = {}
        for role in LIVE_ROLES:
            page = self.pages[role]
            actual = self.terminals[role]
            confirmed = page is not None and page["terminalConfirmed"] is True and actual is not None and \
                page["terminal"]["seq"] == actual["seq"]
            identity = self.binding[role] if self.binding else dict.fromkeys(("session", "captureId", "clockId"))
            roles[role] = dict(identity, cursor=str(self.cursors[role]),
                hasMore=page["hasMore"] if page else None,
                terminalConfirmed=True if confirmed else (False if page and
                    page["terminalConfirmed"] is False else None),
                terminal=dict(seq=actual["seq"], kind="diagnostic_stopped") if confirmed else None,
                pendingProducers=actual["data"]["pendingProducers"] if confirmed else None,
                tailTruncated=actual["data"]["tailTruncated"] if confirmed else None,
                sourceLoss=page["sourceLoss"] if page else None,
                proxyLoss=page["proxyLoss"] if page else dict.fromkeys(("intake", "forced", "retention")),
                collectorSequenceGaps=dict(ranges=self.gaps[role],
                    omittedRanges=str(self.omitted[role]) if self.omitted[role] is not None else None)
                    if self.observed[role] else None,
                sampleGaps=dict(missingSamples=None) if self.observed[role] else None,
                semanticCoverage="partial" if self.observed[role] else "unknown")
        return dict(type="final", schema="live_final_v1",
                    pairId=self.binding["pairId"] if self.binding else None,
                    captureEpoch=self.binding["captureEpoch"] if self.binding else None,
                    state="incomplete", trackApplicability=self.mask, roles=roles,
                    fileError=dict(code=file_error) if file_error else None,
                    transportError=dict(code=transport_error) if transport_error else None)


def live_redact_record(record):
    # Unknown metric values are untrusted arbitrary content. Keep their names, not their payloads.
    result = json.loads(live_encode(record))
    if result["kind"] != "LIVE_SUMMARY":
        return result
    data = result["data"]
    known = set(("schema startedNs sampledAtNs final video audio queue videoProducersPending "
                 "videoTailUnknown audioCoverage audioTailUnknown nativeTailUnknown admissionDrops "
                 "audioStopNs audioFenceAcknowledged queueSizeOmitted videoSizeOmitted anomalies").split())
    objects = [(data, known)]
    if data["audio"] is not None:
        objects.append((data["audio"], set(("producer epoch generation sampleId sampleRate mode fromNs "
            "toNs baselineNs partial missedSamples silenceFrames silenceEpisodes discardedFrames zeroWrites "
            "nativeAvailable nativeReadNs nativeBaselineNs nativeFromNs nativeToNs nativeUnderruns "
            "nativeResetsObserved attachGap nativeAttachGap workerChanged sourceError").split())))
    if data["video"] is not None:
        objects.append((data["video"], set(("generation baselineFromNs baselineThroughNs sampledFromNs "
            "sampledThroughNs partial previousGenerationTailUnknown replacements unsampledEarlierGenerationUnknown "
            "concurrentGenerationChange contentionDrops counterOverflow stages generationContentionDrops "
            "generationCoverageUnknown").split())))
    if data["queue"] is not None:
        for entry in data["queue"].values():
            if entry is not None:
                objects.append((entry, set(("status generation observedAtNs ageNs requestId entries entryUnit "
                    "bytes oldestAtNs maxEntries maxMediaBytes maxBytes workerChanged").split())))
    for obj, fields in objects:
        for key in set(obj) - fields:
            obj[key] = None
    return result


class LiveOutput:
    def __init__(self, path, limit=LIVE_FILE_LIMIT, reserve=LIVE_FINAL_RESERVE):
        try:
            self.storage = LiveFile(path, limit, reserve)
        except OSError as error:
            raise LiveFailure("open") from error
        self.error = None

    def append(self, value):
        data = live_encode(value) + b"\n"
        live_require(len(data) <= MAX_LINE)
        try:
            self.storage._write(data, self.storage.limit - self.storage.reserve)
        except LiveFileLimit as error:
            self.error = "capacity"
            raise LiveFailure("capacity") from error
        except OSError as error:
            self.error = "write"
            raise LiveFailure("write") from error

    def finish(self, value):
        data = live_encode(value) + b"\n"
        if len(data) > min(MAX_LINE, self.storage.reserve):
            self.error = "metadata_oversize"
            raise LiveFailure(self.error)
        try:
            self.storage._write(data, self.storage.limit)
        except (OSError, LiveFileLimit) as error:
            self.error = "write"
            raise LiveFailure("write") from error
        try:
            self.storage.flush()
        except OSError as error:
            self.error = "flush"
            raise LiveFailure("flush") from error
        self.storage.finalized = True

    def close(self):
        try:
            self.storage.close()
        except OSError as error:
            self.error = "close"
            raise LiveFailure("close") from error


def live_publication(partial):
    # No verified primitive on Windows (or another packaging/filesystem) is supplied by draft 13.
    # In particular, never try TxF, rename/replace, copy, or a hard-link smoke-test fallback.
    raise LiveFailure("unverified_filesystem")


async def live_pace(clock, deadline):
    """One cadence timer, not a retry loop; the governing deadline is never extended."""
    seconds = min(5.0, clock.remaining(deadline, "drain_timeout"))
    loop = asyncio.get_running_loop()
    ready = loop.create_future()
    handle = loop.call_later(seconds, lambda: None if ready.done() else ready.set_result(None))
    try:
        await ready
    finally:
        handle.cancel()


async def collect_live(address, duration, directory, client_factory=LiveClient.connect, *, expected_identity):
    evidence = LiveEvidence()
    client = output = None
    transport_error = file_error = None
    partial = directory / ("live-" + secrets.token_hex(16) + ".partial.jsonl")
    try:
        live_cast_identity(expected_identity)
        expected_identity = json.loads(json.dumps(expected_identity))
        output = LiveOutput(partial)
        client = await client_factory(address)
        observed = await client.request("INSPECT", {})
        live_require(observed == expected_identity)
        binding = await client.request("ATTACH", {"expected": expected_identity})
        evidence.attach(binding)
        active_deadline = client.clock.deadline(duration * 1000)
        args = {key: binding[key] for key in ("pairId", "captureEpoch")}
        capacity = False
        while True:
            if client.closed:
                raise LiveFailure("eof")
            if client.clock.now() >= active_deadline or capacity:
                break
            fetch_args = dict(args, afterSenderSeq=str(evidence.cursors["sender"]),
                              afterReceiverSeq=str(evidence.cursors["receiver"]), limit=32)
            page = await client.request("FETCH", fetch_args,
                validator=lambda value: evidence.validate_page(value, fetch_args["limit"]))
            try:
                evidence.persist_page(page, output)
            except LiveFailure as error:
                if error.code != "capacity":
                    raise
                capacity = True
                file_error = "capacity"
                break
            if page["state"] != "active":
                # Unsolicited finalization has no accepted collector STOP/drain.
                raise LiveFailure("stop_unconfirmed")
            if not page["records"]:
                await live_pace(client.clock, active_deadline)
        await client.request("STOP", args)
        if client.closed or client.drain_deadline is None:
            raise LiveFailure("stop_unconfirmed")
        if capacity:
            raise LiveFailure("stop_unconfirmed")
        while True:
            client.clock.remaining(client.drain_deadline, "drain_timeout")
            fetch_args = dict(args, afterSenderSeq=str(evidence.cursors["sender"]),
                              afterReceiverSeq=str(evidence.cursors["receiver"]), limit=32)
            page = await client.request("FETCH", fetch_args,
                validator=lambda value: evidence.validate_page(value, fetch_args["limit"]))
            live_require(page["state"] in ("draining", "stopped"))
            evidence.persist_page(page, output)
            client.clock.remaining(client.drain_deadline, "drain_timeout")
            if page["state"] == "stopped" and evidence.drained():
                break
            if not page["records"]:
                await live_pace(client.clock, client.drain_deadline)
    except LiveRejected as error:
        transport_error = {"SESSION_ENDED": "cast_ended", "PERMISSION_REQUIRED": "revoked"}.get(
            error.code, "stop_unconfirmed" if client and client.drain_deadline is None and
            evidence.binding is not None else "protocol")
    except LiveFailure as error:
        if error.code in ("open", "write", "flush", "close", "capacity", "metadata_oversize"):
            file_error = error.code
        else:
            transport_error = error.code if error.code in ("eof", "read_timeout", "write_timeout",
                "protocol", "io", "lease_expired", "revoked", "cast_ended", "stop_unconfirmed",
                "drain_timeout") else "io"
    except (OSError, TimeoutError):
        transport_error = "io"
    except (KeyboardInterrupt, asyncio.CancelledError):
        transport_error = "stop_unconfirmed"
    finally:
        if client is not None:
            client.close()
        if output is not None:
            try:
                # Mark the known publication gate before writing immutable final metadata.
                output.finish(evidence.final(file_error or "unverified_filesystem", transport_error))
            except LiveFailure as error:
                file_error = error.code
            finally:
                try:
                    output.close()
                except LiveFailure as error:
                    file_error = error.code
    if output is not None and file_error is None:
        try:
            live_publication(partial)
        except LiveFailure as error:
            file_error = error.code
    return partial if output is not None else None, file_error, transport_error


def live_main(options):
    print("WARNING: draft-13 evidence is ALWAYS INCOMPLETE. Plaintext, unauthenticated; "
          "receiver evidence is delegated. Consent must already be enabled in the sender process. "
          "Local files are retained until you explicitly remove them.", file=sys.stderr)
    try:
        live_wire_gate()
        if options.discover_sender:
            address = asyncio.run(discover_live_sender(options.discover_sender))
            print("Live-only endpoint: " + address[0] + ":" + str(address[1]) +
                  " (untrusted hint; silence is unknown, including startup token fencing)")
            return 0
        # Validate the literal before creating files or initiating a connection.
        discovery_ipv4(options.sender[0])
        if not options.confirmed_test_pair or options.expected_identity is None:
            raise LiveFailure("identity_required")
        # A local expectation must be independently checked on both intended phones.
        with options.expected_identity.open("rb") as identity_file:
            expected_identity = live_json(identity_file.read(MAX_LINE + 1))
        live_cast_identity(expected_identity)
        options.output.mkdir(parents=True, exist_ok=True)
        print("Destination: " + str(options.output) + "; retained partials are untrusted/incomplete.",
              file=sys.stderr)
        partial, file_error, transport_error = asyncio.run(
            collect_live(options.sender, options.duration, options.output, expected_identity=expected_identity))
        print(("Incomplete partial: " + str(partial) if partial is not None else "No evidence file opened") +
              "; file=" + (file_error or "unknown") +
              "; transport=" + (transport_error or "none"), file=sys.stderr)
        return 1
    except (LiveFailure, argparse.ArgumentTypeError, OSError) as error:
        code = error.code if isinstance(error, LiveFailure) else "io"
        print("Live collection unavailable: " + code + ". No legacy fallback.", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("Live collection interrupted; evidence remains incomplete.", file=sys.stderr)
        return 130


def validate_live_telemetry(page, session, role, after):
    if set(page) != {"session", "role", "status", "batch", "arrivalNs", "sequenceGap", "stagingDropped"} \
            or page["session"] != session or page["role"] != role:
        raise DiagnosticError("Live telemetry identity mismatch")
    status = page["status"]
    if status not in ("available", "pending", "unsupported"):
        raise DiagnosticError("Invalid live telemetry status")
    batch = page["batch"]
    if status != "available":
        if batch is not None or any(page[key] is not None for key in ("arrivalNs", "sequenceGap", "stagingDropped")):
            raise DiagnosticError("Unexpected live telemetry payload")
        return after
    if not isinstance(batch, dict) or batch.get("state") != "session-telemetry" or \
            batch.get("message") != "metadata":
        raise DiagnosticError("Invalid live telemetry batch")
    sequence = exact_long(batch.get("seq"))
    if sequence <= after:
        raise DiagnosticError("Live telemetry sequence did not advance")
    exact_long(page["arrivalNs"])
    exact_long(page["stagingDropped"])
    gap = page["sequenceGap"]
    if after == 0:
        if gap is not None:
            raise DiagnosticError("Initial live telemetry gap must be unknown")
    elif exact_long(gap) != sequence - after - 1:
        raise DiagnosticError("Invalid live telemetry gap")
    return sequence


def validate_isolation_inspection(result):
    def bounded_text(value, limit):
        return isinstance(value, str) and 1 <= len(value) <= limit and not any(
            ord(ch) < 32 or 127 <= ord(ch) <= 159 for ch in value)

    def lease(value):
        if value is not None and exact_long(value) > 30_000:
            raise DiagnosticError("Invalid isolation lease")

    if not isinstance(result, dict) or set(result) != {
            "status", "version", "revision", "session", "acceptedFeatures", "sequence", "experiment", "tracks"} or \
            result.get("status") != "available" or type(result.get("version")) is not int or result["version"] != 1 or \
            exact_long(result.get("session")) <= 0 or exact_long(result.get("sequence")) < 0 or \
            exact_long(result.get("revision")) <= 0:
        raise DiagnosticError("Invalid isolation inspection response")
    features = result["acceptedFeatures"]
    if not isinstance(features, list) or len(features) > 16 or \
            any(not bounded_text(name, 64) for name in features) or len(set(features)) != len(features):
        raise DiagnosticError("Invalid isolation features")
    tracks = result["tracks"]
    if not isinstance(tracks, list) or len(tracks) != 2:
        raise DiagnosticError("Invalid isolation tracks")
    base = {"revision", "mode", "targetMode", "transition", "experimentSequence", "experimentCut", "leaseDeadlineNs",
            "leaseRemainingMs", "coverage", "coverageEpoch", "coverageRevision", "track", "owner", "normalProof", "normalProofIdentity",
            "currentProof", "currentProofIdentity", "normalRecoveryConfirmed", "eligibility"}
    counters = {"rawPcmPreparedUnits", "rawPcmOutputDiscardedFrames",
                "codecDecodedUnits", "codecOutputDiscardedFrames"}
    for index, track in enumerate(tracks):
        if not isinstance(track, dict):
            raise DiagnosticError("Invalid isolation track")
        extra = {"codec"} if index == 1 else set()
        expected = base | extra | (counters if "rawPcmPreparedUnits" in track else set())
        modes = {"NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP" if index == 0 else "OUTPUT_DROP"}
        coverage = {"unknown"} if index == 0 else {
            "unknown", "audio_timing_validated_receive", "audio_timing_validated_receive_queue",
            "audio_raw_pcm_prepared_output", "audio_codec_decoded_output"}
        proofs = ("none", "video-complete-written") if index == 0 else (
            "none", "complete-written")
        if set(track) != expected or type(track["track"]) is not int or track["track"] != index + 1 or \
                exact_long(track["revision"]) != exact_long(result["revision"]) or not isinstance(track["mode"], str) or \
                track["mode"] not in modes | {"UNKNOWN"} or not isinstance(track["targetMode"], str) or \
                track["targetMode"] not in modes | {"UNKNOWN"} or \
                track["transition"] not in ("idle", "pending", "blocked", "unavailable") or \
                not isinstance(track["coverage"], str) or track["coverage"] not in coverage or \
                track["normalProof"] not in proofs or track["currentProof"] not in proofs or \
                type(track["normalRecoveryConfirmed"]) is not bool:
            raise DiagnosticError("Invalid isolation track")
        if track["experimentSequence"] is not None and exact_long(track["experimentSequence"]) <= 0:
            raise DiagnosticError("Invalid isolation experiment")
        if exact_long(track["coverageRevision"]) != exact_long(result["revision"]) or \
                track["coverageEpoch"] is not None and exact_long(track["coverageEpoch"]) <= 0 or \
                track["coverage"] != "unknown" and (track["coverageEpoch"] is None or
                                                     track["experimentSequence"] is None):
            raise DiagnosticError("Invalid isolation coverage identity")
        if (track["experimentSequence"] is None) != (track["experimentCut"] is None) or \
                track["experimentCut"] is not None and track["experimentCut"] not in modes - {"NORMAL"}:
            raise DiagnosticError("Invalid isolation experiment cut")
        if track["leaseDeadlineNs"] is not None:
            exact_signed_long(track["leaseDeadlineNs"])
        lease(track["leaseRemainingMs"])
        owner = track["owner"]
        if owner is not None:
            if not isinstance(owner, dict) or set(owner) != {"generation", "incarnation", "epoch"} or \
                    any(type(owner[key]) is not int or not 1 <= owner[key] <= 2_147_483_647
                        for key in ("generation", "incarnation")):
                raise DiagnosticError("Invalid isolation owner")
            if owner["epoch"] is not None and exact_long(owner["epoch"]) <= 0:
                raise DiagnosticError("Invalid isolation epoch")
        if track["currentProof"] != "none" and (owner is None or track["mode"] != "NORMAL"):
            raise DiagnosticError("Isolation proof has no current normal owner")
        proof = track["currentProofIdentity"]
        if track["currentProof"] == "none":
            if proof is not None:
                raise DiagnosticError("Unexpected isolation proof identity")
        else:
            if not isinstance(proof, dict) or proof.get("session") != result["session"] or \
                    owner is None or type(proof.get("generation")) is not int or \
                    type(proof.get("incarnation")) is not int or proof.get("generation") != owner["generation"] or \
                    proof.get("incarnation") != owner["incarnation"]:
                raise DiagnosticError("Mismatched isolation proof identity")
            if index == 0:
                if set(proof) != {"session", "generation", "incarnation", "keyPtsUs"}:
                    raise DiagnosticError("Invalid video proof identity")
                exact_long(proof["keyPtsUs"])
            else:
                if set(proof) != {"session", "generation", "incarnation", "epoch", "audioPtsUs",
                                  "readyNonce", "audioOrigin", "audioOriginEpoch"} or \
                        proof["epoch"] != owner["epoch"] or exact_long(proof["epoch"]) <= 0:
                    raise DiagnosticError("Invalid audio proof identity")
                exact_long(proof["audioPtsUs"])
                if any(proof[key] is not None for key in ("audioOrigin", "audioOriginEpoch")):
                    raise DiagnosticError("Retired audio origin identity")
                if track["codec"] in ("aac", "opus"):
                    if not isinstance(proof["readyNonce"], str) or \
                            not re.fullmatch(r"[0-9a-f]{32}", proof["readyNonce"]):
                        raise DiagnosticError("Invalid compressed audio lifecycle nonce")
                elif proof["readyNonce"] is not None:
                    raise DiagnosticError("RAW audio has no COMMIT nonce")
        if track["normalRecoveryConfirmed"]:
            if track["normalProof"] == "none" or track["normalProof"] != track["currentProof"] or \
                    track["normalProofIdentity"] != proof:
                raise DiagnosticError("Mismatched restoration proof")
        elif track["normalProof"] != "none" or track["normalProofIdentity"] is not None:
            raise DiagnosticError("Unexpected restoration proof")
        eligibility = track["eligibility"]
        keys = {"receiveDrop", "queueDrop", "decodeDrop" if index == 0 else "outputDrop"}
        if not isinstance(eligibility, dict) or set(eligibility) != keys or \
                any(value not in ("eligible", "unsupported", "unavailable") for value in eligibility.values()):
            raise DiagnosticError("Invalid isolation eligibility")
        prefix = "diagnostic.video." if index == 0 else "diagnostic.audio."
        if any(value == "eligible" and (
                prefix + key + ".v1" not in features or owner is None or
                track["mode"] != "NORMAL" or track["transition"] != "idle" or
                track["currentProof"] == "none" or index == 1 and track["codec"] != "pcm")
                for key, value in eligibility.items()):
            raise DiagnosticError("Incoherent isolation eligibility")
        if index == 1:
            if track["codec"] not in (None, "pcm", "aac", "opus") or \
                    type(track["normalRecoveryConfirmed"]) is not bool:
                raise DiagnosticError("Invalid audio isolation state")
            if track["normalRecoveryConfirmed"] and (
                    owner is None or track["mode"] != "NORMAL" or track["normalProof"] == "none"):
                raise DiagnosticError("Audio restoration lacks current normal proof")
            for name in counters & set(track):
                if track[name] is not None:
                    exact_long(track[name])
    experiment = result["experiment"]
    if experiment is not None:
        if not isinstance(experiment, dict) or set(experiment) != {
                "sequence", "track", "cut", "transition", "leaseDeadlineNs", "leaseRemainingMs"} or \
                exact_long(experiment["sequence"]) <= 0 or type(experiment["track"]) is not int or \
                experiment["track"] not in (1, 2) or experiment["cut"] not in (
                    "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP") or \
                experiment["transition"] not in ("idle", "pending", "blocked"):
            raise DiagnosticError("Invalid isolation experiment")
        if experiment["leaseDeadlineNs"] is not None:
            exact_signed_long(experiment["leaseDeadlineNs"])
        lease(experiment["leaseRemainingMs"])
        selected = tracks[experiment["track"] - 1]
        if exact_long(experiment["sequence"]) > exact_long(result["sequence"]) or \
                selected["experimentSequence"] != experiment["sequence"] or selected["experimentCut"] != experiment["cut"] or \
                selected["targetMode"] not in ("NORMAL", experiment["cut"]) or \
                selected["mode"] not in ("NORMAL", "UNKNOWN", experiment["cut"]) or \
                selected["transition"] != experiment["transition"] or \
                selected["leaseDeadlineNs"] != experiment["leaseDeadlineNs"] or \
                selected["leaseRemainingMs"] != experiment["leaseRemainingMs"] or \
                experiment["track"] == 1 and experiment["cut"] == "OUTPUT_DROP" or \
                experiment["track"] == 2 and experiment["cut"] == "DECODE_DROP" or \
                tracks[2 - experiment["track"]]["experimentSequence"] is not None:
            raise DiagnosticError("Mismatched isolation experiment")
    elif any(track["experimentSequence"] is not None for track in tracks):
        raise DiagnosticError("Missing isolation experiment")
    return result


async def inspect_live_isolation(address, output=sys.stdout):
    client, _ = await Client.connect_lan(address, required_capability="liveIsolationInspection")
    try:
        deadline = asyncio.get_running_loop().time() + 4
        while True:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                raise DiagnosticError("Isolation inspection timed out", code="STATE_UNAVAILABLE")
            try:
                result = await asyncio.wait_for(client.request("LIVE_ISOLATION_INSPECT"), remaining)
            except asyncio.TimeoutError as error:
                raise DiagnosticError("Isolation inspection timed out", code="STATE_UNAVAILABLE") from error
            if len(json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > 8192:
                raise DiagnosticError("Isolation inspection result exceeds 8192 UTF-8 bytes")
            if result == {"status": "pending"}:
                if asyncio.get_running_loop().time() >= deadline:
                    raise DiagnosticError("Isolation inspection timed out", code="STATE_UNAVAILABLE")
                await asyncio.sleep(min(0.1, deadline - asyncio.get_running_loop().time()))
                continue
            if result.get("status") == "error":
                code = result.get("code")
                if set(result) != {"status", "code"} or code not in (
                        "STATE_UNAVAILABLE", "SESSION_ENDED", "UNSUPPORTED", "INVALID_ARGUMENT"):
                    raise DiagnosticError("Invalid isolation inspection error")
                raise DiagnosticError("Isolation inspection unavailable: " + code, code=code)
            validate_isolation_inspection(result)
            print(json.dumps({"type": "live-isolation-inspection", **result},
                             separators=(",", ":")), file=output, flush=True)
            return
    finally:
        client.close()


async def collect_live_telemetry(address, duration, output=sys.stdout):
    client, _ = await Client.connect_lan(address, required_capability="liveTelemetry")
    try:
        inspect = await client.request("LIVE_INSPECT")
        session = inspect.get("session")
        if set(inspect) != {"session", "delivery", "receiver", "coverage"} or \
                exact_long(session) <= 0 or inspect.get("delivery") != "latest" or \
                inspect.get("receiver") not in ("available", "unsupported"):
            raise DiagnosticError("Invalid live telemetry inspection")
        coverage = inspect.get("coverage")
        if not isinstance(coverage, dict) or set(coverage) != {
                "telemetry", "liveSummaryV1", "cumulativeAudio", "cumulativeVideo", "diagnosticLogs"} or \
                coverage["telemetry"] is not True or any(
                    coverage[key] is not False for key in
                    ("liveSummaryV1", "cumulativeAudio", "cumulativeVideo", "diagnosticLogs")):
            raise DiagnosticError("Invalid live telemetry coverage")
        print(json.dumps({"type": "live-telemetry", "incomplete": True, **inspect},
                         separators=(",", ":")), file=output, flush=True)
        cursors = {"sender": 0, "receiver": 0}
        loop = asyncio.get_running_loop()
        deadline = loop.time() + duration
        while loop.time() < deadline:
            for role in ("sender", "receiver"):
                page = await client.request("LIVE_FETCH", {"session": session, "role": role,
                                                           "afterSeq": str(cursors[role])})
                cursors[role] = validate_live_telemetry(page, session, role, cursors[role])
                print(json.dumps({"type": "live-telemetry-batch", **page},
                                 separators=(",", ":")), file=output, flush=True)
            remaining = deadline - loop.time()
            if remaining > 0:
                await asyncio.sleep(min(1, remaining))
    finally:
        client.close()


def isolation_sender_evidence(event, session):
    record = event.get("record", {})
    if event.get("role") != "sender" or record.get("kind") != "LIVE_SUMMARY":
        return None
    video = record.get("data", {}).get("video")
    if not isinstance(video, dict) or not isinstance(video.get("stages"), dict):
        return None
    complete = video.get("partial") is False and video.get("concurrentGenerationChange") is False and \
        video.get("contentionDrops") == "0" and video.get("counterOverflow") == "0" and \
        not video.get("generationCoverageUnknown", False)
    def stage(name):
        value = video["stages"].get(name, "0" if complete else None)
        try:
            exact_long(value)
            return value
        except DiagnosticError:
            return None
    admitted, rejected = stage("queued"), stage("rejected")
    completed = int(admitted) + int(rejected) if admitted is not None and rejected is not None else None
    return {"type": "live-isolation-sender-evidence", "session": session,
            "generation": video.get("generation"), "recordSequence": record.get("seq"),
            "encodedUnits": stage("encoded"), "acceptedQueueOffers": admitted,
            "rejectedQueueOffers": rejected,
            "completedQueueOffers": str(completed) if completed is not None and completed <= MAX_INT64 else None,
            "wholeMessageSentUnits": stage("written"),
            "inFlightOffers": None, "offeredLoadCompleteness": "unknown",
            "sourceWindow": {key: video.get(key) for key in
                             ("baselineFromNs", "baselineThroughNs", "sampledFromNs", "sampledThroughNs")},
            "phaseAlignment": "unknown", "comparison": "unknown",
            "reason": "receiver windows, warmup, source content and offered load are not aligned"}


class LiveRecordAssembler:
    def __init__(self, session, role):
        self.session, self.role = session, role
        self.capture = self.clock = None
        self.after, self.sequence, self.offset = 0, None, 0
        self.total, self.data = None, bytearray()
        self.watermarks = None

    def accept_batch(self, result):
        if self.sequence is not None or result.get("status") != "available":
            raise DiagnosticError("Unexpected live record batch")
        page = dict(result)
        batch = page.pop("batch", None)
        page["status"] = "pending"
        self.accept(page)
        if not isinstance(batch, dict) or set(batch) != {
                "session", "captureId", "firstSeq", "lastSeq", "count", "rawBytes", "data"} or \
                batch["session"] != self.session or batch["captureId"] != self.capture:
            raise DiagnosticError("Live record batch identity mismatch")
        count, raw_size, encoded = batch["count"], batch["rawBytes"], batch["data"]
        if type(count) is not int or not 8 <= count <= 128 or \
                type(raw_size) is not int or not 1 <= raw_size <= 65536 or \
                not isinstance(encoded, str) or len(encoded) > 5464:
            raise DiagnosticError("Invalid live record batch bounds")
        try:
            compressed = base64.b64decode(encoded, validate=True)
            if len(compressed) > 4096 or base64.b64encode(compressed).decode("ascii") != encoded:
                raise ValueError("Invalid compression size")
            inflater = zlib.decompressobj()
            raw = inflater.decompress(compressed, raw_size + 1)
            if len(raw) != raw_size or not inflater.eof or inflater.unused_data or \
                    inflater.unconsumed_tail or not raw.endswith(b"\n"):
                raise ValueError("Invalid expanded size")
        except (binascii.Error, ValueError, zlib.error) as error:
            raise DiagnosticError("Invalid live record compression") from error
        lines = raw[:-1].split(b"\n", 128)
        if len(lines) != count or any(not 1 <= len(line) <= 12000 for line in lines):
            raise DiagnosticError("Invalid live record batch count")
        records = [strict_json(line) for line in lines]
        previous = self.after
        for record in records:
            sequence = exact_long(record.get("seq"))
            self.validate_record(record, sequence)
            if sequence <= previous:
                raise DiagnosticError("Invalid live record batch ordering")
            previous = sequence
        if records[0]["seq"] != batch["firstSeq"] or records[-1]["seq"] != batch["lastSeq"]:
            raise DiagnosticError("Invalid live record batch sequence")
        return [self.record_event(record, result["watermarks"]) for record in records]

    def validate_record(self, record, sequence):
        if record.get("role") != self.role or record.get("session") != self.session or \
                record.get("captureId") != self.capture or exact_long(record.get("seq")) != sequence or \
                not isinstance(record.get("kind"), str) or not isinstance(record.get("data"), dict):
            raise DiagnosticError("Live record identity mismatch")

    def record_event(self, record, watermarks):
        sequence = exact_long(record["seq"])
        gap = None if self.after == 0 else str(sequence - self.after - 1)
        self.after, self.sequence, self.offset, self.total = sequence, None, 0, None
        self.data.clear()
        return {"type": "live-record", "role": self.role, "record": record,
                "sequenceGap": gap, "watermarks": watermarks}

    def accept(self, result):
        status = result.get("status")
        if status == "error":
            code = result.get("code")
            if set(result) != {"status", "code"} or not isinstance(code, str) or \
                    not re.fullmatch(r"[A-Z_]{1,64}", code):
                raise DiagnosticError("Malformed live record error")
            raise DiagnosticError("Live record source rejected: " + code)
        if status == "pending" and set(result) == {"status"}:
            return None
        expected = {"status", "session", "captureId", "clockId", "watermarks"}
        if status == "available":
            expected.add("chunk")
        elif status not in ("pending", "ended") or self.sequence is not None:
            raise DiagnosticError("Malformed live record status")
        if set(result) != expected or result["session"] != self.session:
            raise DiagnosticError("Live record source identity mismatch")
        capture, clock = result["captureId"], result["clockId"]
        if not all(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", value)
                   for value in (capture, clock)) or \
                self.capture is not None and (capture, clock) != (self.capture, self.clock):
            raise DiagnosticError("Live record capture changed")
        try:
            live_source_loss(result["watermarks"])
        except LiveFailure as error:
            raise DiagnosticError("Invalid live record loss watermarks") from error
        self.capture, self.clock = capture, clock
        if status in ("pending", "ended"):
            return None
        chunk = result["chunk"]
        if not isinstance(chunk, dict) or set(chunk) != {
                "session", "captureId", "seq", "offset", "total", "data"} or \
                chunk["session"] != self.session or chunk["captureId"] != capture:
            raise DiagnosticError("Live record chunk identity mismatch")
        sequence = exact_long(chunk["seq"])
        offset, total, encoded = chunk["offset"], chunk["total"], chunk["data"]
        if type(offset) is not int or type(total) is not int or not 1 <= total <= 12000 or \
                offset != self.offset or sequence <= self.after or \
                self.sequence is not None and sequence != self.sequence or \
                self.total is not None and total != self.total or not isinstance(encoded, str) or \
                len(encoded) > 2732:
            raise DiagnosticError("Invalid or reordered live record chunk")
        try:
            data = base64.b64decode(encoded, validate=True)
        except (binascii.Error, ValueError) as error:
            raise DiagnosticError("Invalid live record encoding") from error
        if base64.b64encode(data).decode("ascii") != encoded or \
                len(data) != min(2048, total - offset):
            raise DiagnosticError("Invalid live record chunk length")
        self.sequence, self.total = sequence, total
        self.data.extend(data)
        self.offset += len(data)
        if self.offset < total:
            return None
        record = strict_json(bytes(self.data))
        self.validate_record(record, sequence)
        return self.record_event(record, result["watermarks"])


async def collect_live_records(address, duration, output=sys.stdout, wait=180, video_cut=None, audio_cut=None):
    if video_cut is not None and audio_cut is not None:
        raise DiagnosticError("Only one track may be isolated")
    cut = audio_cut if audio_cut is not None else video_cut
    track = 2 if audio_cut is not None else 1
    client, _ = await Client.connect_lan(address, required_capability="liveRecordProxy")
    sources = {}
    announced = set()
    pending_requests = set()
    tail_status = {}
    session = None
    end_reason = "error"
    try:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + wait
        arm = await client.request("LIVE_ARM", {"waitMs": int(wait * 1000)})
        if set(arm) != {"status"} or arm["status"] not in ("armed", "current"):
            raise DiagnosticError("Invalid live arm response")
        print(json.dumps({"type": "live-records-waiting", "waitSeconds": wait,
                          "senderPrearmed": arm["status"] == "armed"},
                         separators=(",", ":")), file=output, flush=True)
        while True:
            try:
                inspect = await client.request("LIVE_INSPECT")
                break
            except DiagnosticError as error:
                if error.code != "SESSION_ENDED":
                    raise
                if arm["status"] == "current":
                    raise DiagnosticError("Current cast ended before live attachment")
                remaining = deadline - loop.time()
                if remaining <= 0:
                    raise DiagnosticError("No admitted cast before collection deadline")
                await asyncio.sleep(min(1, remaining))
        session = inspect.get("session")
        if exact_long(session) <= 0:
            raise DiagnosticError("Invalid live record session")
        print(json.dumps({"type": "live-records", "session": session,
                          "senderPrearmed": arm["status"] == "armed",
                          "tailUnknown": True}, separators=(",", ":")), file=output, flush=True)
        deadline = loop.time() + duration
        experiment_start = loop.time()
        cut_requested = cut_complete = cut_effective = normal_requested = normal_complete = False
        cut_requested_at = None
        initial_normal_confirmed = False
        mode_sequence = 1
        cut_sequence = None
        next_mode_poll = experiment_start
        tail_deadline = None

        async def request_mode(sequence, cut):
            nonlocal tail_deadline, deadline
            try:
                result = await client.request("LIVE_SET_MODE", {
                    "session": session, "sequence": str(sequence), "track": track, "cut": cut})
            except DiagnosticError as error:
                if error.code not in ("BUSY", "SESSION_ENDED"):
                    raise
                result = {"status": "error", "code": error.code, "pending": True}
            if result.get("code") == "SESSION_ENDED" and tail_deadline is None:
                tail_deadline = loop.time() + 10
                deadline = tail_deadline
            return result

        sources = {role: LiveRecordAssembler(session, role) for role in ("sender", "receiver")}
        last_contact = {role: loop.time() for role in sources}
        receiver_start = None
        next_request_at = loop.time()
        if cut is not None:
            print(json.dumps({"type": "live-isolation-phase", "phase": "A1", "mode": "UNKNOWN",
                              "effective": False,
                              "session": session, "comparison": "unknown",
                              "reason": "initial receiver mode and matched source load are not established"},
                             separators=(",", ":")), file=output, flush=True)
        while loop.time() < deadline:
            now = loop.time()
            if cut is not None and tail_deadline is None:
                if not initial_normal_confirmed and not cut_requested and now >= next_mode_poll:
                    initial_mode = await request_mode(mode_sequence, "NORMAL")
                    if initial_mode.get("code") == "STALE_SEQUENCE" and initial_mode.get("nextSequence") is not None:
                        mode_sequence = exact_long(initial_mode["nextSequence"])
                    initial_normal_confirmed = initial_mode.get("status") == "accepted" and \
                        initial_mode.get("effectiveMode") == "NORMAL" and \
                        initial_mode.get("pending") is False and \
                        (initial_mode.get("metrics", {}).get("normalRecoveryConfirmed") is True or
                         initial_mode.get("metrics", {}).get("normalOutputReady") is True)
                    next_mode_poll = loop.time() + .25
                    if initial_normal_confirmed:
                        print(json.dumps({"type": "live-isolation-phase", "phase": "A1", "mode": "NORMAL",
                                          "effective": True, "session": session, "comparison": "unknown",
                                          "reason": "warmup and unmatched offered load excluded from comparison"},
                                         separators=(",", ":")), file=output, flush=True)
                cut_at = experiment_start + duration / 3
                normal_at = experiment_start + duration * 2 / 3
                if tail_deadline is None and now >= cut_at and not cut_requested and initial_normal_confirmed:
                    mode_sequence += 1
                    cut_requested = True
                    cut_requested_at = loop.time()
                    next_mode_poll = now
                if tail_deadline is None and cut_requested and not normal_requested and now >= next_mode_poll:
                    mode_result = await request_mode(mode_sequence, cut)
                    print(json.dumps({"type": "live-isolation", "phase": "B", "session": session,
                                      "sequence": str(mode_sequence), "track": track, "cut": cut,
                                      "result": mode_result, "comparison": "unknown"},
                                     separators=(",", ":")), file=output, flush=True)
                    cut_stale = mode_result.get("code") == "STALE_SEQUENCE"
                    if cut_stale and mode_result.get("nextSequence") is not None:
                        mode_sequence = exact_long(mode_result["nextSequence"])
                    next_mode_poll = loop.time() + .25
                    if cut_stale:
                        next_mode_poll = loop.time()
                    was_complete = cut_complete
                    if mode_result.get("pending") is not True and not cut_stale and \
                            mode_result.get("status") != "error":
                        cut_complete = True
                    if mode_result.get("pending") is False and mode_result.get("status") == "accepted" and \
                            mode_result.get("effectiveMode") == cut:
                        cut_effective = True
                    if cut_complete and not was_complete:
                        effective = mode_result.get("effectiveMode") == cut
                        print(json.dumps({"type": "live-isolation-phase", "phase": "B",
                                          "mode": mode_result.get("effectiveMode", "UNKNOWN"),
                                          "requestedMode": cut, "effective": effective,
                                          "session": session,
                                          "comparison": "unknown",
                                          "reason": "transition warmup and matched-load proof are unavailable"
                                          if effective else "cut did not become effective or was unsupported"},
                                         separators=(",", ":")), file=output, flush=True)
                    elif cut_complete and mode_result.get("pending") is not True and \
                            mode_result.get("status") != "error" and \
                            mode_result.get("effectiveMode") != cut:
                        print(json.dumps({"type": "live-isolation-phase", "phase": "B",
                                          "mode": mode_result.get("effectiveMode", "UNKNOWN"),
                                          "effective": False, "session": session, "comparison": "unknown",
                                          "reason": "cut expired, was blocked, or is no longer effective"},
                                         separators=(",", ":")), file=output, flush=True)
                        normal_at = loop.time()
                restore_at = min(normal_at, cut_requested_at + 20) if cut_requested_at is not None else normal_at
                if tail_deadline is None and cut_requested and loop.time() >= restore_at and not normal_requested:
                    cut_sequence = mode_sequence
                    mode_sequence += 1
                    normal_requested = True
                    next_mode_poll = now
                if tail_deadline is None and normal_requested and not normal_complete and loop.time() >= next_mode_poll:
                    mode_result = await request_mode(mode_sequence, "NORMAL")
                    # Only sender rejection is synthesized as pending; receiver BUSY has
                    # already advanced the sender cache and must retry this NORMAL instead.
                    if mode_result.get("code") == "BUSY" and mode_result.get("pending") is True and \
                            tail_deadline is None:
                        outstanding = await request_mode(cut_sequence, cut)
                        if outstanding.get("status") == "accepted" and \
                                outstanding.get("pending") is False and outstanding.get("effectiveMode") == cut:
                            cut_effective = True
                            print(json.dumps({"type": "live-isolation", "phase": "B", "session": session,
                                              "sequence": str(cut_sequence), "track": track, "cut": cut,
                                              "result": outstanding, "comparison": "unknown"},
                                             separators=(",", ":")), file=output, flush=True)
                        if outstanding.get("code") == "STALE_SEQUENCE" and outstanding.get("nextSequence") is not None:
                            mode_sequence = max(mode_sequence, exact_long(outstanding["nextSequence"]))
                    print(json.dumps({"type": "live-isolation", "phase": "A2", "session": session,
                                      "sequence": str(mode_sequence), "track": track, "cut": "NORMAL",
                                      "result": mode_result, "comparison": "unknown"},
                                     separators=(",", ":")), file=output, flush=True)
                    normal_stale = mode_result.get("code") == "STALE_SEQUENCE"
                    if normal_stale and mode_result.get("nextSequence") is not None:
                        mode_sequence = exact_long(mode_result["nextSequence"])
                    next_mode_poll = loop.time() + .25
                    if normal_stale:
                        next_mode_poll = loop.time()
                    normal_complete = cut_effective and mode_result.get("status") == "accepted" and \
                        mode_result.get("pending") is False and not normal_stale and \
                        mode_result.get("effectiveMode") == "NORMAL" and \
                        mode_result.get("metrics", {}).get("normalRecoveryConfirmed") is True
                    if normal_complete:
                        print(json.dumps({"type": "live-isolation-phase", "phase": "A2",
                                          "mode": mode_result.get("effectiveMode", "UNKNOWN"),
                                          "effective": mode_result.get("effectiveMode") == "NORMAL",
                                          "session": session,
                                          "comparison": "unknown",
                                          "reason": "transition warmup and matched-load proof are unavailable"},
                                         separators=(",", ":")), file=output, flush=True)
            had_available = False
            for role, source in sources.items():
                if role in tail_status:
                    continue
                pause = max(0, next_request_at - loop.time())
                if pause > 0:
                    await asyncio.sleep(pause)
                # Count network time toward the 16-request/s pace, rather than adding a delay to every round trip.
                next_request_at = loop.time() + .0625
                pending_requests.add(role)
                try:
                    result = await client.request("LIVE_RECORD_FETCH", {
                        "session": session, "role": role, "afterSeq": str(source.after),
                        "sequence": None if source.sequence is None else str(source.sequence),
                        "offset": source.offset})
                except DiagnosticError as error:
                    if error.code is not None:
                        pending_requests.discard(role)
                    if error.code == "BUSY":
                        if loop.time() - last_contact[role] > 10:
                            raise DiagnosticError(role + " live record source timed out")
                        continue
                    if error.code in ("TAIL_TRUNCATED", "TAIL_TIMEOUT", "TAIL_TRANSPORT_FAILED"):
                        tail_status[role] = {"TAIL_TRUNCATED": "truncated", "TAIL_TIMEOUT": "timeout",
                                             "TAIL_TRANSPORT_FAILED": "transport_failed"}[error.code]
                        if tail_deadline is None:
                            tail_deadline = loop.time() + 10
                            deadline = tail_deadline
                        continue
                    raise
                pending_requests.discard(role)
                tail_state = result.pop("tailState", None)
                if tail_state not in (None, "draining"):
                    raise DiagnosticError("Invalid live tail state")
                if tail_state == "draining" and tail_deadline is None:
                    tail_deadline = loop.time() + 10
                    deadline = tail_deadline
                coverage = None
                if role == "receiver":
                    coverage = result.pop("startCoverage", None)
                    if coverage not in ("prearmed", "late") or \
                            receiver_start is not None and coverage != receiver_start:
                        raise DiagnosticError("Invalid receiver startup coverage")
                    receiver_start = coverage
                skipped = result.pop("selectionSkipped", None)
                skipped_range = None
                if skipped is not None:
                    count = exact_long(skipped)
                    chunk = result.get("chunk")
                    batch = result.get("batch")
                    if count <= 0 or result.get("status") != "available" or source.sequence is not None or \
                            source.offset != 0 or not isinstance(chunk, dict) and not isinstance(batch, dict):
                        raise DiagnosticError("Invalid live record selection")
                    sequence = exact_long(batch.get("firstSeq") if isinstance(batch, dict) else chunk.get("seq"))
                    gap = sequence - source.after - 1
                    if count > gap:
                        raise DiagnosticError("Invalid live record selection")
                    skipped_range = {"type": "live-records-skipped", "role": role, "session": session,
                                     "firstSeq": str(source.after + 1), "lastSeq": str(sequence - 1),
                                     "retainedSkipped": skipped, "rangeCount": str(gap),
                                     "reason": "summary_priority"}
                if "batch" in result:
                    records = source.accept_batch(result)
                else:
                    record = source.accept(result)
                    records = [] if record is None else [record]
                if "watermarks" in result:
                    source.watermarks = result["watermarks"]
                had_available = had_available or result.get("status") == "available"
                if result.get("status") == "ended":
                    tail_status[role] = "drained"
                    if tail_deadline is None:
                        tail_deadline = loop.time() + 10
                        deadline = tail_deadline
                if "watermarks" in result:
                    last_contact[role] = loop.time()
                    pending_requests.discard(role)
                    if role not in announced:
                        print(json.dumps({"type": "live-record-source", "role": role, "session": session,
                                          "captureId": source.capture, "clockId": source.clock,
                                          **({"startCoverage": coverage} if role == "receiver" else {}),
                                          "watermarks": result["watermarks"]},
                                         separators=(",", ":")), file=output, flush=True)
                        announced.add(role)
                else:
                    pending_requests.add(role)
                if skipped_range is not None:
                    print(json.dumps(skipped_range, separators=(",", ":")), file=output, flush=True)
                if loop.time() - last_contact[role] > 10:
                    raise DiagnosticError(role + " live record source timed out")
                for record in records:
                    print(json.dumps(record, separators=(",", ":")), file=output, flush=True)
                    if video_cut is not None:
                        evidence = isolation_sender_evidence(record, session)
                        if evidence is not None:
                            print(json.dumps(evidence, separators=(",", ":")), file=output, flush=True)
            if len(tail_status) == len(sources):
                end_reason = "session_ended"
                break
            remaining = deadline - loop.time()
            if remaining > 0 and not had_available:
                await asyncio.sleep(min(.25, remaining))
        if announced != set(sources):
            raise DiagnosticError("Live record source unavailable: " +
                                  ", ".join(sorted(set(sources) - announced)))
        if tail_deadline is not None and end_reason != "session_ended":
            for role in sources:
                tail_status.setdefault(role, "timeout")
            end_reason = "session_ended"
        elif end_reason != "session_ended":
            end_reason = "duration"
    except DiagnosticError as error:
        if session is not None and error.code == "SESSION_ENDED":
            end_reason = "session_ended"
            for role in sources:
                tail_status.setdefault(role, "fenced")
        else:
            raise
    finally:
        client.close()
        if session is not None:
            print(json.dumps({"type": "live-records-ended", "session": session, "reason": end_reason,
                              "tailUnknown": True,
                              "tailStatus": {role: tail_status.get(role, "unknown") for role in sources},
                              "sourceWatermarks": {role: source.watermarks for role, source in sources.items()},
                              "pendingRequests": sorted(pending_requests),
                              "unannouncedSources": sorted(set(sources) - announced),
                              "partialRecords": {role: {"seq": str(source.sequence), "bytes": source.offset,
                                                        "total": source.total}
                                                 for role, source in sources.items() if source.sequence is not None},
                              "afterSeq": {role: str(source.after) for role, source in sources.items()}},
                             separators=(",", ":")), file=output, flush=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sender", type=endpoint, help="sender host:port")
    parser.add_argument("--sender-flags", type=parse_flags)
    parser.add_argument("--receiver-flags", type=parse_flags,
                        help="Explicit receiver groups; startup work tracing requires audio.timing,audio.timing.work")
    parser.add_argument("--duration", type=int, default=180, help="seconds, 1..180")
    parser.add_argument("--wait", type=int,
                        help="live-records: seconds to wait for an admitted cast, 1..600 (default 180)")
    parser.add_argument("--output", type=Path, help="local evidence directory")
    parser.add_argument("--discover-sender", type=discovery_ipv4, metavar="LAN_OR_VPN_IPV4")
    parser.add_argument("--discover-seconds", type=int, default=5)
    parser.add_argument("--lan", action="store_true", help="accept unauthenticated plaintext on a trusted LAN or VPN")
    parser.add_argument("--live", action="store_true",
                        help="draft-13 current-cast summaries, never next-cast diagnostics (default off)")
    parser.add_argument("--live-telemetry", action="store_true",
                        help="current-cast lossy telemetry to stdout; requires liveTelemetry:1, not pairedNextCast; not live-summary v1")
    parser.add_argument("--live-records", action="store_true",
                        help="wait for a cast, then collect records; requires liveRecordProxy:1 and LIVE_ARM, not pairedNextCast")
    parser.add_argument("--inspect-isolation", action="store_true",
                        help="read current isolation state without arming or creating a capture")
    cuts = parser.add_mutually_exclusive_group()
    cuts.add_argument("--video-cut", choices=("RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP"),
                      help="run a live-records NORMAL/cut/NORMAL video isolation experiment")
    cuts.add_argument("--audio-cut", choices=("RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP"),
                      help="run a live-records NORMAL/cut/NORMAL audio isolation experiment")
    parser.add_argument("--expected-identity", type=Path,
                        help="private JSON identity independently confirmed on both Android test phones")
    parser.add_argument("--confirmed-test-pair", action="store_true",
                        help="acknowledge independent current identity confirmation on both test phones")
    options = parser.parse_args(argv)
    if options.inspect_isolation:
        if not options.sender or not options.lan or options.live or options.live_telemetry or \
                options.live_records or options.discover_sender or options.output or options.wait is not None or \
                options.sender_flags or options.receiver_flags or options.video_cut or options.audio_cut or \
                options.expected_identity or options.confirmed_test_pair:
            parser.error("--inspect-isolation requires only --sender and --lan")
        print("WARNING: unauthenticated plaintext; stdout may contain sensitive metadata.", file=sys.stderr)
        try:
            asyncio.run(inspect_live_isolation(options.sender))
            return 0
        except (DiagnosticError, OSError, asyncio.TimeoutError) as error:
            print("Isolation inspection unavailable: " + str(error), file=sys.stderr)
            return 1
        except KeyboardInterrupt:
            return 130
    if options.live_records:
        wait = 180 if options.wait is None else options.wait
        if options.live_telemetry or options.live or options.discover_sender or options.output or \
                options.sender_flags or options.receiver_flags or options.expected_identity or options.confirmed_test_pair:
            parser.error("Live records requires --sender and --lan, with no other capture options")
        if not options.sender or not options.lan or not 1 <= options.duration <= 180 or not 1 <= wait <= 600:
            parser.error("Live records requires --sender, --lan, duration 1..180 and wait 1..600")
        print("WARNING: unauthenticated plaintext; stdout may contain sensitive diagnostic metadata. "
              "Late-attach and tail coverage are incomplete.", file=sys.stderr)
        try:
            if (options.video_cut is not None or options.audio_cut is not None) and options.duration < 3:
                parser.error("--video-cut or --audio-cut requires --duration of at least 3 seconds")
            asyncio.run(collect_live_records(options.sender, options.duration, wait=wait,
                                             video_cut=options.video_cut, audio_cut=options.audio_cut))
            return 0
        except (DiagnosticError, OSError, asyncio.TimeoutError) as error:
            print("Live records unavailable: " + str(error), file=sys.stderr)
            return 1
        except KeyboardInterrupt:
            return 130
    if options.wait is not None:
        parser.error("--wait requires --live-records")
    if options.video_cut is not None:
        parser.error("--video-cut requires --live-records")
    if options.audio_cut is not None:
        parser.error("--audio-cut requires --live-records")
    if options.live_telemetry:
        if options.live or options.discover_sender or options.output or options.sender_flags or \
                options.receiver_flags or options.expected_identity or options.confirmed_test_pair:
            parser.error("Live telemetry requires --sender and --lan, with no other capture options")
        if not options.sender or not options.lan or not 1 <= options.duration <= 180:
            parser.error("Live telemetry requires --sender, --lan and duration 1..180")
        print("WARNING: unauthenticated plaintext; output is incomplete telemetry, not live-summary v1. "
              "Stdout may contain sensitive metadata.", file=sys.stderr)
        try:
            asyncio.run(collect_live_telemetry(options.sender, options.duration))
            return 0
        except (DiagnosticError, OSError, asyncio.TimeoutError) as error:
            print("Live telemetry unavailable: " + str(error), file=sys.stderr)
            return 1
        except KeyboardInterrupt:
            return 130
    if options.live:
        if options.sender_flags is not None or options.receiver_flags is not None:
            parser.error("Live summaries do not select legacy trace groups")
        if not options.lan:
            parser.error("Live mode requires explicit --lan")
        if options.discover_sender:
            if options.sender or options.output:
                parser.error("Discovery is separate from capture")
        elif not options.sender or not options.output:
            parser.error("Live capture requires --sender and --output")
        if not 1 <= options.duration <= 180:
            parser.error("Invalid duration")
        return live_main(options)
    if options.expected_identity is not None or options.confirmed_test_pair:
        parser.error("Test identity options require --live")
    if not 1 <= options.duration <= 180 or not 1 <= options.discover_seconds <= 30:
        parser.error("Invalid duration or discovery window")
    if options.discover_sender:
        if options.sender or options.output:
            parser.error("Discovery is separate from capture")
    elif not options.sender or not options.output or not options.lan:
        parser.error("Capture requires --sender, --output and explicit --lan")
    try:
        if options.discover_sender:
            asyncio.run(discover_sender(options.discover_sender, options.discover_seconds))
        else:
            print("WARNING: diagnostics is plaintext and unauthenticated; use a trusted LAN or VPN.", file=sys.stderr)
            options.output.mkdir(parents=True, exist_ok=True)
            asyncio.run(collect_pair(options.sender, options.sender_flags, options.receiver_flags,
                                     options.duration, options.output / "paired.jsonl"))
    except KeyboardInterrupt:
        print("Capture interrupted; partial evidence retained.", file=sys.stderr)
        return 130
    except (DiagnosticError, OSError, TimeoutError) as error:
        detail = str(error) if isinstance(error, DiagnosticError) else type(error).__name__
        print("Capture failed: " + detail + ". Partial evidence retained.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
