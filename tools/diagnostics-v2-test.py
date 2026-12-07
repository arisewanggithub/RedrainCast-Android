#!/usr/bin/env python3
"""Tests for the paired v2 collector."""
import copy
import asyncio
import importlib.util
import io
import json
import os
from pathlib import Path
import unittest
from unittest import mock
import uuid

spec = importlib.util.spec_from_file_location("collector", Path(__file__).with_name("collect-diagnostics.py"))
collector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(collector)


class PairedFetchTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        fixture = Path(__file__).resolve().parent.parent / "app" / "build" / "diagnostics-contract" / "receiver-timing-fetch.json"
        if not fixture.is_file():
            raise unittest.SkipTest("Run DiagnosticVideoTimingTest to generate the v2 fixture")
        cls.page = json.loads(fixture.read_text(encoding="utf-8"))["result"]
        cls.cursors = {"sender": collector.MAX_INT64, "receiver": 0}
        cls.flags = {"sender": [], "receiver": ["video.timing"]}

    def test_real_timing_page_preserves_receiver_records(self):
        records, cursors = collector.validate_page(self.page, self.page["pairId"], self.cursors, flags=self.flags)
        self.assertEqual(4, len(records))
        self.assertEqual(4, cursors["receiver"])
        self.assertEqual("receiver", records[0]["role"])
        self.assertEqual(self.page["session"], records[0]["record"]["session"])

    def test_selected_audio_batch_and_marker_are_preserved_with_ordered_cursor(self):
        page = copy.deepcopy(self.page)
        source = page["receiver"]
        source["audioTiming"] = dict(marker=dict(monoNs="20000000000", session=page["session"],
                                                  generation=1, reason=1),
                                     retainedBytes=100, oldestEventNs="19000000000",
                                     latestEventNs="19000000000", windowStartNs="15000000000",
                                     windowEndNs="30000000000", evictedCount="0",
                                     firstEvictedSeq=None, lastEvictedSeq=None, tailUnknown=True)
        record = page["records"][0]["record"]
        record["kind"] = "AUDIO_TIMING"
        record["data"] = dict(schema="audio_timing_v1", attempted="1", dropped="0",
                              droppedBeforeSequence="0", batchDropped="0",
                              events=[["1", "19000000000", 1, "1", 1, "1000", "4"]])
        for item in page["records"]:
            if item["record"]["kind"] == "CAPTURE_ENDED":
                item["record"]["data"]["audioTiming"] = dict(attempted="1", dropped="0",
                    droppedBeforeSequence="0", batchDropped="0", producersAtClose="0", pendingProducers="0")
        selected = {"sender": [], "receiver": ["video.timing", "audio.timing"]}
        records, cursors = collector.validate_page(page, page["pairId"], self.cursors, flags=selected)
        self.assertEqual("AUDIO_TIMING", records[0]["record"]["kind"])
        self.assertEqual(4, cursors["receiver"])
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)
        record["data"]["schema"] = "audio_timing_v2"
        record["data"]["events"][0][4:] = [22, "2", "100"]
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsolicited audio timing work"):
            collector.validate_page(page, page["pairId"], self.cursors, flags=selected)
        work_selected = dict(sender=[], receiver=selected["receiver"] + ["audio.timing.work"])
        records, _ = collector.validate_page(page, page["pairId"], self.cursors, flags=work_selected)
        self.assertEqual("audio_timing_v2", records[0]["record"]["data"]["schema"])

    def test_audio_start_retention_and_observation_age_survive_collection(self):
        page = copy.deepcopy(self.page)
        record = page["records"][0]["record"]
        record["kind"] = "AUDIO_OUTPUT"
        metrics = dict(schema="audio_start_decision", decision=1, mode=1,
                       positionUs="9007199254740993", delayUs="250000",
                       firstVideoUs=None, releasedVideoUs="9007199254740990",
                       waitedUs="1000", revision="10", flags="15",
                       observationAgeUs=None, retainedDecodedBytes=7680,
                       retainedDecodedPackets=2, encodedQueueBytes=3840,
                       encodedQueuePackets=1)
        record["data"] = dict(stage="sample", reason="none", point="audio_start_wait",
                              ptsUs="9007199254990993", operationId="42", metrics=metrics)
        records, _ = collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)
        self.assertEqual(metrics, records[0]["record"]["data"]["metrics"])

    def test_rejects_mismatched_or_partial_source_identity_and_cursor(self):
        for mutation in ("session", "role", "capture", "cursor"):
            page = copy.deepcopy(self.page)
            item = page["records"][0]
            if mutation == "session":
                del item["record"]["session"]
            elif mutation == "role":
                item["role"] = "sender"
            elif mutation == "capture":
                item["captureId"] = "other"
            else:
                page["receiver"]["nextAfterSeq"] = "0"
            with self.subTest(mutation=mutation), self.assertRaises(collector.DiagnosticError):
                collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)

    def test_unbound_record_stays_unbound_after_pair_binding(self):
        page = copy.deepcopy(self.page)
        item = page["records"][0]
        item["session"] = None
        item["record"].pop("session")
        item["record"].pop("role")
        item["record"]["kind"] = "CAPTURE_STARTED"
        records, _ = collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)
        self.assertIsNone(records[0]["session"])
        self.assertNotIn("session", records[0]["record"])
        self.assertNotIn("role", records[0]["record"])

    def test_rejects_noncanonical_large_integer(self):
        page = copy.deepcopy(self.page)
        page["records"][0]["record"]["seq"] = 9007199254740993
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)

    def test_rejects_inconsistent_loss_accounting(self):
        page = copy.deepcopy(self.page)
        page["sender"]["lossWatermarks"][4] = "1"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)

    def test_rejects_changed_pair_identity(self):
        identity = dict(armGeneration=self.page["armGeneration"],
                        senderCaptureId="unexpected", senderClockId=self.page["senderClockId"])
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_page(self.page, self.page["pairId"], self.cursors, identity, self.flags)

    def test_fetch_accepts_finishing_and_rejects_unknown_receiver_role(self):
        page = copy.deepcopy(self.page)
        page["receiverRole"] = dict(state="finishing", ownershipCleanup="unknown")
        collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)
        page["receiverRole"]["state"] = "unknown"
        with self.assertRaisesRegex(collector.DiagnosticError, "Invalid receiver role state"):
            collector.validate_page(page, page["pairId"], self.cursors, flags=self.flags)

    def test_strict_json_rejects_duplicate_and_excess_depth(self):
        with self.assertRaises(collector.DiagnosticError):
            collector.strict_json(b'{"v":2,"v":2}')
        value = {"v": {}}
        node = value["v"]
        for _ in range(11):
            node["v"] = {}
            node = node["v"]
        with self.assertRaises(collector.DiagnosticError):
            collector.strict_json(json.dumps(value).encode())


class AudioTimingTests(unittest.TestCase):
    def test_explicit_audio_timing_is_not_a_default_and_old_peers_fail(self):
        supported = ["session", "audio.timing"]
        self.assertEqual(["session"], collector.select_flags("receiver", None, supported))
        self.assertEqual(["audio.timing"], collector.select_flags("receiver", ["audio.timing"], supported))
        with self.assertRaises(collector.DiagnosticError):
            collector.select_flags("receiver", ["audio.timing"], ["session"])

    def test_marker_and_receiver_timestamp_bounds_are_strict(self):
        value = dict(marker=dict(monoNs="20000000000", session="77", generation=3, reason=1),
                     retainedBytes=100, oldestEventNs="15000000000", latestEventNs="21000000000",
                     windowStartNs="15000000000", windowEndNs="30000000000",
                     evictedCount="0", firstEvictedSeq=None, lastEvictedSeq=None, tailUnknown=True)
        collector.validate_audio_timing(value, "77")
        for field, invalid in (("windowStartNs", "14999999999"), ("tailUnknown", False),
                               ("retainedBytes", 768 * 1024 + 1)):
            altered = dict(value)
            altered[field] = invalid
            with self.subTest(field=field), self.assertRaises(collector.DiagnosticError):
                collector.validate_audio_timing(altered, "77")
        value["marker"] = None
        value["windowStartNs"] = value["windowEndNs"] = None
        collector.validate_audio_timing(value, "77")

    def test_batch_requires_canonical_bounded_numeric_events(self):
        data = dict(schema="audio_timing_v1", attempted="2", dropped="1", droppedBeforeSequence="0",
                    batchDropped="0", events=[["1", "200", 1, "7", 1, "-1", "2"]])
        collector.validate_audio_batch(data)
        for change in (lambda d: d["events"][0].__setitem__(1, "01"),
                       lambda d: d["events"][0].__setitem__(5, "-0"),
                       lambda d: d["events"].append(d["events"][0]),
                       lambda d: d.__setitem__("schema", "audio_timing_v3")):
            altered = copy.deepcopy(data)
            change(altered)
            with self.assertRaises(collector.DiagnosticError):
                collector.validate_audio_batch(altered)

    def test_worker_boundaries_require_v2_and_known_stage_and_cpu(self):
        data = dict(schema="audio_timing_v2", attempted="3", dropped="0", droppedBeforeSequence="0",
                    batchDropped="0", events=[["1", "200", 1, "7", 22, "2", "100"],
                                             ["2", "250", 1, "7", 23, "2", "105"],
                                             ["3", "260", 1, "0", 24, "3", "-1"]])
        collector.validate_audio_batch(data, work_selected=True)
        split = copy.deepcopy(data)
        split["attempted"] = "4"
        split["events"] = [[str(index + 1), str(300 + index), 2, "0", kind, "8", "100"]
                           for index, kind in enumerate((22, 23, 22, 23))]
        collector.validate_audio_batch(split, work_selected=True)
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsolicited audio timing work"):
            collector.validate_audio_batch(data)
        for change in (lambda d: d.__setitem__("schema", "audio_timing_v1"),
                       lambda d: d["events"][0].__setitem__(4, 25),
                       lambda d: d["events"][0].__setitem__(5, "0"),
                       lambda d: d["events"][0].__setitem__(5, "13"),
                       lambda d: d["events"][0].__setitem__(6, "-2"),
                       lambda d: d["events"][0].__setitem__(6, 100)):
            altered = copy.deepcopy(data)
            change(altered)
            with self.assertRaises(collector.DiagnosticError):
                collector.validate_audio_batch(altered, work_selected=True)

    def test_detail_requires_explicit_negotiation(self):
        data = dict(schema="audio_timing_v3", attempted="3", dropped="0", droppedBeforeSequence="0",
                    batchDropped="0", events=[["1", "200", 1, "7", 22, "13", "100"],
                                             ["2", "250", 1, "7", 25, "1000", "50"],
                                             ["3", "260", 1, "0", 27, "10", "5"]])
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsolicited audio timing detail"):
            collector.validate_audio_batch(data, work_selected=True)
        collector.validate_audio_batch(data, work_selected=True, detail_selected=True)

    def test_owner_requires_explicit_negotiation_and_valid_boundaries(self):
        requested = ["audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner"]
        supported = ["session"] + requested
        self.assertEqual(["session"], collector.select_flags("receiver", None, supported))
        self.assertEqual(requested, collector.select_flags("receiver", requested, supported))
        with self.assertRaises(collector.DiagnosticError):
            collector.select_flags("receiver", requested, supported[:-1])
        with self.assertRaises(collector.DiagnosticError):
            collector.select_flags("receiver", ["audio.timing.owner"], supported)
        data = dict(schema="audio_timing_v4", attempted="2", dropped="0", droppedBeforeSequence="0",
                    batchDropped="0", events=[["1", "200", 1, "0", 30, "3", "1"],
                                             ["2", "250", 1, "0", 31, "3", "1"]])
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsolicited audio timing owner"):
            collector.validate_audio_batch(data, work_selected=True, detail_selected=True)
        collector.validate_audio_batch(data, work_selected=True, detail_selected=True, owner_selected=True)
        data["events"][0][6] = "0"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_audio_batch(data, work_selected=True, detail_selected=True, owner_selected=True)


