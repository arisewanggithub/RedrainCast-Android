#!/usr/bin/env python3
"""Socket-free Android live-summary fixtures; no event loop, device, or shared fixtures."""
import asyncio
import copy
import importlib.util
import io
import json
from pathlib import Path
import socket
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("live_collector", ROOT / "collect-diagnostics.py")
C = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(C)
NETWORK_SPEC = importlib.util.spec_from_file_location(
    "live_test_network", ROOT / "live_summary_test_network.py")
N = importlib.util.module_from_spec(NETWORK_SPEC)
NETWORK_SPEC.loader.exec_module(N)
TEST_SPEC = importlib.util.spec_from_file_location("android_pair_test", ROOT / "collect-android-live-test.py")
T = importlib.util.module_from_spec(TEST_SPEC)
TEST_SPEC.loader.exec_module(T)


def run(coroutine):
    """All test awaitables complete immediately, without constructing an OS event loop."""
    try:
        coroutine.send(None)
    except StopIteration as result:
        return result.value
    finally:
        coroutine.close()
    raise AssertionError("Fixture attempted asynchronous scheduling or real I/O")


async def immediate(awaitable, timeout):
    if timeout <= 0:
        raise AssertionError("Invalid local timeout")
    return await awaitable


class Clock:
    def __init__(self):
        self.time = 0
        self.checked = C.LiveClock(lambda: self.time)


class Reader:
    def __init__(self, clock):
        self.data = bytearray()
        self.clock = clock
        self.at = None
        self.complete_at = None
        self.fail = None
        self.calls = 0

    async def read(self, size):
        assert size == 1
        self.calls += 1
        if self.at is not None:
            self.clock.time = self.at
        if self.fail:
            raise self.fail
        if not self.data:
            return b""
        byte = bytes(self.data[:1])
        del self.data[:1]
        if not self.data and self.complete_at is not None:
            self.clock.time = self.complete_at
        return byte


class Writer:
    def __init__(self, reader, response):
        self.reader, self.response = reader, response
        self.requests = []
        self.closed = False
        self.drain_at = None
        self.fail = None

    def write(self, data):
        assert data.endswith(b"\n") and b"\r\n" not in data
        self.requests.append(json.loads(data))
        value = self.response(self.requests[-1])
        self.reader.data.extend(value if isinstance(value, bytes) else C.live_encode(value) + b"\n")

    async def drain(self):
        if self.drain_at is not None:
            self.reader.clock.time = self.drain_at
        if self.fail:
            raise self.fail

    def close(self):
        self.closed = True


def cast_identity():
    return dict(session="9", peer=dict(senderClockId="cs", senderCastId="a" * 32,
                receiverClockId="cr", receiverCastId="receiver_admission"))


def binding():
    return dict(pairId="p", captureEpoch="7", state="active",
                sender=dict(session="9", captureId="s", clockId="cs"),
                receiver=dict(session="9", captureId="r", clockId="cr"),
                trackApplicability=dict(video="enabled", audio="enabled"), leaseMs=60000,
                identity=cast_identity())


def loss(published="0", oldest="0", latest="0"):
    return ["live1", published, oldest, latest, "0",
            [["0", None, None] for _ in range(5)],
            [["0", None, None, False] for _ in range(3)]]


def terminal(role="receiver", seq="2", pending=None, tail=True):
    return dict(captureId="r" if role == "receiver" else "s", seq=seq, monoNs="-9",
                kind="diagnostic_stopped", data=dict(reason="requested",
                pendingProducers=pending, tailTruncated=tail), role=role, session="9")


def summary(role="receiver", seq="1", final=True):
    data = dict(schema="live_summary_v1", startedNs="-30", sampledAtNs="-10", final=final,
                video=None, audio=None, queue=None, videoProducersPending="0",
                videoTailUnknown=False, audioCoverage="unavailable", audioTailUnknown=True,
                nativeTailUnknown=True, admissionDrops=None)
    if final:
        data.update(audioStopNs="-10", audioFenceAcknowledged=None)
    return dict(captureId="r" if role == "receiver" else "s", seq=seq, monoNs="-10",
                kind="LIVE_SUMMARY", data=data, role=role, session="9")


def audio():
    return dict(producer="a", epoch="1", generation=1, sampleId="2", sampleRate=48000,
                mode="playback_output", fromNs="200", toNs="480", baselineNs="200",
                partial=True, missedSamples="0", silenceFrames="0", silenceEpisodes="0",
                discardedFrames="0", zeroWrites="0", nativeAvailable=True, nativeReadNs="470",
                nativeBaselineNs="210", nativeFromNs="210", nativeToNs="470",
                nativeUnderruns="1", nativeResetsObserved="0", attachGap=True, nativeAttachGap=True)


def video():
    return dict(generation=1, baselineFromNs="110", baselineThroughNs="120",
                sampledFromNs="490", sampledThroughNs="500", partial=False,
                previousGenerationTailUnknown=False, replacements="0",
                unsampledEarlierGenerationUnknown=False, concurrentGenerationChange=False,
                contentionDrops="0", counterOverflow="0", stages=dict(decoded="3", rendered="2"))


def queue_entry(status="available"):
    return dict(status=status, generation=1, observedAtNs="-10", ageNs=None, requestId="1",
                entries=1, entryUnit="packets", bytes=None, oldestAtNs=None,
                maxEntries=64, maxBytes=65536)


def envelope(record):
    role = record["role"]
    return dict(role=role, session="9", captureId=record["captureId"],
                clockId="cr" if role == "receiver" else "cs", record=record)


def page(records=(), state="active", confirmed=()):
    result = dict(pairId="p", captureEpoch="7", state=state,
                  trackApplicability=dict(video="enabled", audio="enabled"), roles={}, records=[])
    for role in C.LIVE_ROLES:
        result["roles"][role] = dict(binding()[role], nextAfterSeq="0", hasMore=False,
            terminalConfirmed=None, terminal=None, pendingProducers=None, tailTruncated=None,
            sourceLoss=None, proxyLoss=dict(intake=None, forced=None, retention=None))
    for record in records:
        result["records"].append(envelope(record))
        result["roles"][record["role"]]["nextAfterSeq"] = record["seq"]
    for role in confirmed:
        source = result["roles"][role]
        actual = next(record for record in records
                      if record["role"] == role and record["kind"] == "diagnostic_stopped")
        source.update(terminalConfirmed=True, terminal=dict(seq=actual["seq"], kind="diagnostic_stopped"),
                      pendingProducers=actual["data"]["pendingProducers"],
                      tailTruncated=actual["data"]["tailTruncated"],
                      sourceLoss=loss(actual["seq"], actual["seq"], actual["seq"]))
    return result


def response(request, result=None, error=None):
    base = dict(v=2, id=request["id"], op=request["op"], ok=error is None)
    if error:
        base["error"] = dict(code=error, message=error)
    else:
        base["result"] = result
    return base


def server(request):
    op = request["op"]
    if op == "HELLO":
        result = dict(access="lan", clockId="cs", liveSummary=1, delivery="fetch", testIdentity=1)
    elif op == "INSPECT":
        result = cast_identity()
    elif op == "ATTACH":
        result = binding()
    elif op == "STOP":
        result = dict(pairId="p", captureEpoch="7", state="draining", terminal=None,
                      receiverTerminalConfirmed=None, pendingProducers=None, tailTruncated=None)
    elif op in ("RENEW", "STATUS"):
        result = dict(pairId="p", captureEpoch="7", state="active", leaseMs=60000)
    elif op == "PING":
        result = dict(alive=True)
    else:
        result = page()
    return response(request, result)


def client(responder=server, negotiated=True):
    clock = Clock()
    reader = Reader(clock)
    writer = Writer(reader, responder)
    result = C.LiveClient(reader, writer, clock.checked, immediate)
    if negotiated:
        result.negotiated, result.binding = True, binding()
        result.sender_clock_id = "cs"
    return result, clock, reader, writer


class MemoryOutput:
    def __init__(self, fail_at=None):
        self.values = []
        self.fail_at = fail_at

    def append(self, value):
        if self.fail_at == len(self.values):
            raise C.LiveFailure("write")
        self.values.append(value)


class Fixtures(unittest.TestCase):
    def setUp(self):
        # Even an accidental production transport invocation cannot construct a socket.
        self.socket_guard = patch.object(socket, "socket", side_effect=AssertionError("Real socket forbidden"))
        self.connect_guard = patch.object(asyncio, "open_connection",
                                         side_effect=AssertionError("Real connection forbidden"))
        self.original_interface_identity = N._windows_interface_identity
        self.interface_guard = patch.object(N, "_windows_interface_identity", return_value=12345)
        self.socket_guard.start()
        self.connect_guard.start()
        self.interface_guard.start()
        self.addCleanup(self.socket_guard.stop)
        self.addCleanup(self.connect_guard.stop)
        self.addCleanup(self.interface_guard.stop)

    def assertProtocol(self, function, *args):
        with self.assertRaises(C.LiveFailure) as error:
            function(*args)
        self.assertEqual(error.exception.code, "protocol")

    def test_canonical_signed_and_unsigned(self):
        for value in ("-9223372036854775808", "-30", "0", "9223372036854775807"):
            self.assertEqual(C.live_number(value, signed=True), int(value))
        for value in ("-0", "+1", "01", "9223372036854775808", "-9223372036854775809", 1, True):
            self.assertProtocol(C.live_number, value)
        self.assertProtocol(C.live_number, "0", True)

    def test_json_strict_and_depth(self):
        for data in (b'{"x":1,"x":2}', b'{"x":NaN}', b'{"x":1e999}', b'{}{}',
                     b'{"x":"\xff"}', b'[]', b'{"x":Infinity}'):
            self.assertProtocol(C.live_json, data)
        self.assertEqual(C.live_json(b'{} \t'), {})
        value = {}
        for _ in range(10):
            value = {"x": value}
        C.live_json(C.live_encode(value))
        self.assertProtocol(C.live_json, C.live_encode({"x": value}))
        self.assertProtocol(C.live_json, b" " * 16385)

    def test_live_discovery_exact_reply_and_unknown_old_protocol(self):
        nonce = "0123456789abcdef0123456789abcdef"
        reply = dict(protocol=C.LIVE_DISCOVERY_PROTOCOL, version=1, nonce=nonce,
                     diagnostic=dict(version=2, port=43211, access="lan"), liveSummary=dict(version=1))
        self.assertEqual(C.live_discovery_reply(C.live_encode(reply), nonce, "192.168.1.2"),
                         ("192.168.1.2", 43211))
        for mutate in (lambda v: v.update(protocol=C.ENDPOINT_QUERY_PROTOCOL),
                       lambda v: v.update(nonce="f" * 32),
                       lambda v: v.update(host="redirect"),
                       lambda v: v["diagnostic"].update(port=True),
                       lambda v: v["diagnostic"].update(host="redirect"),
                       lambda v: v["liveSummary"].update(version=2)):
            invalid = copy.deepcopy(reply)
            mutate(invalid)
            self.assertProtocol(C.live_discovery_reply, C.live_encode(invalid), nonce, "192.168.1.2")
        self.assertProtocol(C.live_discovery_reply, C.live_encode(reply).ljust(257), nonce, "192.168.1.2")
        with self.assertRaises(C.LiveFailure) as error:
            run(C.discover_live_sender("192.168.1.2"))
        self.assertEqual(error.exception.code, "wire_not_authorized")

    def test_watermark_empty_evicted_unknown(self):
        values = [loss(), loss("5"), loss(None, None, None)]
        values[1][6][0] = ["5", "1", "5", True]
        for value in values:
            C.live_source_loss(value)
        C.live_source_loss(None)
        unknown = loss("2", None, None)
        unknown[4] = None
        unknown[5][0] = [None, "-30", "-10"]
        unknown[6][0] = [None, "1", "2", False]
        C.live_source_loss(unknown)
        for published, oldest, latest in (("0", None, None), ("2", "1", None),
                                          ("2", "1", "3"), ("2", "0", "1")):
            self.assertProtocol(C.live_source_loss, loss(published, oldest, latest))
        legacy = loss()
        legacy[0] = "compact1"
        self.assertProtocol(C.live_source_loss, legacy)

    def test_loss_bounds_counts_and_overflow(self):
        for detail in ([None, "1", None, False], ["0", "1", "1", False],
                       ["2", "1", "3", True], [None, "1", "2", True]):
            value = loss("5", "1", "5")
            value[6][0] = detail
            self.assertProtocol(C.live_source_loss, value)
        value = loss()
        value[4] = None
        value[5][0] = [str(C.MAX_INT64), None, None]
        value[5][1] = ["1", "-1", "0"]
        C.live_source_loss(value)
        value[4] = "0"
        self.assertProtocol(C.live_source_loss, value)
        self.assertProtocol(C.live_proxy_loss, dict(intake=None, forced=None, retention=None, extra=None))

    def test_nested_audio_queue_video_and_disabled(self):
        record = summary()
        record["data"].update(audio=audio(), video=video(),
                              queue=dict(video=queue_entry(), audio=dict(status="unavailable")),
                              audioCoverage="delta")
        C.live_source(record, "receiver", binding()["receiver"], binding()["trackApplicability"])
        for mutate in (lambda v: v["data"]["video"]["stages"].update(physical_display="0"),
                       lambda v: v["data"]["audio"].update(nativeAvailable=False),
                       lambda v: v["data"]["audio"].update(mode="virtual_discard"),
                       lambda v: v["data"]["queue"]["video"].update(ageNs="5000000000"),
                       lambda v: v["data"]["queue"]["audio"].update(extra=None),
                       lambda v: v["data"]["audio"].update(epoch="0"),
                       lambda v: v["data"]["audio"].update(workerChanged=False)):
            invalid = copy.deepcopy(record)
            mutate(invalid)
            self.assertProtocol(C.live_source, invalid, "receiver", binding()["receiver"],
                                binding()["trackApplicability"])
        disabled = summary()
        disabled["data"].update(audioCoverage="not_applicable", audioTailUnknown=False,
                                nativeTailUnknown=False, audioStopNs=None, audioFenceAcknowledged=None)
        C.live_source(disabled, "receiver", binding()["receiver"], dict(video="enabled", audio="disabled"))
        self.assertProtocol(C.live_source, disabled, "receiver", binding()["receiver"],
                            binding()["trackApplicability"])
        for status in ("available", "stale"):
            C.live_queue(dict(video=queue_entry(status), audio=None), "receiver")

    def test_native_and_worker_baselines_never_precede_attach(self):
        record = summary()
        record["data"].update(audio=audio(), audioCoverage="delta")
        for field in ("baselineNs", "nativeBaselineNs", "nativeReadNs"):
            invalid = copy.deepcopy(record)
            invalid["data"]["audio"][field] = "-31"
            self.assertProtocol(C.live_source, invalid, "receiver", binding()["receiver"],
                                binding()["trackApplicability"])
        unavailable = copy.deepcopy(record)
        native = unavailable["data"]["audio"]
        native.update(nativeAvailable=False, nativeReadNs=None, nativeBaselineNs=None,
                      nativeFromNs=None, nativeToNs=None, nativeUnderruns=None, nativeResetsObserved=None)
        C.live_source(unavailable, "receiver", binding()["receiver"], binding()["trackApplicability"])
        self.assertProtocol(C.live_encode, dict(value="\ud800"))

    def test_source_exact_identity_final_only_fields_and_bytes(self):
        original = summary()
        for mutate in (lambda v: v.update(role="sender"), lambda v: v.update(session="8"),
                       lambda v: v.update(track=2), lambda v: v.update(kind="CAPTURE_ENDED"),
                       lambda v: v["data"].pop("audioStopNs"),
                       lambda v: v["data"].update(final=False)):
            invalid = copy.deepcopy(original)
            mutate(invalid)
            self.assertProtocol(C.live_source, invalid, "receiver", binding()["receiver"],
                                binding()["trackApplicability"])
        sized = summary()
        sized["data"]["testMetric"] = ""
        sized["data"]["testMetric"] = "x" * (2048 - len(C.live_encode(sized)))
        self.assertEqual(len(C.live_encode(sized)), 2048)
        C.live_source(sized, "receiver", binding()["receiver"], binding()["trackApplicability"])
        sized["data"]["testMetric"] += "x"
        self.assertProtocol(C.live_source, sized, "receiver", binding()["receiver"],
                            binding()["trackApplicability"])
        wire = b'{"record":' + C.live_encode(summary())[:-1] + b" " * 2048 + b"}}"
        self.assertProtocol(C.live_wire_record_sizes, wire)

    def test_anomaly_identity_and_total_examples(self):
        record = summary()
        record["data"]["anomalies"] = dict(window=dict(source="system", producer="sys", epoch="1",
            fromNs="-30", toNs="-10"), examples=[dict(reason="source_error", observedAtNs=None)] * 3,
            suppressedExamples=None)
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        evidence.persist_page(page([record]), MemoryOutput())
        again = copy.deepcopy(record)
        again["seq"] = "2"
        self.assertProtocol(evidence.validate_page, page([again]))
        record["data"]["anomalies"] = dict(window=None, examples=[], suppressedExamples=None)
        C.live_source(record, "receiver", binding()["receiver"], binding()["trackApplicability"])
        record["data"]["anomalies"]["suppressedExamples"] = "0"
        self.assertProtocol(C.live_source, record, "receiver", binding()["receiver"],
                            binding()["trackApplicability"])

    def test_persisted_cursor_gaps_and_terminal_linkage(self):
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        final_page = page([terminal()], "stopped", ("receiver",))
        evidence.persist_page(final_page, MemoryOutput())
        final = evidence.final()
        receiver = final["roles"]["receiver"]
        self.assertEqual(receiver["cursor"], "2")
        self.assertEqual(receiver["collectorSequenceGaps"], dict(ranges=[["1", "1"]], omittedRanges="0"))
        self.assertIsNone(receiver["pendingProducers"])
        self.assertTrue(receiver["tailTruncated"])
        self.assertEqual(final["state"], "incomplete")
        self.assertEqual(receiver["sampleGaps"], dict(missingSamples=None))
        repeated = copy.deepcopy(final_page)
        repeated["records"] = []
        evidence.validate_page(repeated)
        repeated["roles"]["receiver"].update(pendingProducers="0", tailTruncated=False)
        self.assertProtocol(evidence.validate_page, repeated)

    def test_terminal_without_loss_or_conflicting_facts(self):
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        original = page([terminal()], "stopped", ("receiver",))
        for mutate in (lambda v: v["roles"]["receiver"].update(sourceLoss=None),
                       lambda v: v["roles"]["receiver"].update(tailTruncated=False),
                       lambda v: v["roles"]["receiver"]["terminal"].update(seq="3"),
                       lambda v: v["roles"]["receiver"].update(terminalConfirmed=False),
                       lambda v: v["roles"]["receiver"]["sourceLoss"].__setitem__(2, "0")):
            invalid = copy.deepcopy(original)
            mutate(invalid)
            self.assertProtocol(evidence.validate_page, invalid)
        premature = copy.deepcopy(original)
        premature["records"] = []
        premature["roles"]["receiver"]["nextAfterSeq"] = "0"
        premature["roles"]["receiver"]["hasMore"] = True
        evidence.persist_page(premature, MemoryOutput())
        self.assertIsNone(evidence.final()["roles"]["receiver"]["terminalConfirmed"])
        self.assertIsNone(evidence.final()["roles"]["receiver"]["terminal"])
        self.assertFalse(evidence.drained())

    def test_file_failure_never_advances_unwritten_cursor(self):
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        records = [summary(seq="1"), summary(seq="3"), terminal(seq="4")]
        value = page(records, "stopped", ("receiver",))
        with self.assertRaises(C.LiveFailure):
            evidence.persist_page(value, MemoryOutput(fail_at=1))
        final = evidence.final("write")
        self.assertEqual(final["roles"]["receiver"]["cursor"], "1")
        self.assertIsNone(final["roles"]["receiver"]["terminalConfirmed"])
        self.assertIsNone(final["roles"]["receiver"]["terminal"])

    def test_page_rejects_mismatch_no_cursor_progress(self):
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        original = page([summary()])
        for mutate in (lambda v: v.update(captureEpoch="8"),
                       lambda v: v["trackApplicability"].update(audio="disabled"),
                       lambda v: v["records"][0].update(clockId="other"),
                       lambda v: v["roles"]["receiver"].update(nextAfterSeq="2"),
                       lambda v: v.update(extra=True)):
            invalid = copy.deepcopy(original)
            mutate(invalid)
            self.assertProtocol(evidence.validate_page, invalid)
        self.assertEqual(evidence.cursors, dict(sender=0, receiver=0))

    def test_unknown_metric_payload_redaction(self):
        record = summary()
        record["data"].update(audio=audio(), video=video(),
                              queue=dict(video=queue_entry(), audio=None))
        for obj in (record["data"], record["data"]["audio"], record["data"]["video"],
                    record["data"]["queue"]["video"]):
            obj["unknownMetric"] = dict(secret="DO_NOT_EXPORT", host="untrusted.example", token="a" * 64)
        exported = C.live_redact_record(record)
        self.assertNotIn("DO_NOT_EXPORT", str(exported))
        self.assertNotIn("untrusted.example", str(exported))
        self.assertIsNone(exported["data"]["audio"]["unknownMetric"])
        self.assertIn("DO_NOT_EXPORT", str(record))

    def test_gap_range_bound_and_no_tail_invention(self):
        evidence = C.LiveEvidence()
        evidence.attach(binding())
        output = MemoryOutput()
        for index in range(35):
            seq = str(index * 2 + 2)
            value = page([summary(seq=seq)])
            evidence.persist_page(value, output)
        gaps = evidence.final()["roles"]["receiver"]["collectorSequenceGaps"]
        self.assertEqual(len(gaps["ranges"]), 32)
        self.assertEqual(gaps["omittedRanges"], "3")
        self.assertEqual(evidence.final()["roles"]["receiver"]["cursor"], "70")

    def test_serial_hello_attach_stop_and_no_legacy_ids(self):
        instance, _, _, writer = client(negotiated=False)
        run(instance.request("HELLO", dict(liveSummary=True)))
        run(instance.request("INSPECT"))
        run(instance.request("ATTACH", dict(expected=cast_identity())))
        run(instance.request("PING"))
        run(instance.request("STOP", dict(pairId="p", captureEpoch="7")))
        self.assertEqual([request["id"] for request in writer.requests], ["r1", "1", "2", "3", "4"])
        self.assertEqual(instance.drain_deadline, 30_000_000_000)
        run(instance.request("STOP", dict(pairId="p", captureEpoch="7")))
        self.assertEqual(instance.drain_deadline, 30_000_000_000)
        run(instance.request("PING"))
        self.assertEqual(instance.drain_deadline, 30_000_000_000)

    def test_4096_ids_and_max_once(self):
        instance, _, _, writer = client()
        for _ in range(4097):
            run(instance.request("PING"))
        self.assertEqual(writer.requests[-1]["id"], "4097")
        instance.serial = C.MAX_INT64 - 1
        run(instance.request("PING"))
        self.assertEqual(writer.requests[-1]["id"], str(C.MAX_INT64))
        self.assertTrue(instance.closed)
        before = len(writer.requests)
        self.assertProtocol(run, instance.request("PING"))
        self.assertEqual(len(writer.requests), before)

    def test_write_and_response_equality_deadlines(self):
        for field, boundary, code in (("drain_at", 2_000_000_000, "write_timeout"),
                                       ("at", 5_000_000_000, "read_timeout"),
                                       ("complete_at", 5_000_000_000, "read_timeout")):
            instance, _, reader, writer = client()
            setattr(writer if field == "drain_at" else reader, field, boundary)
            with self.assertRaises(C.LiveFailure) as error:
                run(instance.request("PING"))
            self.assertEqual(error.exception.code, code)
            self.assertTrue(instance.closed)
        instance, _, reader, _ = client()
        reader.complete_at = 4_999_999_999
        self.assertEqual(run(instance.request("PING")), dict(alive=True))

    def test_no_response_partial_eof_and_timeout(self):
        for data, code in ((b"", "eof"), (b'{"v":2', "eof"), (b"{}\n", "protocol"),
                           (b" " * 16384 + b"\n", "protocol")):
            instance, _, _, _ = client(lambda request: data)
            with self.assertRaises(C.LiveFailure) as error:
                run(instance.request("PING"))
            self.assertEqual(error.exception.code, code)
            self.assertTrue(instance.closed)
        instance, _, reader, _ = client()
        reader.fail = TimeoutError()
        with self.assertRaises(C.LiveFailure) as error:
            run(instance.request("PING"))
        self.assertEqual(error.exception.code, "read_timeout")

    def test_response_byte_budget_includes_lf_and_whitespace(self):
        for size, valid in ((16384, True), (16385, False)):
            def responder(request, size=size):
                data = C.live_encode(server(request))
                return data + b" " * (size - len(data) - 1) + b"\n"
            instance, _, _, _ = client(responder)
            if valid:
                self.assertEqual(run(instance.request("PING")), dict(alive=True))
            else:
                self.assertProtocol(run, instance.request("PING"))

    def test_escaped_record_key_cannot_bypass_original_wrapper_budget(self):
        wrapper = C.live_encode(summary())[:-1] + b" " * 2048 + b"}"
        for key in (b'"record"', b'"rec\\u006frd"', b'"\\u0072ecord"'):
            wire = b"{" + key + b":" + wrapper + b"}"
            C.live_json(wire)
            self.assertProtocol(C.live_wire_record_sizes, wire)
        valid = b'{"rec\\u006frd":' + C.live_encode(summary()) + b"}"
        C.live_wire_record_sizes(valid)

    def test_stricter_deadline_validation_included_and_clock_failure(self):
        instance, clock, reader, _ = client()
        reader.at = 1000
        with self.assertRaises(C.LiveFailure) as error:
            run(instance.request("PING", deadline=1000))
        self.assertEqual(error.exception.code, "read_timeout")
        instance, clock, _, _ = client()
        with self.assertRaises(C.LiveFailure) as error:
            run(instance.request("PING", validator=lambda value: setattr(clock, "time", 5_000_000_000)))
        self.assertEqual(error.exception.code, "read_timeout")
        clock.checked.now()
        clock.time -= 1
        with self.assertRaises(C.LiveFailure):
            clock.checked.now()
        clock = Clock()
        clock.time = C.MAX_INT64
        with self.assertRaises(C.LiveFailure):
            clock.checked.deadline(1)

    def test_hello_deadline_not_reset_by_delayed_write(self):
        instance, clock, reader, writer = client(negotiated=False)
        clock.time = 4_000_000_000
        writer.drain_at = 4_500_000_000
        reader.complete_at = 5_000_000_000
        with self.assertRaises(C.LiveFailure) as error:
            run(instance.request("HELLO", dict(liveSummary=True)))
        self.assertEqual(error.exception.code, "read_timeout")
        self.assertFalse(instance.negotiated)
        self.assertTrue(instance.closed)

    def test_stop_error_no_drain_and_repeat_error_closes(self):
        args = dict(pairId="p", captureEpoch="7")
        instance, _, _, writer = client(lambda request: response(request, error="RATE_LIMITED"))
        with self.assertRaises(C.LiveRejected):
            run(instance.request("STOP", args))
        self.assertIsNone(instance.drain_deadline)
        self.assertTrue(writer.closed)
        instance, clock, _, writer = client()
        run(instance.request("STOP", args))
        original = instance.drain_deadline
        clock.time = 1_000_000_000
        writer.response = lambda request: response(request, error="STATE_UNAVAILABLE")
        with self.assertRaises(C.LiveRejected):
            run(instance.request("STOP", args))
        self.assertEqual(instance.drain_deadline, original)
        self.assertTrue(writer.closed)

    def test_stop_missing_or_late_success_does_not_start_drain(self):
        args = dict(pairId="p", captureEpoch="7")
        for data in (b"", b'{"v":2,"id":"1","op":"STOP","ok":true'):
            instance, _, _, _ = client(lambda request: data)
            with self.assertRaises(C.LiveFailure):
                run(instance.request("STOP", args))
            self.assertIsNone(instance.drain_deadline)
        instance, _, reader, _ = client()
        reader.complete_at = 5_000_000_000
        with self.assertRaises(C.LiveFailure):
            run(instance.request("STOP", args))
        self.assertIsNone(instance.drain_deadline)

    def test_drain_deadline_is_stricter_than_response(self):
        instance, clock, reader, _ = client()
        args = dict(pairId="p", captureEpoch="7")
        run(instance.request("STOP", args))
        clock.time = 29_000_000_000
        reader.at = 30_000_000_000
        with self.assertRaises(C.LiveFailure) as error:
            run(instance.request("PING"))
        self.assertEqual(error.exception.code, "read_timeout")
        self.assertEqual(instance.drain_deadline, 30_000_000_000)

    def test_local_idle_and_lease_watchdogs_not_reset_by_ping(self):
        instance, clock, _, _ = client(negotiated=False)
        run(instance.request("HELLO", dict(liveSummary=True)))
        idle = instance.pre_attach_deadline
        clock.time = 20_000_000_000
        run(instance.request("PING"))
        self.assertEqual(instance.pre_attach_deadline, idle)
        clock.time = idle
        with self.assertRaises(C.LiveFailure):
            run(instance.request("ATTACH", dict(expected=cast_identity())))
        self.assertTrue(instance.closed)
        instance, clock, _, writer = client()
        run(instance.request("STATUS", dict(pairId="p", captureEpoch="7")))
        lease = instance.lease_deadline
        self.assertEqual(lease, 55_000_000_000)
        clock.time = 20_000_000_000
        run(instance.request("PING"))
        self.assertEqual(instance.lease_deadline, lease)
        count = len(writer.requests)
        clock.time = lease
        with self.assertRaises(C.LiveFailure):
            run(instance.request("PING"))
        self.assertEqual(len(writer.requests), count)

    def test_no_read_ahead_and_concurrent_request_fences(self):
        instance, _, reader, _ = client(lambda request: server(request))
        run(instance.request("PING"))
        self.assertEqual(len(reader.data), 0)
        instance.busy = True
        calls = reader.calls
        self.assertProtocol(run, instance.request("PING"))
        self.assertEqual(reader.calls, calls)
        self.assertTrue(instance.closed)

    def test_response_identity_exact_keys_errors_and_legacy_hello_rejected(self):
        for mutate in (lambda v: v.update(id="01"), lambda v: v.update(op="STATUS"),
                       lambda v: v.update(extra=1), lambda v: v.update(ok=1),
                       lambda v: v.update(v=True), lambda v: v["result"].update(extra=0)):
            def responder(request, mutate=mutate):
                value = server(request)
                mutate(value)
                return value
            instance, _, _, _ = client(responder)
            self.assertProtocol(run, instance.request("PING"))
        instance, _, _, _ = client(lambda request: response(request,
            dict(access="lan", clockId="cs", pairedNextCast=1)), negotiated=False)
        self.assertProtocol(run, instance.request("HELLO", dict(liveSummary=True)))
        instance, _, _, _ = client(lambda request: dict(v=2, id=request["id"], op=request["op"],
            ok=False, error=dict(code="INTERNAL", message="raw sensitive text")))
        self.assertProtocol(run, instance.request("PING"))

    def test_output_cap_final_exact_and_publication_no_attempt(self):
        with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory:
            path = Path(directory) / "exclusive.partial.jsonl"
            output = C.LiveOutput(path, limit=20000, reserve=16384)
            output.append(dict(type="record", metric="x" * 3500))
            with self.assertRaises(C.LiveFailure) as error:
                output.append(dict(type="record", metric="x" * 500))
            self.assertEqual(error.exception.code, "capacity")
            evidence = C.LiveEvidence()
            output.finish(evidence.final("capacity"))
            output.close()
            lines = path.read_bytes().splitlines(keepends=True)
            self.assertLessEqual(sum(map(len, lines)), 20000)
            final = json.loads(lines[-1])
            self.assertEqual(set(final), set(("type schema pairId captureEpoch state "
                                             "trackApplicability roles fileError transportError").split()))
            self.assertEqual(final["type"], "final")
            self.assertNotIn("value", final)
            with self.assertRaises(C.LiveFailure) as error:
                C.LiveOutput(path)
            self.assertEqual(error.exception.code, "open")
            with patch.object(C.os, "replace", side_effect=AssertionError("replace forbidden")), \
                    patch.object(C.os, "rename", side_effect=AssertionError("rename forbidden")), \
                    patch.object(C.os, "link", side_effect=AssertionError("link forbidden")):
                with self.assertRaises(C.LiveFailure) as error:
                    C.live_publication(path)
            self.assertEqual(error.exception.code, "unverified_filesystem")
            self.assertTrue(path.exists())

    def test_file_short_writes_flush_close_and_metadata_failures(self):
        class File:
            def __init__(self, fail=None):
                self.data = bytearray()
                self.fail = fail
            def write(self, value):
                if self.fail == "write":
                    return 0
                count = min(len(value), 3)
                self.data.extend(value[:count])
                return count
            def flush(self):
                if self.fail == "flush":
                    raise OSError()
            def close(self):
                if self.fail == "close":
                    raise OSError()
        with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory:
            for fault in (None, "write", "flush", "close"):
                output = C.LiveOutput(Path(directory) / (str(fault) + ".partial.jsonl"))
                output.storage.file.close()
                fake = File(fault)
                output.storage.file = fake
                if fault in ("write", "flush"):
                    with self.assertRaises(C.LiveFailure) as error:
                        output.finish(C.LiveEvidence().final())
                    self.assertEqual(error.exception.code, fault)
                else:
                    output.finish(C.LiveEvidence().final())
                if fault == "close":
                    with self.assertRaises(C.LiveFailure) as error:
                        output.close()
                    self.assertEqual(error.exception.code, "close")
                else:
                    output.close()
                if fault is None:
                    self.assertEqual(json.loads(fake.data)["state"], "incomplete")
            output = C.LiveOutput(Path(directory) / "oversize.partial.jsonl")
            with self.assertRaises(C.LiveFailure) as error:
                output.finish(dict(x="x" * 16384))
            self.assertEqual(error.exception.code, "metadata_oversize")
            output.close()

    def test_full_attach_stop_drain_file_only_lifecycle(self):
        instance, clock, _, writer = client(negotiated=False)
        stopped = False
        def responder(request):
            nonlocal stopped
            if request["op"] == "STOP":
                stopped = True
            if request["op"] == "FETCH" and stopped:
                return response(request, page([terminal("sender", "1", "0", False),
                    terminal("receiver", "1", None, True)], "stopped", C.LIVE_ROLES))
            return server(request)
        writer.response = responder
        async def factory(address):
            run(instance.request("HELLO", dict(liveSummary=True)))
            return instance
        async def pace(local_clock, deadline):
            clock.time = deadline
        with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory, \
                patch.object(C, "live_pace", pace):
            path, file_error, transport_error = run(C.collect_live(
                ("192.168.1.2", 43211), 1, Path(directory), factory, expected_identity=cast_identity()))
            self.assertEqual(file_error, "unverified_filesystem")
            self.assertIsNone(transport_error)
            objects = [json.loads(line) for line in path.read_bytes().splitlines()]
            self.assertEqual([item["type"] for item in objects], ["record", "record", "final"])
            self.assertTrue(objects[-1]["roles"]["sender"]["terminalConfirmed"])
            self.assertTrue(objects[-1]["roles"]["receiver"]["terminalConfirmed"])
            self.assertEqual(objects[-1]["roles"]["sender"]["cursor"], "1")
            self.assertEqual(objects[-1]["state"], "incomplete")
            self.assertEqual(objects[-1]["fileError"], dict(code="unverified_filesystem"))
            self.assertTrue(writer.closed)
            self.assertEqual([request["op"] for request in writer.requests],
                             ["HELLO", "INSPECT", "ATTACH", "FETCH", "STOP", "FETCH"])

    def test_stop_rejection_lifecycle_no_fetch_after_error(self):
        instance, clock, _, writer = client(negotiated=False)
        def responder(request):
            if request["op"] == "STOP":
                return response(request, error="RATE_LIMITED")
            return server(request)
        writer.response = responder
        async def factory(address):
            run(instance.request("HELLO", dict(liveSummary=True)))
            return instance
        async def pace(local_clock, deadline):
            clock.time = deadline
        with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory, \
                patch.object(C, "live_pace", pace):
            path, file_error, transport_error = run(C.collect_live(
                ("192.168.1.2", 43211), 1, Path(directory), factory, expected_identity=cast_identity()))
            self.assertEqual(transport_error, "stop_unconfirmed")
            self.assertEqual(file_error, "unverified_filesystem")
            self.assertIsNone(instance.drain_deadline)
            self.assertEqual([request["op"] for request in writer.requests],
                             ["HELLO", "INSPECT", "ATTACH", "FETCH", "STOP"])
            final = json.loads(path.read_bytes().splitlines()[-1])
            self.assertIsNone(final["roles"]["receiver"]["terminal"])
            self.assertEqual(final["state"], "incomplete")

    def test_file_capacity_lifecycle_stops_without_reserve_record_writes(self):
        instance, _, _, writer = client(negotiated=False)
        def responder(request):
            if request["op"] == "FETCH":
                return response(request, page([summary()]))
            return server(request)
        writer.response = responder
        async def factory(address):
            run(instance.request("HELLO", dict(liveSummary=True)))
            return instance
        original = C.LiveOutput
        with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory, \
                patch.object(C, "LiveOutput", side_effect=lambda path: original(
                    path, limit=16484, reserve=16384)):
            path, file_error, transport_error = run(C.collect_live(
                ("192.168.1.2", 43211), 1, Path(directory), factory, expected_identity=cast_identity()))
            self.assertEqual(file_error, "capacity")
            self.assertEqual(transport_error, "stop_unconfirmed")
            self.assertEqual([request["op"] for request in writer.requests],
                             ["HELLO", "INSPECT", "ATTACH", "FETCH", "STOP"])
            objects = [json.loads(line) for line in path.read_bytes().splitlines()]
            self.assertEqual(len(objects), 1)
            self.assertEqual(objects[0]["type"], "final")
            self.assertEqual(objects[0]["roles"]["receiver"]["cursor"], "0")
            self.assertIsNone(objects[0]["roles"]["receiver"]["terminalConfirmed"])

    def test_cli_gate_off_default_and_no_legacy_fallback(self):
        with patch.object(C, "collect_pair") as legacy, patch.object(C, "collect_live") as live, \
                patch.object(C.sys, "stderr", io.StringIO()):
            self.assertEqual(C.main(["--live", "--lan", "--sender", "192.168.1.2:43211",
                                     "--output", "unused-live-gated"]), 1)
            legacy.assert_not_called()
            live.assert_not_called()
        with patch.object(C, "collect_pair", new_callable=Mock, return_value="nonexecuted-legacy") as legacy, \
                patch.object(C.asyncio, "run", return_value=None) as runner, \
                patch.object(Path, "mkdir"), patch.object(C.sys, "stderr", io.StringIO()):
            self.assertEqual(C.main(["--lan", "--sender", "192.168.1.2:43211",
                                     "--output", "unused-legacy"]), 0)
            runner.assert_called_once_with("nonexecuted-legacy")
            self.assertEqual(legacy.call_args.args[-1].name, "paired.jsonl")

    def test_device_entry_gate_precedes_network_and_output_side_effects(self):
        with patch.object(C.socket, "socket") as udp, \
                patch.object(C.asyncio, "open_connection") as tcp, \
                patch.object(C.asyncio, "run") as runner, \
                patch.object(Path, "mkdir") as mkdir, \
                patch.object(Path, "open") as identity_file, \
                patch.object(C.sys, "stderr", io.StringIO()):
            for operation in (C.discover_live_sender("192.168.1.2"),
                              C.LiveClient.connect(("192.168.1.2", 43211))):
                with self.assertRaises(C.LiveFailure) as error:
                    run(operation)
                self.assertEqual(error.exception.code, "wire_not_authorized")
            for args in (["--discover-sender", "192.168.1.2"],
                         ["--sender", "192.168.1.2:43211", "--output", "unused-live-gated"],
                         ["--sender", "192.168.1.2:43211", "--output", "unused-live-gated",
                          "--expected-identity", "must-not-read.json", "--confirmed-test-pair"]):
                self.assertEqual(C.main(["--live", "--lan"] + args), 1)
            udp.assert_not_called()
            tcp.assert_not_called()
            runner.assert_not_called()
            mkdir.assert_not_called()
            identity_file.assert_not_called()

    def test_caller_supplied_identity_cannot_authorize_attach_or_preattach_status(self):
        for operation, args in (
                ("ATTACH", dict(session="9", receiverIp="192.168.1.2", receiverClockId="cr")),
                ("STATUS", dict(pairId="caller_supplied", captureEpoch="1"))):
            connection, clock, reader, writer = client()
            connection.binding = None
            with self.subTest(operation=operation):
                self.assertProtocol(run, connection.request(operation, args))
                self.assertEqual(writer.requests, [])
                self.assertTrue(connection.closed)

    def test_inspection_is_not_an_authorization_echo_and_mismatch_never_attaches(self):
        mismatches = [dict(cast_identity(), session="10")]
        for key in ("senderClockId", "senderCastId", "receiverClockId", "receiverCastId"):
            expected = copy.deepcopy(cast_identity())
            expected["peer"][key] = "b" * 32 if key == "senderCastId" else "other_owner"
            mismatches.append(expected)
        for expected in mismatches:
            instance, _, _, writer = client(negotiated=False)
            async def factory(address):
                run(instance.request("HELLO", dict(liveSummary=True)))
                return instance
            with self.subTest(expected=expected), \
                    tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory:
                path, file_error, transport_error = run(C.collect_live(
                    ("192.168.1.2", 43211), 1, Path(directory), factory, expected_identity=expected))
                self.assertEqual(transport_error, "protocol")
                self.assertEqual([request["op"] for request in writer.requests], ["HELLO", "INSPECT"])
                self.assertTrue(writer.closed)
                self.assertEqual(len(path.read_bytes().splitlines()), 1)

    def test_inspected_identity_is_snapshotted_and_old_peer_is_not_a_fallback(self):
        instance, _, _, writer = client(negotiated=False)
        run(instance.request("HELLO", dict(liveSummary=True)))
        observed = run(instance.request("INSPECT"))
        observed["peer"]["receiverCastId"] = "caller_changed"
        self.assertProtocol(run, instance.request("ATTACH", dict(expected=observed)))
        self.assertEqual([request["op"] for request in writer.requests], ["HELLO", "INSPECT"])
        def old_peer(request):
            return response(request, dict(access="lan", clockId="cs", liveSummary=1, delivery="fetch"))
        old, _, _, old_writer = client(old_peer, negotiated=False)
        self.assertProtocol(run, old.request("HELLO", dict(liveSummary=True)))
        self.assertEqual([request["op"] for request in old_writer.requests], ["HELLO"])

    def test_test_network_binds_udp_and_tcp_before_handoff(self):
        binding = N.PermittedTestNetwork(200, "192.168.1.10", "192.168.1.20", "192.168.1.0/24")
        encoded = N.struct.pack("=I", socket.htonl(200))
        facts = [(200, "192.168.1.10", "255.255.255.0")]
        for kind, factory in ((socket.SOCK_DGRAM, binding.bind_discovery_socket),
                              (socket.SOCK_STREAM, binding.bind_tcp_socket)):
            transport = Mock()
            transport.getsockopt.return_value = N.struct.pack("=I", 200)
            transport.getsockname.return_value = ("192.168.1.10", 49152)
            with self.subTest(kind=kind), patch.object(N.sys, "platform", "win32"), \
                    patch.object(N, "_windows_ipv4_assignments", return_value=facts) as inspect, \
                    patch.object(N.socket, "socket", return_value=transport) as create:
                self.assertIs(factory(), transport)
                create.assert_called_once_with(socket.AF_INET, kind)
                transport.setsockopt.assert_called_once_with(
                    socket.IPPROTO_IP, getattr(socket, "IP_UNICAST_IF", 31), encoded)
                transport.bind.assert_called_once_with(("192.168.1.10", 0))
                transport.setblocking.assert_called_once_with(False)
                self.assertLess(transport.method_calls.index(
                    unittest.mock.call.setsockopt(socket.IPPROTO_IP,
                        getattr(socket, "IP_UNICAST_IF", 31), encoded)),
                    transport.method_calls.index(unittest.mock.call.bind(("192.168.1.10", 0))))
                self.assertEqual(inspect.call_count, 2)
                transport.connect.assert_not_called()
                transport.send.assert_not_called()
                transport.sendto.assert_not_called()
                transport.close.assert_not_called()
        self.assertEqual(binding.discovery_target(), ("192.168.1.20", 27186))
        self.assertEqual(binding.tcp_target(43211), ("192.168.1.20", 43211))
        for port in (True, 0, 65536, "43211"):
            with self.subTest(port=port), self.assertRaises(N.TestNetworkUnavailable):
                binding.tcp_target(port)

    def test_test_network_rejects_nonexplicit_or_outside_policy_addresses(self):
        valid = [7, "192.168.1.10", "192.168.1.20", "192.168.1.0/24"]
        for position, invalid in ((0, True), (0, 0), (0, 0x1000000),
                                  (1, "0.0.0.0"), (1, "127.0.0.1"), (1, "169.254.1.1"),
                                  (1, "192.168.1.0"), (2, "phone"), (2, "::1"),
                                  (2, "224.1.1.1"), (2, "192.168.2.20"),
                                  (2, "192.168.1.255"), (2, "192.168.1.10"),
                                  (3, "192.168.1.10/24"), (3, "0.0.0.0/0")):
            args = valid.copy()
            args[position] = invalid
            with self.subTest(args=args), self.assertRaises(N.TestNetworkUnavailable):
                N.PermittedTestNetwork(*args)

    def test_test_network_rejects_unverified_assignment_before_socket_creation(self):
        binding = N.PermittedTestNetwork(7, "192.168.1.10", "192.168.1.20", "192.168.1.0/24")
        fact = (7, "192.168.1.10", "255.255.255.0")
        for facts in ([], [(8, fact[1], fact[2])], [fact, fact],
                      [(7, fact[1], "255.255.255.240")], [(7, fact[1], "invalid")]):
            with self.subTest(facts=facts), patch.object(N.sys, "platform", "win32"), \
                    patch.object(N, "_windows_ipv4_assignments", return_value=facts), \
                    patch.object(N.socket, "socket") as create, \
                    self.assertRaises(N.TestNetworkUnavailable):
                binding.bind_tcp_socket()
            create.assert_not_called()
        with patch.object(N.sys, "platform", "unsupported"), \
                patch.object(N, "_windows_ipv4_assignments") as inspect, \
                self.assertRaises(N.TestNetworkUnavailable):
            binding.bind_discovery_socket()
        inspect.assert_not_called()

    def test_test_network_closes_on_binding_or_assignment_failure_without_retry(self):
        binding = N.PermittedTestNetwork(7, "192.168.1.10", "192.168.1.20", "192.168.1.0/24")
        fact = [(7, "192.168.1.10", "255.255.255.0")]
        encoded = N.struct.pack("=I", socket.htonl(7))
        for failure in ("option", "option_readback", "network_order_readback",
                        "bind", "source", "changed", "blocking"):
            transport = Mock()
            transport.getsockopt.return_value = N.struct.pack("=I", 7)
            transport.getsockname.return_value = ("192.168.1.10", 49152)
            if failure == "option_readback":
                transport.getsockopt.return_value = b"\0" * 4
            elif failure == "network_order_readback":
                transport.getsockopt.return_value = encoded
            elif failure == "source":
                transport.getsockname.return_value = ("192.168.2.10", 49152)
            elif failure in ("option", "bind", "blocking"):
                method = {"option": "setsockopt", "bind": "bind", "blocking": "setblocking"}[failure]
                getattr(transport, method).side_effect = OSError("fixture")
            with self.subTest(failure=failure), patch.object(N.sys, "platform", "win32"), \
                    patch.object(N, "_windows_ipv4_assignments",
                                 side_effect=[fact, [] if failure == "changed" else fact]), \
                    patch.object(N.socket, "socket", return_value=transport) as create, \
                    self.assertRaises(N.TestNetworkUnavailable):
                binding.bind_discovery_socket()
            create.assert_called_once()
            transport.close.assert_called_once()
            transport.connect.assert_not_called()

    def test_test_network_windows_assignment_table_is_bounded_and_not_retried(self):
        address = N.struct.unpack("=I", socket.inet_aton("192.168.1.10"))[0]
        mask = N.struct.unpack("=I", socket.inet_aton("255.255.255.0"))[0]
        row = N.struct.pack("=IIIIIHH", address, 7, mask, 0, 0, 0, 1)
        table = N.struct.pack("=I", 1) + row
        def query(buffer, size, ordered):
            if buffer is None:
                size._obj.value = len(table)
                return 122
            N.ctypes.memmove(buffer, table, len(table))
            return 0
        native = Mock(side_effect=query)
        with patch.object(N.sys, "platform", "win32"), \
                patch.object(N.ctypes, "WinDLL", create=True) as library:
            library.return_value.GetIpAddrTable = native
            self.assertEqual(N._windows_ipv4_assignments(),
                             [(7, "192.168.1.10", "255.255.255.0")])
            self.assertEqual(native.call_count, 2)
            for result in (122, 1):
                native.reset_mock(side_effect=True)
                def changed(buffer, size, ordered):
                    if buffer is None:
                        size._obj.value = len(table)
                        return 122
                    return result
                native.side_effect = changed
                with self.assertRaises(N.TestNetworkUnavailable):
                    N._windows_ipv4_assignments()
                self.assertEqual(native.call_count, 2)

    def test_test_network_windows_assignment_table_rejects_bad_sizes_and_stale_rows(self):
        for announced, payload, expected in (
                (3, b"", None),
                (1048577, b"", None),
                (4, N.struct.pack("=I", 1), None),
                (28, N.struct.pack("=I", 1) + N.struct.pack(
                    "=IIIIIHH", 0, 7, 0, 0, 0, 0, 0x08), []),
                (28, N.struct.pack("=I", 1) + N.struct.pack(
                    "=IIIIIHH", 0, 7, 0, 0, 0, 0, 0x40), [])):
            def query(buffer, size, ordered):
                if buffer is None:
                    size._obj.value = announced
                    return 122
                N.ctypes.memmove(buffer, payload, len(payload))
                return 0
            native = Mock(side_effect=query)
            with self.subTest(announced=announced, payload=payload), \
                    patch.object(N.sys, "platform", "win32"), \
                    patch.object(N.ctypes, "WinDLL", create=True) as library:
                library.return_value.GetIpAddrTable = native
                if expected is None:
                    with self.assertRaises(N.TestNetworkUnavailable):
                        N._windows_ipv4_assignments()
                else:
                    self.assertEqual(N._windows_ipv4_assignments(), expected)
                self.assertEqual(native.call_count, 1 if announced in (3, 1048577) else 2)

    def test_test_network_handoff_rechecks_peer_source_option_and_interface_luid(self):
        binding = N.PermittedTestNetwork(7, "192.168.1.10", "192.168.1.20", "192.168.1.0/24")
        transport = Mock()
        transport.getsockname.return_value = ("192.168.1.10", 49152)
        transport.getpeername.return_value = ("192.168.1.20", 27186)
        transport.getsockopt.return_value = N.struct.pack("=I", 7)
        with patch.object(N.sys, "platform", "win32"), \
                patch.object(N, "_windows_ipv4_assignments",
                             return_value=[(7, "192.168.1.10", "255.255.255.0")]), \
                patch.object(N.socket, "socket", return_value=transport) as create:
            binding.bind_discovery_socket()
            binding.check_socket(transport, ("192.168.1.20", 27186), ("192.168.1.10", 49152))
            for method, changed in (("getsockname", ("192.168.1.10", 49153)),
                                    ("getpeername", ("192.168.1.21", 27186)),
                                    ("getsockopt", N.struct.pack("=I", 8))):
                mock = getattr(transport, method)
                previous = mock.return_value
                mock.return_value = changed
                with self.subTest(method=method), self.assertRaises(N.TestNetworkUnavailable):
                    binding.check_socket(transport, ("192.168.1.20", 27186), ("192.168.1.10", 49152))
                mock.return_value = previous
            with patch.object(N, "_windows_interface_identity", return_value=99999):
                with self.assertRaises(N.TestNetworkUnavailable):
                    binding.check_socket(transport, ("192.168.1.20", 27186), ("192.168.1.10", 49152))
                with self.assertRaises(N.TestNetworkUnavailable):
                    binding.bind_tcp_socket()
            create.assert_called_once()

    def test_windows_interface_luid_must_be_nonzero_and_owned_by_the_configured_index(self):
        def query(index, output):
            self.assertEqual(index, 7)
            output._obj.value = 12345
            return 0
        native = Mock(side_effect=query)
        # This test exercises the real adapter instead of the default socket-free fixture stub.
        original = self.original_interface_identity
        with patch.object(N.sys, "platform", "win32"), \
                patch.object(N.ctypes, "WinDLL", create=True) as library:
            library.return_value.ConvertInterfaceIndexToLuid = native
            self.assertEqual(original(7), 12345)
            native.assert_called_once()
            native.side_effect = lambda index, output: 1
            with self.assertRaises(N.TestNetworkUnavailable):
                original(7)
            native.side_effect = lambda index, output: 0
            with self.assertRaises(N.TestNetworkUnavailable):
                original(7)