class SequenceCompletenessTests(unittest.TestCase):
    def test_detail_selection_requires_work_and_rejects_old_peers(self):
        requested = ["audio.timing", "audio.timing.work", "audio.timing.detail"]
        supported = ["session"] + requested
        self.assertEqual(["session"], collector.select_flags("receiver", None, supported))
        self.assertEqual(requested, collector.select_flags("receiver", requested, supported))
        with self.assertRaisesRegex(collector.DiagnosticError, "requires audio.timing.work"):
            collector.select_flags("receiver", ["audio.timing", "audio.timing.detail"], supported)
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsupported requested flags"):
            collector.select_flags("receiver", requested, supported[:-1])

    def test_work_selection_is_explicit_requires_base_and_rejects_old_sender_capabilities(self):
        supported = ["session", "audio.timing", "audio.timing.work"]
        self.assertEqual(["session"], collector.select_flags("receiver", None, supported))
        work = collector.parse_flags("audio.timing,audio.timing.work")
        self.assertEqual(work, collector.select_flags("receiver", work, supported))
        self.assertEqual(["audio.timing"], collector.select_flags(
            "receiver", ["audio.timing"], supported))
        with self.assertRaisesRegex(collector.DiagnosticError, "requires audio.timing"):
            collector.select_flags("receiver", ["audio.timing.work"], supported)
        with self.assertRaisesRegex(collector.DiagnosticError, "Unsupported requested flags"):
            collector.select_flags("receiver", work, ["session", "audio.timing"])

    def test_tail_details_is_explicitly_negotiated_without_changing_legacy_default(self):
        supported = ["session", "tail.details"]
        self.assertEqual(["session"], collector.select_flags("receiver", None, supported))
        self.assertEqual(supported, collector.select_flags("receiver", supported, supported))
        with self.assertRaises(collector.DiagnosticError):
            collector.select_flags("receiver", supported, ["session"])

    def test_unconfirmed_receiver_uses_last_source_watermark_without_forgetting_fetched_records(self):
        tracker = collector.SequenceCompleteness()
        tracker.observe([{"role": "receiver", "record": {"seq": "1"}}])
        result = tracker.finish({"sender": None, "receiver": {
            "latestSeq": "1", "sourceLoss": {"publishedSeq": "3"}, "endConfirmed": False}})["receiver"]
        self.assertEqual([["2", "3"]], result["missingRanges"])
        self.assertFalse(result["sequenceComplete"])

    def test_priority_tail_survives_proxy_fetch_and_reports_source_gaps(self):
        fixture = Path(__file__).resolve().parent.parent / "app" / "build" / "diagnostics-contract" / \
            "receiver-priority-tail-fetch.json"
        self.assertTrue(fixture.is_file(), "Run boundedTailProtectsFailureAfterRoutineBudgetExhaustion first")
        page = json.loads(fixture.read_text(encoding="utf-8"))
        records, _ = collector.validate_page(page, page["pairId"], {"sender": 0, "receiver": 0},
            flags={"sender": ["session"], "receiver": ["session", "audio.output", "tail.details"]})
        receiver = [item["record"] for item in records if item["role"] == "receiver"]
        failure = next(record for record in receiver if record["data"].get("stage") == "failed")
        sequences = [int(record["seq"]) for record in receiver]
        self.assertEqual(sorted(sequences), sequences)
        details = page["receiver"]["terminal"]["tailDetails"]
        self.assertEqual("budget", details["cause"])
        self.assertLess(int(details["unsentFirstSeq"]), int(failure["seq"]))
        tracker = collector.SequenceCompleteness()
        tracker.observe(records)
        observed = tracker.finish(page)["receiver"]
        missing = {n for first, last in observed["missingRanges"]
                   for n in range(int(first), int(last) + 1)}
        published = int(page["receiver"]["sourceLoss"][1])
        self.assertGreater(published, int(page["receiver"]["latestSeq"]))
        self.assertEqual(set(range(1, published + 1)) - set(sequences), missing)
        self.assertIn(int(details["unsentFirstSeq"]), missing)
        self.assertIn(published, missing)
        self.assertNotIn(int(failure["seq"]), missing)

    def test_tail_details_are_typed_and_legacy_absence_remains_valid(self):
        complete = dict(cause=None, stage=None, unsentFirstSeq=None, unsentLastSeq=None,
                        observedUnsentCount="0")
        collector.validate_tail_details(complete, False)
        truncated = dict(cause="budget", stage="delivery", unsentFirstSeq="10",
                         unsentLastSeq="12", observedUnsentCount="2")
        collector.validate_tail_details(truncated, True)
        collector.validate_tail_details(dict(truncated, cause="deadline"), True)
        collector.validate_tail_details(dict(truncated, cause="source_pending", stage="source"), True)
        for invalid in (dict(truncated, stage="source"), dict(truncated, unsentFirstSeq="13"),
                        dict(truncated, observedUnsentCount="not-a-number")):
            with self.assertRaises(collector.DiagnosticError):
                collector.validate_tail_details(invalid, True)

    def test_tracks_initial_internal_and_tail_gaps_per_role(self):
        tracker = collector.SequenceCompleteness()
        tracker.observe([{"role": "sender", "record": {"seq": "2"}},
                         {"role": "receiver", "record": {"seq": "1"}},
                         {"role": "sender", "record": {"seq": "4"}}])
        result = tracker.finish({"sender": {"latestSeq": "5"}, "receiver": {"latestSeq": "1"}})
        self.assertEqual([["1", "1"], ["3", "3"], ["5", "5"]], result["sender"]["missingRanges"])
        self.assertEqual("3", result["sender"]["missingCount"])
        self.assertTrue(result["receiver"]["sequenceComplete"])

    def test_retention_eviction_after_fetch_does_not_create_gap(self):
        tracker = collector.SequenceCompleteness()
        tracker.observe([{"role": "receiver", "record": {"seq": str(n)}} for n in range(1, 5)])
        result = tracker.finish({"sender": None, "receiver": {"latestSeq": "4",
                                "retentionLoss": {"count": "4"}}})
        self.assertTrue(result["receiver"]["sequenceComplete"])

    def test_gap_ranges_are_bounded(self):
        tracker = collector.SequenceCompleteness()
        tracker.observe([{"role": "sender", "record": {"seq": str(n)}} for n in range(2, 82, 2)])
        result = tracker.finish({"sender": {"latestSeq": "80"}, "receiver": None})["sender"]
        self.assertEqual(32, len(result["missingRanges"]))
        self.assertEqual(8, result["omittedRanges"])
        self.assertEqual("40", result["missingCount"])


class LiveFileTests(unittest.TestCase):
    def test_real_64_mib_limit_includes_final_reserve(self):
        path = Path(__file__).with_name("live-test-" + uuid.uuid4().hex)
        try:
            output = collector.LiveFile(path)
            output.write("x" * (collector.LIVE_FILE_LIMIT - collector.LIVE_FINAL_RESERVE))
            with self.assertRaises(collector.LiveFileLimit):
                output.write("x")
            empty_size = len(b'{"type":"live_final","value":{"pad":""}}\n')
            output.final({"pad": "x" * (collector.LIVE_FINAL_RESERVE - empty_size)})
            output.close()
            self.assertEqual(collector.LIVE_FILE_LIMIT, path.stat().st_size)
        finally:
            path.unlink(missing_ok=True)

    def test_open_failure_is_not_hidden(self):
        with mock.patch.object(collector.os, "open", side_effect=OSError("open failed")):
            with self.assertRaises(OSError):
                collector.LiveFile(Path("unused"))

    def test_exact_byte_boundary_reserve_and_exclusive_creation(self):
        path = Path(__file__).with_name("live-test-" + uuid.uuid4().hex)
        try:
            output = collector.LiveFile(path, limit=128, reserve=64)
            output.write("é" * 32)
            with self.assertRaises(collector.LiveFileLimit):
                output.write("x")
            with self.assertRaises(FileExistsError):
                collector.LiveFile(path, limit=128, reserve=64)
            output.final({"complete": False})
            with self.assertRaises(collector.DiagnosticError):
                output.final({"ok": True})
            with self.assertRaises(collector.DiagnosticError):
                output.write("x")
            output.close()
            self.assertLessEqual(path.stat().st_size, 128)
            self.assertEqual(64 + len(b'{"type":"live_final","value":{"complete":false}}\n'), path.stat().st_size)
            if os.name != "nt":
                self.assertEqual(0o600, path.stat().st_mode & 0o777)
        finally:
            path.unlink(missing_ok=True)

    def test_flush_failure_prevents_later_final_and_preserves_error(self):
        path = Path(__file__).with_name("live-test-" + uuid.uuid4().hex)
        try:
            output = collector.LiveFile(path)
            original = output.file
            broken = mock.Mock(wraps=original)
            failure = OSError("flush failed")
            broken.flush.side_effect = failure
            output.file = broken
            output.write("partial")
            with self.assertRaises(OSError) as first:
                output.flush()
            with self.assertRaises(OSError) as again:
                output.final({"complete": True})
            self.assertIs(failure, first.exception)
            self.assertIs(failure, again.exception)
            self.assertEqual(7, output.size)
            original.close()
            self.assertEqual(b"partial", path.read_bytes())
        finally:
            path.unlink(missing_ok=True)

    def test_partial_write_failure_counts_written_bytes(self):
        path = Path(__file__).with_name("live-test-" + uuid.uuid4().hex)
        try:
            output = collector.LiveFile(path, limit=128, reserve=64)
            original = output.file
            broken = mock.Mock(wraps=original)
            failure = OSError("disk full")
            def partial_then_fail(data):
                if output.size == 0:
                    return original.write(data[:2])
                raise failure
            broken.write.side_effect = partial_then_fail
            output.file = broken
            with self.assertRaises(OSError) as first:
                output.write("abcd")
            self.assertEqual(2, output.size)
            with self.assertRaises(OSError) as again:
                output.final({"complete": True})
            self.assertIs(failure, first.exception)
            self.assertIs(failure, again.exception)
            original.close()
            self.assertEqual(b"ab", path.read_bytes())
        finally:
            path.unlink(missing_ok=True)


class CollectorConnectionTests(unittest.IsolatedAsyncioTestCase):
    async def test_unconfirmed_receiver_drain_preserves_later_sender_terminal(self):
        fixture = Path(__file__).resolve().parent.parent / "app" / "build" / "diagnostics-contract" / "receiver-timing-fetch.json"
        if not fixture.is_file():
            self.skipTest("Run DiagnosticVideoTimingTest to generate the v2 fixture")
        page = json.loads(fixture.read_text(encoding="utf-8"))["result"]
        page["state"] = "frozen"
        page["endReason"] = "coverage_lost"
        page["sender"]["nextAfterSeq"] = "3"
        page["receiver"]["nextAfterSeq"] = "4"
        page["receiver"]["endConfirmed"] = False
        page["records"] = [dict(role="sender", session=page["session"],
            captureId=page["senderCaptureId"], clockId=page["senderClockId"],
            record=dict(role="sender", session=page["session"], captureId=page["senderCaptureId"],
                        seq="3", monoNs="3", kind="SESSION", data=dict(stage="failed")))]
        output = io.StringIO()
        completeness = collector.SequenceCompleteness()
        completeness.last = {"sender": 2, "receiver": 4}
        result, cursors = await collector.drain_frozen(None, page["pairId"],
            {"sender": 2, "receiver": 4}, None, asyncio.get_running_loop().time() + 1,
            output, first_page=page, flags={"sender": ["session"], "receiver": ["video.timing"]},
            completeness=completeness)
        event = json.loads(output.getvalue().splitlines()[0])
        self.assertEqual("failed", event["value"]["record"]["data"]["stage"])
        self.assertEqual(3, cursors["sender"])
        self.assertFalse(result["receiver"]["endConfirmed"])

    async def test_status_accepts_finishing_receiver_before_terminal_outcome(self):
        stages = ("socket_accepted", "hello_received", "hello_validated", "hello_reply_queued",
                  "request_received", "owner_admitted", "capture_started", "lane_admitted")
        status = dict(pairId="pair", armGeneration="1", state="covered", session="77",
                      senderCaptureId="sender", senderClockId="sender-clock",
                      receiverCaptureId="receiver", receiverClockId="receiver-clock",
                      bootstrap=dict(session="77", pairId="pair", captureId="receiver",
                                     clockId="receiver-clock", complete=True, loss=False,
                                     stages=[dict(stage=s, monoNs=str(i)) for i, s in enumerate(stages)]),
                      receiverRole=dict(state="finishing", outcome=None, ownershipCleanup="unknown"))

        class Client:
            last_bytes = 100

            async def request(self, operation, args):
                if operation != "STATUS" or args != {"pairId": "pair"}:
                    raise AssertionError("Unexpected status request")
                return status

        class Budget:
            async def reserve(self, deadline):
                return True

            def commit(self, records, size):
                if records != 0 or size != 100:
                    raise AssertionError("Incorrect status delivery accounting")

        output = io.StringIO()
        deadline = asyncio.get_running_loop().time() + 1
        received = await collector.record_status(Client(), output, "pair", {}, deadline, Budget())
        self.assertEqual("finishing", received["receiverRole"]["state"])
        self.assertIsNone(received["receiverRole"]["outcome"])
        self.assertEqual("finishing", json.loads(output.getvalue())["value"]["receiverRole"]["state"])
        for invalid in ("unknown", None, 1, []):
            status["receiverRole"]["state"] = invalid
            with self.subTest(state=invalid), self.assertRaisesRegex(
                    collector.DiagnosticError, "Invalid receiver role state"):
                await collector.record_status(Client(), io.StringIO(), "pair", {}, deadline, Budget())

    async def test_one_v2_connection_arms_and_retrieves_the_pair(self):
        requests = []
        cursor = dict(oldestSeq="0", latestSeq="0", nextAfterSeq="0", hasMore=False, pendingRecords=0)
        sequence_loss = dict(count="0", firstSeq=None, lastSeq=None, exactRange=False)
        drop = dict(count="0", firstMonoNs=None, lastMonoNs=None)
        loss = dict(schema="loss_watermarks", publishedSeq="0", oldestRetainedSeq="0",
                    latestRetainedSeq="0", admission=dict(total="0", **{
                        key: drop for key in ("routine_capacity", "critical_capacity", "closed_capture",
                                              "expired", "oversized_record")}),
                    retention={key: sequence_loss for key in ("routine", "critical", "oversized")})
        sender = dict(**cursor, lossWatermarks=loss, droppedBeforeRetention="0", evictedAfterRetention="0")
        receiver = dict(**cursor, endConfirmed=True, sourceLoss=loss,
                        intakeLoss=sequence_loss, forcedLoss=sequence_loss, retentionLoss=sequence_loss,
                        terminal={"reason": "receiver_retired_stop", "tailTruncated": False,
                                  "tailDetails": dict(cause=None, stage=None, unsentFirstSeq=None,
                                                      unsentLastSeq=None, observedUnsentCount="0")})

        async def serve(reader, writer):
            try:
                while line := await reader.readline():
                    request = json.loads(line)
                    requests.append(request)
                    op = request["op"]
                    if op == "HELLO":
                        result = dict(pairedNextCast=1, clockId="sender-clock",
                                      senderFlags=["session"], receiverFlags=["session", "tail.details"])
                    elif op == "CLOCK":
                        result = dict(clientSendNs=request["args"]["clientSendNs"],
                                      receiveNs="1", sendNs="1", clockId="sender-clock")
                    elif op == "START":
                        result = dict(pairId="pair", armGeneration="1", state="armed",
                                      startedNs="1", expiresNs="1000000000",
                                      senderCaptureId="sender", senderClockId="sender-clock")
                    elif op == "FETCH":
                        result = dict(pairId="pair", armGeneration="1", state="frozen", session="77",
                                      senderCaptureId="sender", senderClockId="sender-clock",
                                      receiverCaptureId="receiver", receiverClockId="receiver-clock",
                                      senderFlags=["session"], receiverFlags=["session", "tail.details"],
                                      sender=sender, receiver=receiver, records=[],
                                      bootstrap=dict(complete=True, loss=False), endReason="session_ended")
                    elif op == "STATUS":
                        stages = ("socket_accepted", "hello_received", "hello_validated", "hello_reply_queued",
                                  "request_received", "owner_admitted", "capture_started", "lane_admitted")
                        result = dict(pairId="pair", armGeneration="1", state="frozen", session="77",
                                      senderCaptureId="sender", senderClockId="sender-clock",
                                      receiverCaptureId="receiver", receiverClockId="receiver-clock",
                                      bootstrap=dict(session="77", pairId="pair", captureId="receiver",
                                          clockId="receiver-clock", complete=True, loss=False,
                                          stages=[dict(stage=s, monoNs=str(i)) for i, s in enumerate(stages)]),
                                      receiverRole=dict(state="finished", outcome=dict(
                                          reason="receiver_retired_stop", endedNs="1", mediaRetirement="succeeded",
                                          ownershipCleanup="unknown", tailTruncated=False,
                                          captureEnd=dict(atNs="1", reason="receiver_retired_stop",
                                                          complete=True, truncated=False),
                                          tailDetails=dict(cause=None, stage=None, unsentFirstSeq=None,
                                                           unsentLastSeq=None, observedUnsentCount="0"))))
                    else:
                        self.fail("Unexpected operation " + op)
                    writer.write(json.dumps(dict(v=2, id=request["id"], op=op, ok=True,
                                                 result=result)).encode() + b"\n")
                    await writer.drain()
            finally:
                writer.close()

        server = await asyncio.start_server(serve, "127.0.0.1", 0)
        path = Path(__file__).resolve().parent.parent / "build" / ("paired-v2-" + uuid.uuid4().hex + ".jsonl")
        try:
            await collector.collect_pair(server.sockets[0].getsockname()[:2], None,
                                         ["session", "tail.details"], 1, path)
            self.assertEqual(["HELLO", "CLOCK", "START", "FETCH", "STATUS", "STATUS"], [r["op"] for r in requests])
            self.assertTrue(all(r["v"] == 2 for r in requests))
            self.assertEqual({"nextSession": True}, requests[2]["args"]["target"])
            self.assertEqual(["session", "tail.details"], requests[2]["args"]["receiverFlags"])
            self.assertEqual("ended", json.loads(path.read_text().splitlines()[-1])["type"])
            self.assertIn('"socket_accepted"', path.read_text())
        finally:
            server.close()
            await server.wait_closed()
            path.unlink(missing_ok=True)