class AndroidPairEntryFixtures(unittest.TestCase):
   setUp = Fixtures.setUp

   def transport_fixture(self):
       state = SimpleNamespace(retired=False, discovery_at=None, connect_at=None, streams_at=None,
                               bad_nonce=False)
       clock = Clock()
       clock.checked = T.core.LiveClock(lambda: clock.time)
       udp, tcp = Mock(), Mock()
       udp.getsockname.return_value = ("192.168.1.10", 49152)
       tcp.getsockname.return_value = ("192.168.1.10", 49153)
       binding = Mock()
       binding.discovery_target.return_value = ("192.168.1.20", 27186)
       binding.tcp_target.side_effect = lambda port: ("192.168.1.20", port)
       binding.bind_discovery_socket.return_value = udp
       binding.bind_tcp_socket.return_value = tcp

       def check(transport, peer, local):
           if state.retired:
               raise T.network.TestNetworkUnavailable("interface_changed")
           self.assertIn(transport, (udp, tcp))
           self.assertEqual(peer[0], "192.168.1.20")
           self.assertEqual(local, transport.getsockname())
       binding.check_socket.side_effect = check
       fixture = self

       class Loop:
           def __init__(self):
               self.sent, self.connected = [], []

           async def sock_sendall(self, transport, data):
               fixture.assertIs(transport, udp)
               fixture.assertEqual(len(data), 256)
               self.sent.append(data)

           async def sock_recv(self, transport, maximum):
               fixture.assertIs(transport, udp)
               fixture.assertEqual(maximum, 257)
               nonce = T.core.live_json(self.sent[0])["nonce"]
               if state.bad_nonce:
                   nonce = "invalid"
               if state.discovery_at is not None:
                   clock.time = state.discovery_at
               return T.core.live_encode(dict(protocol=T.core.LIVE_DISCOVERY_PROTOCOL, version=1,
                   nonce=nonce, diagnostic=dict(version=2, port=43211, access="lan"),
                   liveSummary=dict(version=1)))

           async def sock_connect(self, transport, peer):
               fixture.assertIs(transport, tcp)
               self.connected.append(peer)
               if state.connect_at is not None:
                   clock.time = state.connect_at

       loop = Loop()
       reader = Reader(clock)
       writer = Writer(reader, server)
       writer.transport = Mock()
       def abort():
           writer.closed = True
           tcp.close()
       writer.transport.abort.side_effect = abort
       async def open_streams(**kwargs):
           if state.streams_at is not None:
               clock.time = state.streams_at
           return reader, writer
       streams = Mock(side_effect=open_streams)
       authorization = T.AndroidPairTestAuthorization(cast_identity(), cast_identity(),
           authorized=True, confirmed=True, plaintext=True)
       transport = T.AndroidPairTestTransport(binding, authorization, clock=clock.checked,
           waiter=immediate, loop=loop, streams=streams)
       return SimpleNamespace(state=state, clock=clock, udp=udp, tcp=tcp, binding=binding,
           loop=loop, reader=reader, writer=writer, streams=streams, authorization=authorization,
           transport=transport)

   def test_explicit_authorization_and_two_matching_snapshots_are_required(self):
       for flag in ("authorized", "confirmed", "plaintext"):
           flags = dict(authorized=True, confirmed=True, plaintext=True)
           flags[flag] = False
           with self.subTest(flag=flag), self.assertRaises(T.core.LiveFailure):
               T.AndroidPairTestAuthorization(cast_identity(), cast_identity(), **flags)
       expected = cast_identity()
       actual = copy.deepcopy(expected)
       actual["peer"]["receiverCastId"] = "other_phone"
       with self.assertRaises(T.core.LiveFailure):
           T.AndroidPairTestAuthorization(expected, actual, authorized=True, confirmed=True, plaintext=True)
       authorization = T.AndroidPairTestAuthorization(expected, expected,
           authorized=True, confirmed=True, plaintext=True)
       expected["peer"]["receiverCastId"] = "caller_changed"
       self.assertEqual(authorization.expected_identity(), cast_identity())

   def test_full_test_capture_uses_one_bound_discovery_and_one_prebound_tcp_socket(self):
       f = self.transport_fixture()
       stopped = False
       def responder(request):
           nonlocal stopped
           if request["op"] == "STOP":
               stopped = True
           if request["op"] == "FETCH" and stopped:
               return response(request, page([terminal("sender", "1", "0", False),
                   terminal("receiver", "1", None, True)], "stopped", C.LIVE_ROLES))
           return server(request)
       f.writer.response = responder
       async def pace(clock, deadline):
           f.clock.time = deadline
       with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory, \
               patch.object(T.core, "live_pace", pace), \
               patch.object(T.core.LiveClient, "connect", side_effect=AssertionError("Production entry")), \
               patch.object(T.core, "discover_live_sender", side_effect=AssertionError("Production discovery")):
           path, file_error, transport_error = run(T.core.collect_live("192.168.1.20", 1,
               Path(directory), f.transport.connect, expected_identity=f.authorization.expected_identity()))
           self.assertEqual(file_error, "unverified_filesystem")
           self.assertIsNone(transport_error)
           self.assertEqual(json.loads(path.read_bytes().splitlines()[-1])["state"], "incomplete")
       self.assertEqual([request["op"] for request in f.writer.requests],
                        ["HELLO", "INSPECT", "ATTACH", "FETCH", "STOP", "FETCH"])
       self.assertEqual(len(f.loop.sent), 1)
       f.udp.connect.assert_called_once_with(("192.168.1.20", 27186))
       f.udp.close.assert_called_once()
       f.binding.bind_discovery_socket.assert_called_once()
       f.binding.bind_tcp_socket.assert_called_once()
       self.assertEqual(f.loop.connected, [("192.168.1.20", 43211)])
       f.streams.assert_called_once_with(sock=f.tcp, limit=T.core.MAX_LINE)
       f.writer.transport.abort.assert_called_once()
       self.assertFalse(T.core.LIVE_WIRE_AUTHORIZED)
       with self.assertRaises(T.core.LiveFailure) as error:
           run(f.transport.connect("192.168.1.20"))
       self.assertEqual(error.exception.code, "test_attempt_consumed")
       self.assertEqual(len(f.loop.sent), 1)

   def test_discovery_errors_and_deadline_equality_never_open_tcp_or_retry(self):
       for invalid_nonce in (False, True):
           f = self.transport_fixture()
           f.state.bad_nonce = invalid_nonce
           f.state.discovery_at = None if invalid_nonce else 1_000_000_000
           with self.subTest(invalid_nonce=invalid_nonce), self.assertRaises(T.core.LiveFailure) as error:
               run(f.transport.connect("192.168.1.20"))
           self.assertEqual(error.exception.code, "discovery_unknown")
           self.assertEqual(len(f.loop.sent), 1)
           f.udp.close.assert_called_once()
           f.binding.bind_tcp_socket.assert_not_called()
           f.streams.assert_not_called()

   def test_tcp_deadline_equality_closes_without_hello_or_retry(self):
       f = self.transport_fixture()
       f.state.connect_at = 5_000_000_000
       with self.assertRaises(T.core.LiveFailure) as error:
           run(f.transport.connect("192.168.1.20"))
       self.assertEqual(error.exception.code, "read_timeout")
       self.assertEqual(f.loop.connected, [("192.168.1.20", 43211)])
       f.tcp.close.assert_called_once()
       f.streams.assert_not_called()
       self.assertEqual(f.writer.requests, [])

   def test_interface_loss_after_matching_inspection_cannot_reach_attach(self):
       for boundary in (1, 2):
           f = self.transport_fixture()
           original_check = f.binding.check_socket.side_effect
           inspections = 0
           def check(*args):
               nonlocal inspections
               if f.writer.requests and f.writer.requests[-1]["op"] == "INSPECT":
                   inspections += 1
                   if inspections == boundary:
                       f.state.retired = True
               original_check(*args)
           f.binding.check_socket.side_effect = check
           with self.subTest(boundary=boundary), \
                   tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory:
               path, _, transport_error = run(T.core.collect_live("192.168.1.20", 1,
                   Path(directory), f.transport.connect, expected_identity=f.authorization.expected_identity()))
               self.assertEqual(transport_error, "io")
               self.assertEqual(len(path.read_bytes().splitlines()), 1)
           self.assertEqual([request["op"] for request in f.writer.requests], ["HELLO", "INSPECT"])
           f.writer.transport.abort.assert_called_once()

   def test_hello_deadline_includes_stream_handoff_and_response_and_aborts_once(self):
       for phase in ("handoff", "response"):
           f = self.transport_fixture()
           if phase == "handoff":
               f.state.streams_at = 5_000_000_000
           else:
               f.reader.complete_at = 5_000_000_000
           with self.subTest(phase=phase), self.assertRaises(T.core.LiveFailure) as error:
               run(f.transport.connect("192.168.1.20"))
           self.assertEqual(error.exception.code, "read_timeout")
           self.assertEqual([request["op"] for request in f.writer.requests],
                            [] if phase == "handoff" else ["HELLO"])
           f.writer.transport.abort.assert_called_once()
           self.assertEqual(len(f.loop.connected), 1)

   def test_tcp_binding_failure_closes_discovery_and_never_opens_streams(self):
       f = self.transport_fixture()
       f.binding.bind_tcp_socket.side_effect = T.network.TestNetworkUnavailable("interface_changed")
       with self.assertRaises(T.core.LiveFailure) as error:
           run(f.transport.connect("192.168.1.20"))
       self.assertEqual(error.exception.code, "io")
       f.udp.close.assert_called_once()
       self.assertEqual(f.loop.connected, [])
       f.streams.assert_not_called()

   def test_cancellation_during_handoff_or_hello_closes_without_another_request(self):
       for phase in ("handoff", "hello"):
           f = self.transport_fixture()
           async def cancelled(**kwargs):
               raise asyncio.CancelledError()
           if phase == "handoff":
               f.streams.side_effect = cancelled
           else:
               f.reader.fail = asyncio.CancelledError()
           with self.subTest(phase=phase), self.assertRaises(asyncio.CancelledError):
               run(f.transport.connect("192.168.1.20"))
           self.assertTrue(f.tcp.close.called)
           if phase == "handoff":
               f.writer.transport.abort.assert_not_called()
           else:
               f.writer.transport.abort.assert_called_once()
           self.assertEqual([request["op"] for request in f.writer.requests],
                            [] if phase == "handoff" else ["HELLO"])
           self.assertEqual(len(f.loop.connected), 1)

   def test_unrelated_sender_consumes_authorization_without_discovery(self):
       f = self.transport_fixture()
       with self.assertRaises(T.core.LiveFailure):
           run(f.transport.connect("192.168.1.21"))
       with self.assertRaises(T.core.LiveFailure) as error:
           run(f.transport.connect("192.168.1.20"))
       self.assertEqual(error.exception.code, "test_attempt_consumed")
       f.binding.bind_discovery_socket.assert_not_called()
       f.binding.bind_tcp_socket.assert_not_called()

   def test_current_identity_mismatch_over_bound_transport_cannot_reach_attach(self):
       f = self.transport_fixture()
       def responder(request):
           if request["op"] == "INSPECT":
               actual = cast_identity()
               actual["peer"]["receiverCastId"] = "other_current_cast"
               return response(request, actual)
           return server(request)
       f.writer.response = responder
       with tempfile.TemporaryDirectory(prefix="live-test-", dir=ROOT) as directory:
           _, _, transport_error = run(T.core.collect_live("192.168.1.20", 1,
               Path(directory), f.transport.connect, expected_identity=f.authorization.expected_identity()))
           self.assertEqual(transport_error, "protocol")
       self.assertEqual([request["op"] for request in f.writer.requests], ["HELLO", "INSPECT"])
       f.writer.transport.abort.assert_called_once()

   def test_cli_missing_authorization_has_no_file_or_network_side_effects(self):
       base = ["--interface-index", "7", "--local-ip", "192.168.1.10", "--sender", "192.168.1.20",
               "--permitted-cidr", "192.168.1.0/24", "--sender-identity", "sender.json",
               "--receiver-identity", "receiver.json", "--output", "unused-test-output"]
       permissions = ["--authorize-android-pair-test", "--confirmed-local-identities", "--lan"]
       with patch.object(T, "_read_identity") as read_identity, \
               patch.object(T.network, "PermittedTestNetwork") as binding, \
               patch.object(T.asyncio, "run") as runner, \
               patch.object(Path, "mkdir") as mkdir, patch.object(T.sys, "stderr", io.StringIO()):
           for missing in permissions:
               with self.subTest(missing=missing), self.assertRaises(SystemExit) as error:
                   T.main(base + [flag for flag in permissions if flag != missing])
               self.assertEqual(error.exception.code, 2)
           read_identity.assert_not_called()
           binding.assert_not_called()
           runner.assert_not_called()
           mkdir.assert_not_called()
       self.assertFalse(T.core.LIVE_WIRE_AUTHORIZED)

   def test_cli_mismatched_confirmed_snapshots_never_start_network_or_create_output(self):
       args = ["--interface-index", "7", "--local-ip", "192.168.1.10", "--sender", "192.168.1.20",
               "--permitted-cidr", "192.168.1.0/24", "--sender-identity", "sender.json",
               "--receiver-identity", "receiver.json", "--output", "unused-test-output",
               "--authorize-android-pair-test", "--confirmed-local-identities", "--lan"]
       other = cast_identity()
       other["peer"]["receiverCastId"] = "different_local_display"
       with patch.object(T.sys, "platform", "win32"), \
               patch.object(T, "_read_identity", side_effect=[cast_identity(), other]), \
               patch.object(T, "AndroidPairTestTransport") as transport, \
               patch.object(T.asyncio, "run") as runner, \
               patch.object(Path, "mkdir") as mkdir, patch.object(T.sys, "stderr", io.StringIO()):
           self.assertEqual(T.main(args), 1)
           transport.assert_not_called()
           runner.assert_not_called()
           mkdir.assert_not_called()


if __name__ == "__main__":
    unittest.main()