class PassiveIsolationInspectionTests(unittest.IsolatedAsyncioTestCase):
    @staticmethod
    def response(features=None):
        track = dict(revision="1", mode="UNKNOWN", targetMode="NORMAL", transition="idle",
                     experimentSequence=None, experimentCut=None, leaseDeadlineNs=None, leaseRemainingMs=None,
                     coverage="unknown", coverageEpoch=None, coverageRevision="1", track=1, owner=None,
                     normalProof="none", normalProofIdentity=None,
                     currentProof="none", currentProofIdentity=None, normalRecoveryConfirmed=False,
                     eligibility=dict(receiveDrop="unavailable", queueDrop="unavailable", decodeDrop="unavailable"))
        audio = dict(track, track=2, codec=None, normalRecoveryConfirmed=False,
                     eligibility=dict(receiveDrop="unavailable", queueDrop="unavailable", outputDrop="unavailable"))
        return dict(status="available", version=1, revision="1", session="93",
                    acceptedFeatures=features if features is not None else ["diagnostic.isolation.inspect.v1"],
                    sequence="0", experiment=None, tracks=[track, audio])

    async def test_inspection_is_passive_and_reports_current_session(self):
        client = mock.Mock()
        client.request = mock.AsyncMock(side_effect=[{"status": "pending"}, self.response()])
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan", new=mock.AsyncMock(return_value=(client, {}))):
            await collector.inspect_live_isolation(("127.0.0.1", 1), output)
        self.assertEqual(["LIVE_ISOLATION_INSPECT", "LIVE_ISOLATION_INSPECT"],
                         [call.args[0] for call in client.request.await_args_list])
        self.assertEqual("93", json.loads(output.getvalue())["session"])
        client.close.assert_called_once()

    async def test_inspection_rejects_duplicate_features(self):
        client = mock.Mock()
        client.request = mock.AsyncMock(return_value=self.response(["duplicate", "duplicate"]))
        with mock.patch.object(collector.Client, "connect_lan", new=mock.AsyncMock(return_value=(client, {}))):
            with self.assertRaises(collector.DiagnosticError):
                await collector.inspect_live_isolation(("127.0.0.1", 1), io.StringIO())
        client.close.assert_called_once()

    async def test_inspection_does_not_retry_permanent_unavailable(self):
        client = mock.Mock()
        client.request = mock.AsyncMock(return_value={"status": "error", "code": "STATE_UNAVAILABLE"})
        with mock.patch.object(collector.Client, "connect_lan", new=mock.AsyncMock(return_value=(client, {}))):
            with self.assertRaises(collector.DiagnosticError) as error:
                await collector.inspect_live_isolation(("127.0.0.1", 1), io.StringIO())
        self.assertEqual("STATE_UNAVAILABLE", error.exception.code)
        self.assertEqual(1, client.request.await_count)
        client.close.assert_called_once()

    async def test_inspection_deadline_bounds_stalled_request(self):
        client = mock.Mock()
        async def stalled(*_):
            await asyncio.Event().wait()
        client.request = mock.AsyncMock(side_effect=stalled)
        with mock.patch.object(collector.Client, "connect_lan", new=mock.AsyncMock(return_value=(client, {}))):
            start = asyncio.get_running_loop().time()
            with self.assertRaises(collector.DiagnosticError) as error:
                await collector.inspect_live_isolation(("127.0.0.1", 1), io.StringIO())
            self.assertEqual("STATE_UNAVAILABLE", error.exception.code)
            self.assertLess(asyncio.get_running_loop().time() - start, 5)
        client.close.assert_called_once()

    def test_inspection_rejects_incoherent_proof_and_experiment(self):
        response = self.response()
        response["tracks"][1]["normalProof"] = "complete-written"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_isolation_inspection(response)
        response = self.response()
        response["tracks"][1]["experimentSequence"] = "1"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_isolation_inspection(response)
        response = self.response()
        response["tracks"][0]["eligibility"]["queueDrop"] = "eligible"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_isolation_inspection(response)
        response = self.response()
        track = response["tracks"][1]
        track.update(mode="NORMAL", transition="idle", codec="pcm",
                     owner=dict(generation=1, incarnation=1, epoch="1"),
                     currentProof="complete-written",
                     currentProofIdentity=dict(session="93", generation=1, incarnation=1, epoch="1",
                                               audioPtsUs="42", readyNonce=None, audioOrigin=None,
                                               audioOriginEpoch=None))
        collector.validate_isolation_inspection(response)
        track.update(normalRecoveryConfirmed=True, normalProof="complete-written",
                     normalProofIdentity=dict(track["currentProofIdentity"], incarnation=2))
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_isolation_inspection(response)

    def test_compressed_lifecycle_nonce_does_not_require_source_origin(self):
        response = self.response()
        track = response["tracks"][1]
        track.update(mode="NORMAL", transition="idle", codec="opus",
                     owner=dict(generation=1, incarnation=1, epoch="1"), currentProof="complete-written",
                     currentProofIdentity=dict(session="93", generation=1, incarnation=1, epoch="1",
                                               audioPtsUs="42", readyNonce="a" * 32,
                                               audioOrigin=None, audioOriginEpoch=None))
        collector.validate_isolation_inspection(response)
        track["currentProofIdentity"]["readyNonce"] = None
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_isolation_inspection(response)

    async def test_inspection_rejects_oversized_wire_envelope(self):
        reader = asyncio.StreamReader()
        frame = dict(v=2, id="r1", op="LIVE_ISOLATION_INSPECT", ok=True,
                     result=dict(status="pending"), padding="x" * 8192)
        reader.feed_data(json.dumps(frame).encode("utf-8") + b"\n")
        writer = mock.Mock()
        writer.drain = mock.AsyncMock()
        client = collector.Client(reader, writer)
        with self.assertRaisesRegex(collector.DiagnosticError, "envelope exceeds"):
            await client.request("LIVE_ISOLATION_INSPECT")

    async def test_inspection_rejects_oversized_result(self):
        response = self.response()
        response["padding"] = "é" * 4096
        client = mock.Mock()
        client.request = mock.AsyncMock(return_value=response)
        with mock.patch.object(collector.Client, "connect_lan", new=mock.AsyncMock(return_value=(client, {}))):
            with self.assertRaisesRegex(collector.DiagnosticError, "result exceeds"):
                await collector.inspect_live_isolation(("127.0.0.1", 1), io.StringIO())
        client.close.assert_called_once()


class LiveTelemetryTests(unittest.IsolatedAsyncioTestCase):
    async def test_collector_fetches_both_roles_and_discloses_incomplete_coverage(self):
        requests = []
        async def serve(reader, writer):
            try:
                while line := await reader.readline():
                    request = json.loads(line)
                    requests.append(request)
                    op, args = request["op"], request["args"]
                    if op == "HELLO":
                        result = dict(access="lan", clockId="1" * 32,
                                      connectionId="2" * 32, liveTelemetry=1)
                    elif op == "LIVE_INSPECT":
                        result = dict(session="93", delivery="latest", receiver="available",
                                      coverage=dict(telemetry=True, liveSummaryV1=False, cumulativeAudio=False,
                                                    cumulativeVideo=False, diagnosticLogs=False))
                    else:
                        result = dict(session="93", role=args["role"], status="available",
                                      batch=dict(state="session-telemetry", message="metadata", seq="2"),
                                      arrivalNs="100", sequenceGap=None, stagingDropped="1")
                    writer.write(json.dumps(dict(v=2, id=request["id"], op=op, ok=True,
                                                 result=result)).encode() + b"\n")
                    await writer.drain()
            finally:
                writer.close()

        server = await asyncio.start_server(serve, "127.0.0.1", 0)
        output = io.StringIO()
        try:
            await collector.collect_live_telemetry(server.sockets[0].getsockname()[:2], 0.01, output)
            lines = [json.loads(line) for line in output.getvalue().splitlines()]
            self.assertTrue(lines[0]["incomplete"])
            self.assertFalse(lines[0]["coverage"]["diagnosticLogs"])
            self.assertEqual(["sender", "receiver"], [line["role"] for line in lines[1:]])
            self.assertEqual("1", lines[2]["stagingDropped"])
            self.assertEqual(["HELLO", "LIVE_INSPECT", "LIVE_FETCH", "LIVE_FETCH"],
                             [request["op"] for request in requests])
            self.assertEqual([{}, {},
                              dict(session="93", role="sender", afterSeq="0"),
                              dict(session="93", role="receiver", afterSeq="0")],
                             [request["args"] for request in requests])
        finally:
            server.close()
            await server.wait_closed()

    def test_validation_rejects_stale_identity_and_false_loss_report(self):
        page = dict(session="93", role="receiver", status="available",
                    batch=dict(state="session-telemetry", message="metadata", seq="5"),
                    arrivalNs="100", sequenceGap="2", stagingDropped="1")
        self.assertEqual(5, collector.validate_live_telemetry(page, "93", "receiver", 2))
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_live_telemetry(page, "94", "receiver", 2)
        page["sequenceGap"] = "0"
        with self.assertRaises(collector.DiagnosticError):
            collector.validate_live_telemetry(page, "93", "receiver", 2)


class LiveRecordTests(unittest.IsolatedAsyncioTestCase):
    async def test_video_baseline_and_restoration_require_distinct_proofs(self):
        for unsupported in (False, True):
            with self.subTest(unsupported=unsupported):
                class Clock:
                    now = 0.0
                    def time(clock):
                        return clock.now
                    async def sleep(clock, seconds):
                        clock.now += seconds
                clock = Clock()
                calls = []
                watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                             [["0", None, None, False] for _ in range(3)]]

                class FakeClient:
                    cut_seen = False
                    restore_polls = 0
                    async def request(client, op, args=None):
                        if op == "LIVE_ARM":
                            return dict(status="armed")
                        if op == "LIVE_INSPECT":
                            return dict(session="93")
                        if op == "LIVE_SET_MODE":
                            calls.append((args["sequence"], args["cut"]))
                            if args["cut"] != "NORMAL":
                                client.cut_seen = True
                                return dict(status="unsupported" if unsupported else "accepted",
                                            pending=False,
                                            effectiveMode="NORMAL" if unsupported else args["cut"],
                                            metrics=dict(normalOutputReady=unsupported,
                                                         normalRecoveryConfirmed=unsupported))
                            if client.cut_seen:
                                client.restore_polls += 1
                            restored = unsupported or client.restore_polls >= 2
                            return dict(status="accepted", pending=False, effectiveMode="NORMAL",
                                        metrics=dict(normalOutputReady=True,
                                                     normalRecoveryConfirmed=restored))
                        role = args["role"]
                        result = dict(status="pending", session="93", captureId=role + "-capture",
                                      clockId=role + "-clock", watermarks=watermark)
                        if role == "receiver":
                            result["startCoverage"] = "prearmed"
                        return result
                    def close(client):
                        pass

                output = io.StringIO()
                with mock.patch.object(collector.Client, "connect_lan",
                                       new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
                     mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
                     mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
                    await collector.collect_live_records(("localhost", 1), 6, output, video_cut="QUEUE_DROP")
                events = list(map(json.loads, output.getvalue().splitlines()))
                self.assertIn(("2", "QUEUE_DROP"), calls)
                self.assertTrue(any(event.get("phase") == "A1" and event.get("effective") is True
                                    for event in events))
                a2 = [event for event in events if event["type"] == "live-isolation-phase" and
                      event.get("phase") == "A2" and event.get("effective") is True]
                if unsupported:
                    self.assertFalse(a2, "stale proof after an unsupported cut is not restoration")
                else:
                    results = [event["result"] for event in events if event["type"] == "live-isolation"
                               and event.get("phase") == "A2"]
                    self.assertFalse(results[0]["metrics"]["normalRecoveryConfirmed"])
                    self.assertTrue(results[1]["metrics"]["normalRecoveryConfirmed"])
                    self.assertEqual(1, len(a2))

    async def test_live_arm_error_stops_before_inspection(self):
        client = mock.Mock()
        client.request = mock.AsyncMock(side_effect=collector.DiagnosticError(
            "LIVE_ARM rejected: UNSUPPORTED", code="UNSUPPORTED"))
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(client, {}))) as connect:
            with self.assertRaisesRegex(collector.DiagnosticError, "LIVE_ARM rejected: UNSUPPORTED"):
                await collector.collect_live_records(("localhost", 1), 1, io.StringIO())
        connect.assert_awaited_once_with(("localhost", 1), required_capability="liveRecordProxy")
        client.request.assert_awaited_once_with("LIVE_ARM", {"waitMs": 180000})
        client.close.assert_called_once_with()

    async def test_admission_busy_retries_same_mode_and_fetch_cursor_without_extending_deadlines(self):
        for sustained in (False, True):
            with self.subTest(sustained=sustained):
                class Clock:
                    now = 0.0
                    def time(clock):
                        return clock.now
                    async def sleep(clock, seconds):
                        clock.now += seconds
                clock = Clock()
                calls = []
                fetches = []
                watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                             [["0", None, None, False] for _ in range(3)]]

                class FakeClient:
                    rejected_mode = False
                    rejected_fetch = False
                    async def request(client, op, args=None):
                        if op == "LIVE_ARM":
                            return dict(status="armed")
                        if op == "LIVE_INSPECT":
                            return dict(session="93")
                        if op == "LIVE_SET_MODE":
                            calls.append((args["sequence"], args["cut"]))
                            if args["cut"] == "QUEUE_DROP" and not client.rejected_mode:
                                client.rejected_mode = True
                                raise collector.DiagnosticError("admission rejected", code="BUSY")
                            return dict(status="accepted", pending=False, effectiveMode=args["cut"],
                                        metrics=dict(normalRecoveryConfirmed=args["cut"] == "NORMAL"))
                        if op != "LIVE_RECORD_FETCH":
                            raise AssertionError("Unexpected operation " + op)
                        role = args["role"]
                        if role == "receiver":
                            fetches.append(args.copy())
                            if sustained or not client.rejected_fetch:
                                client.rejected_fetch = True
                                raise collector.DiagnosticError("admission rejected", code="BUSY")
                        result = dict(status="pending", session="93", captureId=role + "-capture",
                                      clockId=role + "-clock", watermarks=watermark)
                        if role == "receiver":
                            result["startCoverage"] = "prearmed"
                        return result
                    def close(client):
                        pass

                output = io.StringIO()
                with mock.patch.object(collector.Client, "connect_lan",
                                       new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
                     mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
                     mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
                    if sustained:
                        with self.assertRaisesRegex(collector.DiagnosticError,
                                                    "receiver live record source timed out"):
                            await collector.collect_live_records(("localhost", 1), 20, output,
                                                                 video_cut="QUEUE_DROP")
                        self.assertLess(clock.now, 11)
                    else:
                        await collector.collect_live_records(("localhost", 1), 6, output,
                                                             video_cut="QUEUE_DROP")
                        cut_at = calls.index(("2", "QUEUE_DROP"))
                        self.assertEqual([("2", "QUEUE_DROP")] * 2, calls[cut_at:cut_at + 2])
                        self.assertIn(("3", "NORMAL"), calls)
                        events = list(map(json.loads, output.getvalue().splitlines()))
                        self.assertTrue(any(event.get("phase") == "A2" and event.get("effective")
                                            for event in events))
                        self.assertEqual("duration", events[-1]["reason"])
                        self.assertEqual({"sender": "unknown", "receiver": "unknown"},
                                         events[-1]["tailStatus"])
                        self.assertLess(clock.now, 6.1)
                self.assertGreater(len(fetches), 1)
                self.assertTrue(all(fetch == fetches[0] for fetch in fetches))

    async def test_audio_cut_selects_audio_for_normal_cut_and_restore(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        calls = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            cut_started = False
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    calls.append((args["track"], args["cut"]))
                    if args["cut"] != "NORMAL":
                        client.cut_started = True
                    return dict(status="accepted", pending=False, effectiveMode=args["cut"],
                                metrics=dict(normalOutputReady=args["cut"] == "NORMAL",
                                             normalRecoveryConfirmed=client.cut_started and
                                             args["cut"] == "NORMAL"))
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 6, output, audio_cut="QUEUE_DROP")
        self.assertIn((2, "NORMAL"), calls)
        self.assertIn((2, "QUEUE_DROP"), calls)
        self.assertTrue(all(track == 2 for track, _ in calls))
        events = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertTrue(any(event.get("phase") == "A2" and event.get("effective") is True for event in events))

    async def test_restore_retries_current_normal_after_receiver_busy_and_drains_tail(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        calls = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            latest_sequence = 0
            normal_polls = 0
            recovered = False
            tail_fetches = {"sender": 0, "receiver": 0}
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    calls.append((args["sequence"], args["cut"]))
                    sequence = int(args["sequence"])
                    if sequence < client.latest_sequence:
                        raise collector.DiagnosticError("old sender request", code="STALE_SEQUENCE")
                    client.latest_sequence = sequence
                    if sequence == 3:
                        client.normal_polls += 1
                        if client.normal_polls == 1:
                            return dict(status="pending", pending=True, effectiveMode=None)
                        if client.normal_polls == 2:
                            return dict(status="error", code="BUSY")
                        client.recovered = client.normal_polls >= 4
                        return dict(status="accepted", pending=not client.recovered,
                                    effectiveMode="NORMAL" if client.recovered else "UNKNOWN",
                                    metrics=dict(normalRecoveryConfirmed=client.recovered))
                    return dict(status="accepted", pending=False, effectiveMode=args["cut"],
                                metrics=dict(normalRecoveryConfirmed=args["cut"] == "NORMAL"))
                if op != "LIVE_RECORD_FETCH":
                    raise AssertionError("Unexpected operation " + op)
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if client.recovered:
                    client.tail_fetches[role] += 1
                    result["tailState"] = "draining"
                    if client.tail_fetches[role] >= 2:
                        result["status"] = "ended"
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass

        client = FakeClient()
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 6, output, video_cut="DECODE_DROP")
        first_restore = calls.index(("3", "NORMAL"))
        self.assertIn(("2", "DECODE_DROP"), calls[:first_restore])
        self.assertEqual([("3", "NORMAL")] * 4, calls[first_restore:])
        events = list(map(json.loads, output.getvalue().splitlines()))
        results = [event["result"] for event in events
                   if event["type"] == "live-isolation" and event["phase"] == "A2"]
        self.assertEqual(dict(status="error", code="BUSY"), results[1])
        self.assertTrue(results[2]["pending"])
        self.assertFalse(results[2]["metrics"]["normalRecoveryConfirmed"])
        self.assertFalse(results[3]["pending"])
        self.assertTrue(results[3]["metrics"]["normalRecoveryConfirmed"])
        self.assertTrue(any(event.get("phase") == "A2" and event.get("effective") is True
                            for event in events))
        self.assertEqual({"sender": 2, "receiver": 2}, client.tail_fetches)
        self.assertEqual("session_ended", events[-1]["reason"])
        self.assertEqual({"sender": "drained", "receiver": "drained"}, events[-1]["tailStatus"])

    async def test_restore_refreshes_pending_cut_when_normal_is_busy(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        calls = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            cut_complete = False
            busy_seen = False
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    calls.append((args["sequence"], args["cut"]))
                    if args["cut"] == "DECODE_DROP":
                        if client.busy_seen:
                            client.cut_complete = True
                        return dict(status="accepted", pending=not client.cut_complete,
                                    effectiveMode="DECODE_DROP" if client.cut_complete else "UNKNOWN")
                    if args["sequence"] != "1" and not client.cut_complete:
                        client.busy_seen = True
                        raise collector.DiagnosticError("busy", code="BUSY")
                    return dict(status="accepted", pending=False, effectiveMode="NORMAL",
                                metrics=dict(normalRecoveryConfirmed=True))
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 6, output, video_cut="DECODE_DROP")
        first_restore = calls.index(("3", "NORMAL"))
        self.assertEqual([("3", "NORMAL"), ("2", "DECODE_DROP"), ("3", "NORMAL")],
                         calls[first_restore:first_restore + 3])
        self.assertTrue(any(line.get("phase") == "A2" and line.get("effective") is True
                            for line in map(json.loads, output.getvalue().splitlines())))

    async def test_isolation_stops_mode_polling_and_drains_retired_tail(self):
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        for mode_ended in (False, True):
            class FakeClient:
                modes = 0
                fetches = {"sender": 0, "receiver": 0}
                async def request(client, op, args=None):
                    if op == "LIVE_ARM":
                        return dict(status="armed")
                    if op == "LIVE_INSPECT":
                        return dict(session="93")
                    if op == "LIVE_SET_MODE":
                        client.modes += 1
                        if mode_ended:
                            raise collector.DiagnosticError("ended", code="SESSION_ENDED")
                        return dict(status="accepted", pending=True, effectiveMode="UNKNOWN")
                    role = args["role"]
                    client.fetches[role] += 1
                    result = dict(status="pending" if client.fetches[role] == 1 else "ended",
                                  session="93", captureId=role + "-capture",
                                  clockId=role + "-clock", watermarks=watermark, tailState="draining")
                    if role == "receiver":
                        result["startCoverage"] = "prearmed"
                    return result
                def close(client):
                    pass
            client = FakeClient()
            output = io.StringIO()
            with mock.patch.object(collector.Client, "connect_lan",
                                   new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))):
                await collector.collect_live_records(("localhost", 1), 1, output, video_cut="DECODE_DROP")
            self.assertEqual(1, client.modes)
            self.assertEqual({"sender": 2, "receiver": 2}, client.fetches)
            self.assertEqual({"sender": "drained", "receiver": "drained"},
                             json.loads(output.getvalue().splitlines()[-1])["tailStatus"])

    async def test_video_cut_never_starts_without_confirmed_normal_recovery(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        cuts = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    cuts.append(args["cut"])
                    return dict(status="accepted", pending=False, effectiveMode="NORMAL",
                                metrics=dict(normalRecoveryConfirmed=False))
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 3, io.StringIO(), video_cut="QUEUE_DROP")
        self.assertTrue(cuts)
        self.assertEqual({"NORMAL"}, set(cuts))

    def test_isolation_compares_actual_sender_boundaries_without_inventing_alignment(self):
        video = dict(generation=3, partial=False, concurrentGenerationChange=False,
                     contentionDrops="0", counterOverflow="0",
                     stages=dict(encoded="9", queued="8", rejected="1", written="7"))
        event = dict(role="sender", record=dict(kind="LIVE_SUMMARY", seq="4", data=dict(video=video)))
        result = collector.isolation_sender_evidence(event, "93")
        self.assertEqual("9", result["encodedUnits"])
        self.assertEqual("9", result["completedQueueOffers"])
        self.assertEqual("7", result["wholeMessageSentUnits"])
        self.assertEqual("unknown", result["comparison"])
        self.assertIsNone(result["inFlightOffers"])
        video["partial"] = True
        video["stages"] = dict(encoded="9")
        result = collector.isolation_sender_evidence(event, "93")
        self.assertIsNone(result["completedQueueOffers"])
        self.assertIsNone(result["wholeMessageSentUnits"])

    async def test_video_cut_restores_before_fixed_lease_and_keeps_polling(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        mode_calls = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    mode_calls.append((clock.now, args["cut"]))
                    return dict(status="accepted", pending=False, effectiveMode=args["cut"],
                                metrics=dict(normalRecoveryConfirmed=args["cut"] == "NORMAL"))
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass

        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 180, output, video_cut="DECODE_DROP")
        drop = [when for when, cut in mode_calls if cut == "DECODE_DROP"]
        normal = [when for when, cut in mode_calls if cut == "NORMAL" and when > drop[0]]
        self.assertGreater(len(drop), 1)
        self.assertTrue(normal)
        self.assertGreaterEqual(normal[0], drop[0] + 20)
        self.assertLess(normal[0], drop[0] + 21)
        phases = [json.loads(line) for line in output.getvalue().splitlines()
                  if json.loads(line).get("type") == "live-isolation-phase"]
        self.assertEqual("UNKNOWN", phases[0]["mode"])
        self.assertTrue(all(phase["comparison"] == "unknown" for phase in phases))

    async def test_video_cut_observed_expiry_requests_early_restore(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        calls = []
        watermark = ["live1", "0", "0", "0", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                if op == "LIVE_SET_MODE":
                    calls.append((clock.now, args["cut"]))
                    mode = args["cut"]
                    if mode == "DECODE_DROP" and clock.now >= 62:
                        mode = "UNKNOWN"
                    return dict(status="accepted", pending=False, effectiveMode=mode,
                                metrics=dict(normalRecoveryConfirmed=mode == "NORMAL"))
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(client):
                pass

        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 180, output, video_cut="DECODE_DROP")
        normal = [when for when, cut in calls if cut == "NORMAL" and when >= 60]
        self.assertTrue(normal)
        self.assertLess(normal[0], 63)
        phases = [json.loads(line) for line in output.getvalue().splitlines()
                  if json.loads(line).get("type") == "live-isolation-phase"]
        self.assertTrue(any(phase["phase"] == "B" and phase["mode"] == "UNKNOWN" and
                            not phase["effective"] for phase in phases))

    async def test_disconnect_after_first_chunk_preserves_latest_watermarks(self):
        watermark = ["live1", "7", "1", "7", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            def __init__(self):
                self.calls = {"sender": 0, "receiver": 0}

            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                self.calls[role] += 1
                if role == "sender" and self.calls[role] > 1:
                    raise collector.DiagnosticError("cast ended", code="SESSION_ENDED")
                if role == "sender":
                    return dict(status="available", session="93", captureId="sender-capture",
                        clockId="sender-clock", watermarks=watermark,
                        chunk=dict(session="93", captureId="sender-capture", seq="1", offset=0,
                                   total=3000, data=collector.base64.b64encode(b"x" * 2048).decode()))
                return dict(status="pending", startCoverage="prearmed")

            def close(self):
                pass

        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))):
            await collector.collect_live_records(("localhost", 1), 1, output)

        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        final = lines[-1]
        self.assertEqual(watermark, final["sourceWatermarks"]["sender"])
        self.assertIsNone(final["sourceWatermarks"]["receiver"])
        self.assertEqual(dict(seq="1", bytes=2048, total=3000), final["partialRecords"]["sender"])
        self.assertEqual("fenced", final["tailStatus"]["sender"])
        self.assertTrue(final["tailUnknown"])

    async def test_ended_response_replaces_source_watermarks_in_final_line(self):
        def watermark(published):
            return ["live1", str(published), "1", str(published), "0",
                    [["0", None, None] for _ in range(5)],
                    [["0", None, None, False] for _ in range(3)]]

        initial = watermark(1)
        latest = {"sender": watermark(4), "receiver": watermark(5)}

        class Clock:
            now = 0.0
            def time(clock):
                return clock.now

        clock = Clock()

        async def advance(seconds):
            clock.now += seconds

        class FakeClient:
            def __init__(self):
                self.calls = {"sender": 0, "receiver": 0}

            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                self.calls[role] += 1
                status = "pending" if self.calls[role] == 1 else "ended"
                result = dict(status=status, session="93", captureId=role + "-capture",
                              clockId=role + "-clock",
                              watermarks=initial if status == "pending" else latest[role])
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result

            def close(self):
                pass

        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=advance):
            await collector.collect_live_records(("localhost", 1), 1, output)

        final = json.loads(output.getvalue().splitlines()[-1])
        self.assertEqual(latest, final["sourceWatermarks"])
        self.assertEqual({"sender": "drained", "receiver": "drained"}, final["tailStatus"])
        self.assertTrue(final["tailUnknown"])

    def test_decodes_real_sender_and_receiver_recorder_batches(self):
        fixture = Path(__file__).resolve().parent.parent / "app" / "build" / "diagnostics-contract" / "live-record-batches.json"
        if not fixture.is_file():
            self.skipTest("Run DiagnosticRecorderTest to generate the batch contract")
        for role, page in json.loads(fixture.read_text(encoding="utf-8")).items():
            assembler = collector.LiveRecordAssembler("945", role)
            records = assembler.accept_batch(page)
            self.assertEqual(page["batch"]["count"], len(records))
            self.assertEqual(page["batch"]["lastSeq"], records[-1]["record"]["seq"])
            self.assertTrue(all(line["sequenceGap"] == "0" for line in records[1:]))
            self.assertTrue(any(line["record"]["kind"] == "LIVE_SUMMARY" for line in records))

    async def test_sustained_rates_with_receiver_pending_roundtrips_and_network_time(self):
        class Clock:
            now = 0.0
            def time(clock):
                return clock.now
            async def sleep(clock, seconds):
                clock.now += seconds
        clock = Clock()
        starts = []
        rates = dict(sender=55, receiver=180)
        receiver_pending = False

        class FakeClient:
            async def request(client, op, args=None):
                nonlocal receiver_pending
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                starts.append(clock.now)
                clock.now += .035
                role = args["role"]
                if role == "receiver":
                    receiver_pending = not receiver_pending
                    if receiver_pending:
                        return dict(status="pending", startCoverage="prearmed")
                after = int(args["afterSeq"])
                produced = int(clock.now * rates[role])
                # Conservative 64-record pages: receiver still requires two RPCs per completed page.
                count = min(64, produced - after)
                records = [dict(session="93", captureId=role + "-capture", role=role, seq=str(n),
                                kind="LIVE_SUMMARY" if n % (rates[role] * 5) == 0 else "AUDIO_QUEUE",
                                data=dict(count=str(n))) for n in range(after + 1, after + count + 1)]
                page = self.batch_page(role, records if count >= 8 else None)
                page["watermarks"][1] = page["watermarks"][3] = str(produced)
                if count < 8:
                    page.pop("batch")
                    if count == 0:
                        page["status"] = "pending"
                    else:
                        raw = json.dumps(records[0], separators=(",", ":")).encode()
                        page["chunk"] = dict(session="93", captureId=role + "-capture",
                                             seq=records[0]["seq"], offset=0, total=len(raw),
                                             data=collector.base64.b64encode(raw).decode())
                if role == "receiver":
                    page["startCoverage"] = "prearmed"
                return page
            def close(client):
                pass
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "get_running_loop", return_value=clock), \
             mock.patch.object(collector.asyncio, "sleep", new=clock.sleep):
            await collector.collect_live_records(("localhost", 1), 100, output)
        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        for role, rate in rates.items():
            records = [line for line in lines if line["type"] == "live-record" and line["role"] == role]
            self.assertGreaterEqual(len(records), 99 * rate, role)
            self.assertTrue(all(line["sequenceGap"] == "0" for line in records[1:]))
            self.assertGreaterEqual(sum(line["record"]["kind"] == "LIVE_SUMMARY" for line in records), 19)
        self.assertFalse(any(line["type"] == "live-records-skipped" for line in lines))
        self.assertTrue(all(b - a >= .0625 - 1e-8 for a, b in zip(starts, starts[1:])))
        self.assertLessEqual(len(starts), 1602)
        self.assertEqual("duration", lines[-1]["reason"])
        self.assertTrue(lines[-1]["tailUnknown"])

    @staticmethod
    def batch_page(role, records=None):
        capture = role + "-capture"
        records = records or [dict(session="93", captureId=capture, role=role, seq=str(n),
                                  kind="LIVE_SUMMARY" if n == 64 else "AUDIO_QUEUE",
                                  data=dict(count=str(n))) for n in range(1, 129)]
        raw = b"".join(json.dumps(record, separators=(",", ":")).encode() + b"\n" for record in records)
        return dict(status="available", session="93", captureId=capture, clockId=role + "-clock",
                    watermarks=["live1", "128", "1", "128", "0",
                                [["0", None, None] for _ in range(5)],
                                [["0", None, None, False] for _ in range(3)]],
                    batch=dict(session="93", captureId=capture, firstSeq=records[0]["seq"],
                               lastSeq=records[-1]["seq"], count=len(records), rawBytes=len(raw),
                               data=collector.base64.b64encode(collector.zlib.compress(raw, 1)).decode()))

    async def test_collects_both_batched_sources_in_order_with_summaries_and_tail(self):
        calls = dict(sender=0, receiver=0)
        class FakeClient:
            async def request(client, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                calls[role] += 1
                page = self.batch_page(role)
                if calls[role] > 1:
                    self.assertEqual("128", args["afterSeq"])
                    page.pop("batch")
                    page["status"] = "ended"
                if role == "receiver":
                    page["startCoverage"] = "prearmed"
                return page
            def close(client):
                pass
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "sleep", new=mock.AsyncMock()):
            await collector.collect_live_records(("localhost", 1), 1, output)
        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        for role in calls:
            records = [line for line in lines if line["type"] == "live-record" and line["role"] == role]
            self.assertEqual(128, len(records))
            self.assertEqual([str(n) for n in range(1, 129)], [line["record"]["seq"] for line in records])
            self.assertTrue(all(line["sequenceGap"] == "0" for line in records[1:]))
            self.assertEqual(1, sum(line["record"]["kind"] == "LIVE_SUMMARY" for line in records))
        self.assertEqual(dict(sender="drained", receiver="drained"), lines[-1]["tailStatus"])

    def test_batch_rejects_bombs_trailing_bytes_identity_and_order_before_advancing_cursor(self):
        valid = self.batch_page("receiver")
        variants = []
        for key, value in (("rawBytes", 1), ("rawBytes", 65537), ("count", 129),
                           ("firstSeq", "2"), ("captureId", "replacement")):
            page = copy.deepcopy(valid)
            page["batch"][key] = value
            variants.append(page)
        trailing = copy.deepcopy(valid)
        compressed = collector.base64.b64decode(trailing["batch"]["data"])
        trailing["batch"]["data"] = collector.base64.b64encode(compressed + b"x").decode()
        variants.append(trailing)
        raw = collector.zlib.decompress(compressed)
        records = [json.loads(line) for line in raw.splitlines()]
        variants.append(self.batch_page("receiver", list(reversed(records))))
        records[100]["role"] = "sender"
        variants.append(self.batch_page("receiver", records))
        for page in variants:
            with self.subTest(batch=page["batch"].keys()):
                assembler = collector.LiveRecordAssembler("93", "receiver")
                with self.assertRaises(collector.DiagnosticError):
                    assembler.accept_batch(page)
                self.assertEqual(0, assembler.after)

    async def test_summary_catchup_reports_skipped_retained_and_sequence_range(self):
        watermark = ["live1", "100", "1", "100", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                result = dict(status="ended", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                if args["afterSeq"] == "0":
                    record = dict(kind="LIVE_SUMMARY", data=dict(schema="live_summary_v1"),
                                  role=role, session="93", captureId=role + "-capture", seq="100")
                    raw = json.dumps(record, separators=(",", ":")).encode()
                    result.update(status="available", selectionSkipped="79",
                                  chunk=dict(session="93", captureId=role + "-capture", seq="100",
                                             offset=0, total=len(raw),
                                             data=collector.base64.b64encode(raw).decode()))
                return result
            def close(self):
                pass
        output = io.StringIO()
        sleep = mock.AsyncMock()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "sleep", new=sleep):
            await collector.collect_live_records(("localhost", 1), 1, output)
        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        skipped = [line for line in lines if line["type"] == "live-records-skipped"]
        self.assertEqual({"sender", "receiver"}, {line["role"] for line in skipped})
        for line in skipped:
            self.assertEqual(("1", "99", "79", "99"),
                             (line["firstSeq"], line["lastSeq"], line["retainedSkipped"], line["rangeCount"]))
        self.assertEqual(2, sum(line["type"] == "live-record" and
                                line["record"]["kind"] == "LIVE_SUMMARY" for line in lines))
        self.assertEqual({"sender": "drained", "receiver": "drained"}, lines[-1]["tailStatus"])
        self.assertTrue(sleep.await_count > 0)
        self.assertTrue(all(0 < call.args[0] <= .0625 for call in sleep.await_args_list))

    async def test_first_inspection_after_short_cast_drains_both_tails(self):
        watermark = ["live1", "1", "1", "1", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                result = dict(status="ended", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark, tailState="draining")
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(self):
                pass
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(FakeClient(), dict(liveRecordProxy=1)))):
            await collector.collect_live_records(("localhost", 1), 1, output)
        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual({"sender": "drained", "receiver": "drained"}, lines[-1]["tailStatus"])
        self.assertEqual("session_ended", lines[-1]["reason"])
        self.assertEqual([], lines[-1]["unannouncedSources"])

    async def test_retirement_reports_drained_sender_and_incomplete_receiver(self):
        watermark = ["live1", "1", "1", "1", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        class FakeClient:
            def __init__(self, error):
                self.calls = {"sender": 0, "receiver": 0}
                self.error = error
            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                self.calls[role] += 1
                if self.calls[role] > 1 and role == "receiver":
                    raise collector.DiagnosticError("incomplete", code=self.error)
                result = dict(status="ended" if self.calls[role] > 1 else "pending",
                              session="93", captureId=role, clockId="clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result
            def close(self):
                pass
        for error, status in (("TAIL_TRUNCATED", "truncated"), ("TAIL_TIMEOUT", "timeout"),
                              ("TAIL_TRANSPORT_FAILED", "transport_failed")):
            with self.subTest(error=error):
                output = io.StringIO()
                with mock.patch.object(collector.Client, "connect_lan",
                                       new=mock.AsyncMock(return_value=(FakeClient(error), dict(liveRecordProxy=1)))), \
                     mock.patch.object(collector.asyncio, "sleep", new=mock.AsyncMock()):
                    await collector.collect_live_records(("localhost", 1), 1, output)
                final = json.loads(output.getvalue().splitlines()[-1])
                self.assertEqual("session_ended", final["reason"])
                self.assertEqual(dict(sender="drained", receiver=status), final["tailStatus"])
                self.assertTrue(final["tailUnknown"])

    async def test_precast_wait_then_retirement_emits_incomplete_final(self):
        watermark = ["live1", "1", "1", "1", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            def __init__(self):
                self.inspects = 0
                self.fetches = 0
                self.closed = False

            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    self.inspects += 1
                    if self.inspects == 1:
                        raise collector.DiagnosticError("no cast", code="SESSION_ENDED")
                    return dict(session="93")
                self.fetches += 1
                if self.fetches == 3:
                    raise collector.DiagnosticError("cast ended", code="SESSION_ENDED")
                role = args["role"]
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "receiver":
                    result["startCoverage"] = "prearmed"
                return result

            def close(self):
                self.closed = True

        client = FakeClient()
        output = io.StringIO()
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))), \
             mock.patch.object(collector.asyncio, "sleep", new=mock.AsyncMock()):
            await collector.collect_live_records(("localhost", 1), 1, output)
        lines = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual("live-records-waiting", lines[0]["type"])
        self.assertEqual(2, client.inspects)
        self.assertEqual({"sender", "receiver"}, {line["role"] for line in lines
                                                  if line["type"] == "live-record-source"})
        self.assertEqual("session_ended", lines[-1]["reason"])
        self.assertTrue(lines[-1]["tailUnknown"])
        self.assertEqual([], lines[-1]["pendingRequests"])
        self.assertEqual([], lines[-1]["unannouncedSources"])
        self.assertTrue(client.closed)

    async def test_wait_propagates_errors_other_than_no_cast(self):
        client = mock.Mock()
        client.request = mock.AsyncMock(side_effect=[dict(status="armed"),
            collector.DiagnosticError("denied", code="BUSY")])
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))):
            with self.assertRaisesRegex(collector.DiagnosticError, "denied"):
                await collector.collect_live_records(("localhost", 1), 1, io.StringIO())
        client.close.assert_called_once()

    async def test_wait_times_out_without_a_cast(self):
        client = mock.Mock()
        async def request(op, args=None):
            if op == "LIVE_ARM":
                return dict(status="armed")
            raise collector.DiagnosticError("no cast", code="SESSION_ENDED")
        client.request = mock.AsyncMock(side_effect=request)
        with mock.patch.object(collector.Client, "connect_lan",
                               new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))):
            with self.assertRaisesRegex(collector.DiagnosticError, "No admitted cast"):
                await collector.collect_live_records(("localhost", 1), 1, io.StringIO(), wait=.01)
        client.close.assert_called_once()

    async def test_unannounced_source_fails_and_partial_record_is_reported(self):
        watermark = ["live1", "1", "1", "1", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]

        class FakeClient:
            def __init__(self, announce_receiver):
                self.announce_receiver = announce_receiver
                self.closed = False

            async def request(self, op, args=None):
                if op == "LIVE_ARM":
                    return dict(status="armed")
                if op == "LIVE_INSPECT":
                    return dict(session="93")
                role = args["role"]
                if role == "receiver" and not self.announce_receiver:
                    return dict(status="pending", startCoverage="prearmed")
                result = dict(status="pending", session="93", captureId=role + "-capture",
                              clockId=role + "-clock", watermarks=watermark)
                if role == "sender":
                    result.update(status="available", chunk=dict(session="93", captureId="sender-capture",
                        seq="1", offset=0, total=3000, data=collector.base64.b64encode(b"x" * 2048).decode()))
                else:
                    result["startCoverage"] = "prearmed"
                return result

            def close(self):
                self.closed = True

        for announce_receiver in (False, True):
            client = FakeClient(announce_receiver)
            output = io.StringIO()
            with mock.patch.object(collector.Client, "connect_lan",
                                   new=mock.AsyncMock(return_value=(client, dict(liveRecordProxy=1)))):
                if announce_receiver:
                    await collector.collect_live_records(("localhost", 1), .01, output)
                    final = json.loads(output.getvalue().splitlines()[-1])
                    self.assertEqual(dict(seq="1", bytes=2048, total=3000), final["partialRecords"]["sender"])
                    self.assertTrue(final["tailUnknown"])
                else:
                    with self.assertRaisesRegex(collector.DiagnosticError, "source unavailable: receiver"):
                        await collector.collect_live_records(("localhost", 1), .01, output)
                    self.assertEqual(["receiver"], json.loads(output.getvalue().splitlines()[-1])["unannouncedSources"])
            self.assertTrue(client.closed)

    async def test_collects_mixed_records_and_large_receiver_record(self):
        requests = []
        watermark = ["live1", "2", "1", "2", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        captures = dict(sender="sender-capture", receiver="receiver-capture")
        records = {
            "sender": [dict(kind="LIVE_SUMMARY", data=dict(schema="live_summary_v1", video={"count": "4"}))],
            "receiver": [dict(kind="SESSION", data=dict(stage="failed", padding="x" * 10000)),
                         dict(kind="LIVE_SUMMARY", data=dict(schema="live_summary_v1",
                              video={"count": "3"}, audio={"silenceFrames": "5"}))]
        }
        async def serve(reader, writer):
            try:
                while line := await reader.readline():
                    request = json.loads(line)
                    requests.append(request)
                    op, args = request["op"], request["args"]
                    if op == "HELLO":
                        result = dict(access="lan", clockId="1" * 32,
                                      connectionId="2" * 32, liveRecordProxy=1)
                    elif op == "LIVE_ARM":
                        result = dict(status="armed")
                    elif op == "LIVE_INSPECT":
                        result = dict(session="93")
                    else:
                        role = args["role"]
                        result = dict(status="pending", session="93", captureId=captures[role],
                                      clockId=role + "-clock", watermarks=watermark)
                        if role == "receiver":
                            result["startCoverage"] = "prearmed"
                        index = int(args["afterSeq"])
                        if index < len(records[role]):
                            sequence = index + 1
                            record = dict(records[role][index], role=role, session="93",
                                          captureId=captures[role], seq=str(sequence))
                            raw = json.dumps(record, separators=(",", ":")).encode()
                            offset = args["offset"]
                            result["status"] = "available"
                            result["chunk"] = dict(session="93", captureId=captures[role], seq=str(sequence),
                                offset=offset, total=len(raw),
                                data=collector.base64.b64encode(raw[offset:offset + 2048]).decode())
                    writer.write(json.dumps(dict(v=2, id=request["id"], op=op, ok=True,
                                                 result=result)).encode() + b"\n")
                    await writer.drain()
            finally:
                writer.close()

        server = await asyncio.start_server(serve, "127.0.0.1", 0)
        output = io.StringIO()
        try:
            await collector.collect_live_records(server.sockets[0].getsockname()[:2], 1.6, output)
            lines = [json.loads(line) for line in output.getvalue().splitlines()]
            observed = [line for line in lines if line["type"] == "live-record"]
            self.assertEqual(["LIVE_SUMMARY"], [line["record"]["kind"] for line in observed
                                                 if line["role"] == "sender"])
            receiver = [line["record"] for line in observed if line["role"] == "receiver"]
            self.assertEqual(["SESSION", "LIVE_SUMMARY"], [line["kind"] for line in receiver])
            self.assertEqual(10000, len(receiver[0]["data"]["padding"]))
            self.assertEqual("5", receiver[1]["data"]["audio"]["silenceFrames"])
            self.assertTrue(lines[-1]["tailUnknown"])
            self.assertEqual(["HELLO", "LIVE_ARM", "LIVE_INSPECT"],
                             [request["op"] for request in requests[:3]])
            self.assertEqual([{}, {"waitMs": 180000}, {}],
                             [request["args"] for request in requests[:3]])
        finally:
            server.close()
            await server.wait_closed()

    def test_rejects_reordered_and_wrong_capture_chunks(self):
        source = collector.LiveRecordAssembler("93", "receiver")
        watermark = ["live1", "1", "1", "1", "0", [["0", None, None] for _ in range(5)],
                     [["0", None, None, False] for _ in range(3)]]
        page = dict(status="available", session="93", captureId="capture", clockId="clock",
                    watermarks=watermark, chunk=dict(session="93", captureId="capture", seq="1",
                    offset=2048, total=3000, data=collector.base64.b64encode(b"x" * 952).decode()))
        with self.assertRaises(collector.DiagnosticError):
            source.accept(page)
        page["chunk"]["offset"] = 0
        page["chunk"]["captureId"] = "other"
        with self.assertRaises(collector.DiagnosticError):
            source.accept(page)


if __name__ == "__main__":
    unittest.main()
