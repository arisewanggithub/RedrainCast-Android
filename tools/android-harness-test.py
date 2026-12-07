import importlib.util
import copy
import io
from pathlib import Path
import queue
import sys
import tempfile
import json
import hashlib
import unittest
from types import SimpleNamespace
from unittest.mock import patch

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("android_harness", Path(__file__).with_name("android-harness.py"))
harness = importlib.util.module_from_spec(spec)
spec.loader.exec_module(harness)


class HarnessArgumentsTest(unittest.TestCase):
    def test_interop_requires_explicit_input_paths_before_loading_runtime(self):
        for action in ("interop", "telemetry-interop"):
            with self.subTest(action=action), patch.object(sys, "argv", ["android-harness.py", action]), \
                    patch.object(harness, "command") as command, \
                    patch("sys.stderr", new_callable=io.StringIO) as stderr:
                with self.assertRaises(SystemExit) as failure:
                    harness.main()
                self.assertEqual(2, failure.exception.code)
                self.assertIn("requires explicit --windows-root, --windows-bundle and --android-manifest",
                              stderr.getvalue())
                command.assert_not_called()


class InventoryV2Test(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="android-identity-v2-")
        self.addCleanup(self.temporary.cleanup)
        self.folder = Path(self.temporary.name)
        self.root = self.folder / "inputs"
        self.root.mkdir()

    def document(self, kind="source", trees=None, files=None, child_sets=None, excluded=None):
        return harness.inventory_v2({
            "schema": harness.INVENTORY_SCHEMA, "kind": kind, "root": str(self.root),
            "scope": {"trees": sorted(trees or []), "files": sorted(files or []),
                      "childSetRoots": sorted(child_sets or [])},
            "exclusions": {"directoryNames": sorted(excluded or [])}, "reparsePolicy": "reject"})

    def reference(self, document, name="inventory.json"):
        path = self.folder / name
        path.write_text(json.dumps(document, sort_keys=True), encoding="utf-8")
        content = path.read_bytes()
        return {"path": str(path), "size": len(content),
                "sha256": hashlib.sha256(content).hexdigest().upper()}

    def test_scoped_inventory_excludes_generated_inputs_but_detects_empty_directories(self):
        source = self.root / "src"
        source.mkdir()
        (source / "source.cs").write_bytes(b"source")
        (source / "empty").mkdir()
        generated = source / "obj"
        generated.mkdir()
        (generated / "generated.cs").write_bytes(b"generated")
        reference = self.reference(self.document(trees=["src"], excluded=["bin", "obj"]))
        data, _, _ = harness.verify_inventory_v2(reference, "source")
        self.assertEqual(["src", "src\\empty"], data["directories"])
        (generated / "new.cs").write_bytes(b"ignored by declared exclusion")
        harness.verify_inventory_v2(reference)
        (source / "empty").rmdir()
        with self.assertRaisesRegex(harness.HarnessError, r"directory missing: src\\empty"):
            harness.verify_inventory_v2(reference)
        (source / "empty").mkdir()
        (source / "new-empty").mkdir()
        with self.assertRaisesRegex(harness.HarnessError, r"directory added: src\\new-empty"):
            harness.verify_inventory_v2(reference)

    def test_inventory_reports_missing_added_and_same_size_hash_drift_paths(self):
        original = self.root / "original.dll"
        original.write_bytes(b"first")
        removed = self.root / "removed.dll"
        removed.write_bytes(b"old")
        reference = self.reference(self.document(kind="bundle", trees=["."]))
        original.write_bytes(b"other")
        removed.unlink()
        (self.root / "added.dll").write_bytes(b"new")
        with self.assertRaises(harness.HarnessError) as failure:
            harness.verify_inventory_v2(reference)
        message = str(failure.exception)
        self.assertIn("file sha256 changed: original.dll", message)
        self.assertIn("file missing: removed.dll", message)
        self.assertIn("file added: added.dll", message)

    def test_manifest_length_hash_and_duplicate_fields_are_independent_gates(self):
        (self.root / "file").write_bytes(b"x")
        reference = self.reference(self.document(files=["file"]))
        with self.assertRaisesRegex(harness.HarnessError, "byte length"):
            harness.verify_inventory_v2({**reference, "size": reference["size"] + 1})
        with self.assertRaisesRegex(harness.HarnessError, "SHA-256 changed"):
            harness.verify_inventory_v2({**reference, "sha256": "0" * 64})
        path = Path(reference["path"])
        path.write_bytes(b'{"schema":"one","schema":"two"}')
        content = path.read_bytes()
        with self.assertRaisesRegex(harness.HarnessError, "duplicate JSON field"):
            harness.read_identity_reference({"path": str(path), "size": len(content),
                                            "sha256": hashlib.sha256(content).hexdigest().upper()})

    def test_file_modified_during_capture_is_not_a_valid_inventory(self):
        source = self.root / "file"
        source.write_bytes(b"original")
        original_digest = harness.hashlib.file_digest

        def mutate(stream, algorithm):
            result = original_digest(stream, algorithm)
            source.write_bytes(b"concurrent longer update")
            return result

        with patch.object(harness.hashlib, "file_digest", side_effect=mutate):
            with self.assertRaisesRegex(harness.HarnessError, "file changed while hashing"):
                self.document(files=["file"])

    def test_runtime_parent_membership_does_not_claim_unselected_version_file_hashes(self):
        versions = self.root / "framework"
        selected = versions / "10.0.15"
        selected.mkdir(parents=True)
        (selected / "coreclr.dll").write_bytes(b"selected")
        other = versions / "10.0.14"
        other.mkdir()
        (other / "coreclr.dll").write_bytes(b"external")
        reference = self.reference(self.document(kind="runtime", trees=["framework\\10.0.15"],
                                                child_sets=["framework"]))
        (other / "coreclr.dll").write_bytes(b"not inventoried")
        harness.verify_inventory_v2(reference)
        (versions / "10.0.16").mkdir()
        with self.assertRaisesRegex(harness.HarnessError, r"membership changed: framework\\10.0.16"):
            harness.verify_inventory_v2(reference)

    def test_inventory_rejects_paths_exclusions_and_unknown_or_legacy_schema(self):
        (self.root / "file").write_bytes(b"x")
        document = self.document(files=["file"])
        spec_fields = {key: document[key] for key in harness.INVENTORY_SPEC_FIELDS}
        invalid = (
            {**spec_fields, "schema": "unversioned"},
            {**spec_fields, "scope": {**spec_fields["scope"], "files": ["..\\outside"]}},
            {**spec_fields, "scope": {**spec_fields["scope"], "files": ["file", "FILE"]}},
            {**spec_fields, "scope": {**spec_fields["scope"], "trees": ["src/other"]}},
            {**spec_fields, "exclusions": {"directoryNames": ["nested\\obj"]}},
        )
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(harness.HarnessError):
                harness.inventory_v2(value)
        with self.assertRaisesRegex(harness.HarnessError, "kind mismatch"):
            harness.verify_inventory_v2(self.reference(document), "bundle")
        with self.assertRaisesRegex(harness.HarnessError, "invalid fields"):
            harness.verify_inventory_v2(self.reference({"root": str(self.root), "files": []}))

    def test_bundle_inventories_extra_files_and_nested_resources(self):
        for name in harness.WINDOWS_ARTIFACTS:
            (self.root / name).write_bytes(b"modeled")
        resources = self.root / "resources"
        resources.mkdir()
        (resources / "tone-map.bin").write_bytes(b"resource")
        reference = self.reference(self.document(kind="bundle", trees=["."]))
        _, _, files = harness.verify_inventory_v2(reference, "bundle")
        self.assertEqual(set(harness.WINDOWS_ARTIFACTS) | {"resources\\tone-map.bin"}, set(files))
        (resources / "new-empty").mkdir()
        with self.assertRaisesRegex(harness.HarnessError, "directory added"):
            harness.verify_inventory_v2(reference)

    def runtime_contract(self):
        framework = self.root / "shared" / "Microsoft.NETCore.App" / "10.0.15"
        fxr = self.root / "host" / "fxr" / "10.0.15"
        framework.mkdir(parents=True)
        fxr.mkdir(parents=True)
        for path in (self.root / "dotnet.exe", fxr / "hostfxr.dll", framework / "coreclr.dll",
                     framework / "System.Private.CoreLib.dll", framework / "Microsoft.NETCore.App.deps.json"):
            path.write_bytes(b"modeled")
        document = self.document(kind="runtime",
                                 trees=["host\\fxr\\10.0.15", "shared\\Microsoft.NETCore.App\\10.0.15"],
                                 files=["dotnet.exe"], child_sets=["host\\fxr", "shared\\Microsoft.NETCore.App"])
        expected = {"runtimeVersion": "10.0.15", "processArchitecture": "arm64",
                    "runtimeDirectory": str(framework), "hostfxrPath": str(fxr / "hostfxr.dll")}
        return {"inventories": [self.reference(document)], "expected": expected,
                "evidence": "loaded-module"}

    def test_selected_runtime_requires_complete_trees_parent_membership_and_actual_ready_fields(self):
        config = self.runtime_contract()
        proof = harness.verify_runtime_v2(config, str(self.root / "dotnet.exe"))
        harness.verify_runtime_selection(config["expected"], proof)
        for field in config["expected"]:
            with self.subTest(field=field), self.assertRaisesRegex(harness.HarnessError, field):
                harness.verify_runtime_selection({key: value for key, value in config["expected"].items()
                                                  if key != field}, proof)
        with self.assertRaisesRegex(harness.HarnessError, "runtimeVersion"):
            harness.verify_runtime_selection({**config["expected"], "runtimeVersion": "10.0.16"}, proof)
        document = harness.read_identity_reference(config["inventories"][0])
        document["scope"]["childSetRoots"] = []
        document["childSets"] = []
        config["inventories"] = [self.reference(document)]
        with self.assertRaisesRegex(harness.HarnessError, "parent membership"):
            harness.verify_runtime_v2(config, str(self.root / "dotnet.exe"))

    def test_runtime_resolution_environment_fingerprint_detects_changes_without_exporting_values(self):
        with patch.dict(harness.os.environ, {"DOTNET_ROLL_FORWARD": "LatestPatch"}):
            first = harness.runtime_resolution_identity()
            with patch.dict(harness.os.environ, {"DOTNET_ROLL_FORWARD": "LatestMajor"}):
                self.assertNotEqual(first, harness.runtime_resolution_identity())
            self.assertEqual(first, harness.runtime_resolution_identity())

    def test_explicit_case_profiles_do_not_substitute_offered_decline_for_no_offer(self):
        cases = [{"id": name, "direction": profile[0], "androidScenario": profile[1],
                  "expectation": profile[2], "windowsScenario": "telemetry-supported" if
                  profile[2] == "negotiated-v2" else "telemetry-fallback"}
                 for name, profile in harness.CASE_PROFILES.items()]
        harness.validate_case_profiles(cases)
        wrong = [{**case, "expectation": "offer-declined"}
                 if case["expectation"] == "no-offer" else case for case in cases]
        with self.assertRaisesRegex(harness.HarnessError, "no-offer is not offer-declined"):
            harness.validate_case_profiles(wrong)
        with self.assertRaisesRegex(harness.HarnessError, "duplicate case"):
            harness.validate_case_profiles([cases[0], cases[0], *cases[2:]])
        with self.assertRaisesRegex(harness.HarnessError, "unagreed Windows child scenario"):
            harness.validate_case_profiles([{**case, "windowsScenario": "dual-track"}
                                             if case["expectation"] == "no-offer" else case for case in cases])

    def test_complete_v2_handoff_accepts_extra_bundle_inputs_and_rejects_late_source_drift(self):
        source = self.root / "source.cs"
        source.write_bytes(b"source")
        sources = self.reference(self.document(files=["source.cs"]), "source.json")
        bundle_root = self.root / "bundle"
        bundle_root.mkdir()
        for name in (*harness.WINDOWS_ARTIFACTS, "extra-resource.bin"):
            (bundle_root / name).write_bytes(b"modeled")
        bundle_spec = {"schema": harness.INVENTORY_SCHEMA, "kind": "bundle", "root": str(bundle_root),
                       "scope": {"trees": ["."], "files": [], "childSetRoots": []},
                       "exclusions": {"directoryNames": []}, "reparsePolicy": "reject"}
        bundle = self.reference(harness.inventory_v2(bundle_spec), "bundle.json")
        runtime = self.runtime_contract()
        java = self.root / "java.exe"
        java.write_bytes(b"modeled")
        runtime_inventory = harness.read_identity_reference(runtime["inventories"][0])
        runtime_spec = {key: runtime_inventory[key] for key in harness.INVENTORY_SPEC_FIELDS}
        runtime_spec["scope"]["files"].append("java.exe")
        runtime["inventories"] = [self.reference(harness.inventory_v2(runtime_spec))]
        identity = {"files": {str(java): {"bytes": java.stat().st_size,
                                         "sha256": hashlib.sha256(java.read_bytes()).hexdigest().upper()}},
                    "directories": {}, "missing": []}
        digest = hashlib.sha256(json.dumps(identity, sort_keys=True, separators=(",", ":")).encode()).hexdigest().upper()
        launch = self.reference({"argv": [str(java)], "cwd": str(self.root), **identity,
                                 "sha256": digest}, "launch.json")
        cases = [{"id": name, "direction": profile[0], "androidScenario": profile[1],
                  "expectation": profile[2], "windowsScenario": "telemetry-supported" if
                  profile[2] == "negotiated-v2" else "telemetry-fallback"}
                 for name, profile in harness.CASE_PROFILES.items()]
        handoff = {"schema": harness.HANDOFF_SCHEMA, "dotnet": str(self.root / "dotnet.exe"),
                   "cwd": str(self.root), "sources": [sources], "bundle": bundle, "runtime": runtime,
                   "android": {"launch": launch, "inventories": [sources, bundle, *runtime["inventories"]]},
                   "cases": cases}
        reference = self.reference(handoff, "handoff.json")
        verified, proof = harness.verify_handoff_v2(reference, handoff["dotnet"], self.root, bundle_root)
        self.assertEqual(cases, verified["cases"])
        self.assertEqual("redraincast.runtime-proof.v2", proof["schema"])
        source.write_bytes(b"change")
        with self.assertRaisesRegex(harness.HarnessError, "source.cs"):
            harness.verify_handoff_v2(reference, handoff["dotnet"], self.root, bundle_root)


class TelemetryAdapterV2Test(unittest.TestCase):
    def windows(self, vector, negotiated):
        events = []
        for stage, supported in zip(harness.WIRE_STAGES, vector):
            events.append({"event": "telemetryHandshake", "stage": stage,
                           "present": supported, "supported": supported, "suppressed": False,
                           "observation": "forwarded",
                           "direction": "senderToReceiver" if stage in ("helloOffer", "sessionRequest")
                           else "receiverToSender", "fieldPresence": "present" if supported else "absent",
                           "fieldType": "object" if supported else None,
                           "capabilityVersion": 2 if supported else None, "unsupportedReason": None})
        if negotiated:
            events.append({"event": "telemetryBatch", "seq": "7", "version": 2, "final": True})
        events.append({"event": "telemetryTerminal", "type": "SessionEnd",
                       "finalSeq": "7" if negotiated else None,
                       "cleanupSucceeded": True if negotiated else None,
                       "finalSeqPresent": negotiated, "cleanupSucceededPresent": negotiated,
                       "finalSkipReasonPresent": False, "finalMatched": negotiated,
                       "complete": False})
        return events

    def android(self, role, vector, negotiated):
        events = []
        for stage, supported in zip(harness.WIRE_STAGES.values(), vector):
            sent = (role == "sender") == (stage in ("sender-hello", "session-request"))
            if role == "receiver" and not sent:
                continue
            events.append({"event": "telemetry-negotiation", "stage": stage,
                           "supported": supported, "direction": "sent" if sent else "received"})
        direction = "sent" if role == "receiver" else "received"
        if negotiated:
            events.append({"event": "telemetry-status", "seq": "7", "version": 2,
                           "final": True, "direction": direction})
        events.append({"event": "terminal-control", "type": "SESSION_END",
                       "finalSeq": "7" if negotiated else None,
                       "cleanupSucceeded": True if negotiated else None,
                       "finalSkipReason": None, "direction": direction})
        return events

    def case(self, direction="android-to-windows", expectation="negotiated-v2"):
        return {"direction": direction, "expectation": expectation}

    def test_negotiated_projection_preserves_forwarding_and_actual_android_read_boundaries(self):
        windows = self.windows([True] * 4, True)
        android = self.android("sender", [True] * 4, True)
        result = harness.verify_case_evidence(android, windows, self.case())
        self.assertTrue(result["receiverTransactionComplete"])
        self.assertEqual("actual Android socket read", result["senderFinalObservation"])
        self.assertEqual(windows, result["rawWindowsEvents"])
        self.assertFalse(result["boundaries"][1]["windowsReportedComplete"])
        self.assertNotIn("direction", result["rawWindowsEvents"][-1])
        self.assertNotIn("finalSkipReason", result["rawWindowsEvents"][-1])
        reverse = harness.verify_case_evidence(
            windows, self.android("receiver", [True] * 4, True), self.case("windows-to-android"))
        self.assertEqual("unverified", reverse["senderFinalObservation"])

    def test_actual_direct_sender_without_incoming_observer_cannot_prove_no_offer(self):
        for expectation, vector, negotiated in (
                ("no-offer", [False] * 4, False), ("negotiated-v2", [True] * 4, True)):
            with self.subTest(expectation=expectation):
                android = self.android("receiver", vector, negotiated)
                with self.assertRaisesRegex(harness.HarnessError, "missing actual stage/field-presence evidence"):
                    harness.verify_case_evidence([], android, self.case("windows-to-android", expectation))

    def test_sender_stage_presence_does_not_infer_receiver_echo_field_presence(self):
        for expectation, vector, negotiated in (
                ("no-offer", [False] * 4, False), ("negotiated-v2", [True] * 4, True)):
            with self.subTest(expectation=expectation):
                sender_stages = [
                    event for event in self.windows(vector, negotiated)
                    if event.get("stage") in ("helloOffer", "sessionRequest")]
                with self.assertRaisesRegex(
                        harness.HarnessError, "receiver-hello: missing actual stage/field-presence"):
                    harness.verify_case_evidence(
                        sender_stages, self.android("receiver", vector, negotiated),
                        self.case("windows-to-android", expectation))

    def test_declined_offer_is_not_no_offer_or_mutated_offer(self):
        vector = [True, False, False, False]
        windows = self.windows(vector, False)
        android = self.android("sender", vector, False)
        result = harness.verify_case_evidence(android, windows, self.case(expectation="offer-declined"))
        self.assertFalse(result["receiverTransactionComplete"])
        self.assertEqual("not negotiated", result["senderFinalObservation"])
        self.assertEqual("actual Android socket read", result["senderTerminalObservation"])
        with self.assertRaisesRegex(harness.HarnessError, "unapproved telemetry case"):
            harness.verify_case_evidence(android, windows, self.case(expectation="unapproved"))
        with self.assertRaisesRegex(harness.HarnessError, "stage/presence vector"):
            harness.verify_case_evidence(android, windows, self.case(expectation="no-offer"))
        windows[0]["suppressed"] = True
        with self.assertRaisesRegex(harness.HarnessError, "proxy mutation"):
            harness.verify_case_evidence(android, windows, self.case(expectation="offer-declined"))

    def test_proxy_fields_do_not_prove_absence_from_supported_false(self):
        handshake = self.windows([False] * 4, False)[0]
        for changed in ({"fieldPresence": "unknown"}, {"fieldPresence": "absent", "capabilityVersion": 2},
                        {"supported": True}, {"direction": "receiverToSender"}):
            with self.subTest(changed=changed), self.assertRaises(harness.HarnessError):
                harness.validate_windows_telemetry({**handshake, **changed})
        unsupported = {**handshake, "fieldPresence": "present", "fieldType": "object",
                       "capabilityVersion": 1, "unsupportedReason": "unsupported-version"}
        harness.validate_windows_telemetry(unsupported)
        harness.validate_windows_telemetry({**unsupported, "capabilityVersion": 2,
                                            "unsupportedReason": "unsupported-parameters"})
        with self.assertRaisesRegex(harness.HarnessError, "typed unsupported"):
            harness.validate_windows_telemetry({**unsupported, "unsupportedReason": "arbitrary-peer-text"})

    def test_source_derived_ready_worker_field_is_configuration_not_wire_evidence(self):
        child = object.__new__(harness.WindowsChild)
        child.run = "unit"
        child.scenario = "telemetry-fallback"
        child.identifiers = set()
        ready = {"event": "ready", "runId": child.run, "scenario": child.scenario,
                 "role": "sender", "modeled": True, "protocol": 4, "connectAddress": "127.0.0.1",
                 "runtimeVersion": "10.0.15", "processArchitecture": "arm64",
                 "runtimeDirectory": "unexecuted-schema-fixture",
                 "hostfxrPath": "unexecuted-schema-fixture", "telemetryWorkerEnabled": False}
        child.validate_correlated_event(ready)
        with self.assertRaisesRegex(harness.HarnessError, "modeled V4"):
            child.validate_correlated_event({**ready, "protocol": 3})
        with self.assertRaisesRegex(harness.HarnessError, "forbidden Windows control material"):
            child.validate_correlated_event({**ready, "senderTelemetryWorkerEnabled": False})
        with self.assertRaisesRegex(harness.HarnessError, "missing actual stage/field-presence"):
            harness.verify_case_evidence([ready], self.android("receiver", [False] * 4, False),
                                        self.case("windows-to-android", "no-offer"))

    def test_android_v4_ready_rejects_v3_and_evidence_requires_settlement(self):
        common = {"run": "unit", "scenario": "telemetry-v2", "id": "finish", "mode": "modeled"}
        ready = {**common, "event": "ready", "host": "127.0.0.1", "port": 1234, "protocol": 4}
        harness.Child.validate_event(ready)
        with self.assertRaises(harness.HarnessError):
            harness.Child.validate_event({**ready, "protocol": 3})
        started = {**common, "event": "started", "protocol": 4}
        harness.Child.validate_event(started)
        with self.assertRaises(harness.HarnessError):
            harness.Child.validate_event({**started, "protocol": 3})
        fence = {**common, "event": "sender-intake-evidence", "schema": "redraincast.android-sender-intake.v1",
                 "connectionOrdinal": "1", "scope": "senderLocalTelemetryAdmission",
                 "producerFence": "senderReaderAndOuterRunSettlement", "observerEnabled": True,
                 "selectionBoundary": "acceptedSessionTelemetryAndSenderAcceptedState", "selectionValidated": True,
                 "selected": False, "helperBound": False, "readerSettlementSucceeded": True,
                 "producerCompleted": True, "failed": False, "retiredAndDrained": True, "droppedCount": "0",
                 "invalidObservationCount": "0", "rejectedAfterRetireCount": "0", "countSaturated": False,
                 "expectedStagesComplete": True, "complete": True}
        harness.Child.validate_event(fence)
        harness.verify_android_evidence([fence], "sender")
        for change in ({"producerCompleted": False}, {"droppedCount": "1"}, {"helperBound": True}):
            with self.subTest(change=change), self.assertRaises(harness.HarnessError):
                harness.verify_android_evidence([{**fence, **change}], "sender")

    def test_final_version_order_cleanup_presence_and_cross_peer_mismatch_fail(self):
        android = self.android("sender", [True] * 4, True)
        windows = self.windows([True] * 4, True)
        invalid = (
            [*windows[:4], {**windows[4], "version": 1}, windows[5]],
            [*windows[:4], windows[5], windows[4]],
            [*windows[:5], {**windows[5], "finalSeq": "8"}],
            [*windows[:5], {**windows[5], "cleanupSucceeded": False}],
            [*windows[:5], {**windows[5], "finalSkipReasonPresent": True}],
            [*windows[:5], {**windows[5], "finalSeqPresent": False}],
            [*windows[:4], {**windows[4], "seq": "8"}, {**windows[5], "finalSeq": "8"}],
        )
        for events in invalid:
            with self.subTest(events=events), self.assertRaises(harness.HarnessError):
                harness.verify_case_evidence(android, events, self.case())
        unnegotiated = self.windows([True, False, False, False], False)
        unnegotiated[-1]["finalSeqPresent"] = True
        with self.assertRaisesRegex(harness.HarnessError, "even if null"):
            harness.verify_case_evidence(self.android("sender", [True, False, False, False], False),
                                        unnegotiated, self.case(expectation="offer-declined"))


class DirectHandshakeMappingTest(unittest.TestCase):
    """Source-derived serializer fixtures with simulated parent completion, not runtime captures."""

    def child(self, role="sender", vector=None):
        vector = [True] * 4 if vector is None else vector
        scenario = "telemetry-supported" if all(vector) else "telemetry-fallback"
        common = {"runId": "direct_unit", "scenario": scenario}

        def capability(supported, stage):
            return {"outcome": "supported" if supported else "absent",
                    "containerKind": "object" if supported else "missing",
                    "selected": None if stage in ("helloOffer", "helloAck") else supported,
                    **{name: {"state": "value" if supported else "unobserved",
                              "kind": "number" if supported else "unobserved",
                              "value": value if supported else None}
                       for name, value in zip(harness.DIRECT_NUMBERS, (2, 1000, 8192))}}

        def observation(stage, phase, supported):
            inbound = role == "sender" or stage in ("helloOffer", "sessionRequest")
            return {**common, "event": "directSenderHandshake" if role == "sender" else "directReceiverHandshake",
                    "schema": harness.DIRECT_SCHEMAS[role], "localEndpoint": role,
                    "direction": ("receiverToSender" if role == "sender" or not inbound else "senderToReceiver"),
                    "stage": stage, "phase": phase,
                    "provenance": "uninspectedWire" if phase == "readCompleted" else
                    "receivedValidated" if inbound else "localGeneratedValidated",
                    "controlType": "hello" if stage in ("helloOffer", "helloAck") else stage,
                    "validation": "uninspected" if phase == "readCompleted" else "valid",
                    "issue": "none", "connectionOrdinal": 1, "localAtNs": "0",
                    "capability": None if phase == "readCompleted" else capability(supported, stage)}

        def write(stage, supported):
            return {**common, "event": "directTelemetry", "stage": stage,
                    "direction": "senderToReceiver", "phase": "writeCompleted",
                    "provenance": "localGeneratedValidated", "connectionOrdinal": 1, "localAtNs": "0",
                    "fieldPresence": "present" if supported else "absent",
                    "fieldType": "object" if supported else "missing",
                    "outcome": "supported" if supported else "absent",
                    "selected": None if stage == "helloOffer" else supported,
                    **{name + "State": "value" if supported else "unobserved" for name in harness.DIRECT_NUMBERS},
                    **{name: value if supported else None
                       for name, value in zip(harness.DIRECT_NUMBERS, (2, 1000, 8192))}}

        def fence(name):
            receiver = role == "receiver"
            legacy = name == "directTelemetryEvidence"
            return {**common, "event": name,
                    **({} if legacy else {"schema": harness.DIRECT_SCHEMAS[role]}),
                    "scope": "receiverControlHandshake" if receiver else
                    "senderControlWrites" if legacy else "senderControlHandshake",
                    "producerFence": "receiverHandshakeObservationCompletion" if receiver else "senderRunCompleted",
                    "retiredAndDrained": True, "countSaturated": False, "complete": True,
                    **{name: "0" for name in harness.DIRECT_COUNTERS},
                    **({"handshakeObservationFailed": False} if receiver else {})}

        if role == "sender":
            events = [write("helloOffer", vector[0]), observation("helloAck", "readCompleted", vector[1]),
                      observation("helloAck", "validated", vector[1]), write("sessionRequest", vector[2]),
                      observation("sessionAccept", "readCompleted", vector[3]),
                      observation("sessionAccept", "validated", vector[3]),
                      fence("directTelemetryEvidence"), fence("directSenderHandshakeEvidence")]
        else:
            events = [observation("helloOffer", "readCompleted", vector[0]),
                      observation("helloOffer", "validated", vector[0]),
                      observation("helloAck", "writeCompleted", vector[1]),
                      observation("sessionRequest", "readCompleted", vector[2]),
                      observation("sessionRequest", "validated", vector[2]),
                      observation("sessionRequest", "consumed", vector[2]),
                      observation("sessionAccept", "writeCompleted", vector[3]),
                      fence("directReceiverHandshakeEvidence")]
        result = {**common, "event": "result", "status": "pass", "completeness": "partial",
                  "cleanup": "complete", "error": None}
        child = object.__new__(harness.WindowsChild)
        child.run, child.scenario, child.role = common["runId"], scenario, role
        child.events, child.terminals = events + [result], [result]
        child.process = SimpleNamespace(returncode=0)
        child._completed_process = child.process
        child._stdout_eof = child._stderr_eof = True
        child.failure = None
        child.readers = []
        child.identifiers = set()
        child.incoming = queue.Queue()
        return child

    def case(self, child, expectation="negotiated-v2"):
        return {"id": child.run, "windowsScenario": child.scenario, "expectation": expectation,
                "direction": "windows-to-android" if child.role == "sender" else "android-to-windows"}

    def test_source_derived_both_directions_map_handshake_not_transaction(self):
        for role, vector, expectation in (
                ("sender", [True] * 4, "negotiated-v2"), ("receiver", [True] * 4, "negotiated-v2"),
                ("sender", [False] * 4, "no-offer"), ("receiver", [True, False, False, False], "offer-declined")):
            with self.subTest(role=role, expectation=expectation):
                child = self.child(role, vector)
                proof = harness.verify_direct_handshake(child, self.case(child, expectation))
                self.assertEqual(vector, [stage["supported"] for stage in proof["stages"].values()])
                self.assertEqual("control-handshake-only", proof["scope"])
                self.assertNotIn("receiverTransactionComplete", proof)
                self.assertEqual("validated" if role == "sender" else "writeCompleted",
                                 proof["stages"]["receiver-hello"]["observation"]["phase"])
                self.assertEqual("writeCompleted" if role == "sender" else "consumed",
                                 proof["stages"]["session-request"]["observation"]["phase"])
                self.assertEqual(child.events[:-1], proof["rawWindowsEvents"])

    def test_stages_require_order_single_ordinal_and_successful_validation(self):
        for role in ("sender", "receiver"):
            for mutation in ("missing", "missing-validation", "reordered", "duplicate", "ordinal",
                             "rejected", "unobserved", "consumed"):
                if mutation == "consumed" and role == "sender":
                    continue
                with self.subTest(role=role, mutation=mutation):
                    child = self.child(role)
                    validated = 2 if role == "sender" else 1
                    if mutation == "missing":
                        del child.events[1]
                    elif mutation == "missing-validation":
                        del child.events[validated]
                    elif mutation == "reordered":
                        child.events[0], child.events[1] = child.events[1], child.events[0]
                    elif mutation == "duplicate":
                        child.events.insert(1, copy.deepcopy(child.events[0]))
                    elif mutation == "ordinal":
                        child.events[validated]["connectionOrdinal"] = 2
                    elif mutation == "rejected":
                        child.events[validated].update(validation="invalid", issue="otherProtocolRejection", capability=None)
                    elif mutation == "unobserved":
                        child.events[validated]["capability"] = None
                    else:
                        child.events[5]["capability"] = self.child("receiver", [False] * 4).events[5]["capability"]
                    with self.assertRaises(harness.HarnessError):
                        harness.verify_direct_handshake(child, self.case(child))

    def test_closed_fields_types_and_canonical_bounds(self):
        event = self.child().events[2]
        for changed in ({"pid": 1}, {"mediaToken": "not-an-actual-token"},
                        {"connectionOrdinal": True}, {"connectionOrdinal": 0},
                        {"connectionOrdinal": 2 ** 63}, {"localAtNs": "00"}, {"localAtNs": 0},
                        {"localAtNs": str(2 ** 63)}, {"runId": "\u00e9"},
                        {"capability": None}, {"issue": "arbitrary-peer-text"}):
            with self.subTest(changed=changed), self.assertRaises(harness.HarnessError):
                harness.validate_windows_direct({**event, **changed})
        for value in (True, 2.0, 0, 2 ** 31, "2"):
            changed = copy.deepcopy(event)
            changed["capability"]["version"]["value"] = value
            with self.subTest(value=value), self.assertRaises(harness.HarnessError):
                harness.validate_windows_direct(changed)
        changed = copy.deepcopy(event)
        changed["capability"]["version"]["raw"] = "forbidden"
        with self.assertRaises(harness.HarnessError):
            harness.validate_windows_direct(changed)
        changed = copy.deepcopy(event)
        del changed["schema"]
        with self.assertRaises(harness.HarnessError):
            harness.validate_windows_direct(changed)

    def test_absence_is_not_unsupported_or_unobserved_and_endpoint_rules_differ(self):
        child = self.child("sender", [False] * 4)
        capability = {"outcome": "unsupportedVersion", "containerKind": "object", "selected": None,
                      "version": {"state": "value", "kind": "number", "value": 3},
                      "intervalMs": {"state": "null", "kind": "null", "value": None},
                      "maxBatchBytes": {"state": "invalid", "kind": "string", "value": None}}
        child.events[2]["capability"] = copy.deepcopy(capability)
        harness.validate_windows_direct(child.events[2])
        self.assertEqual(capability, child.events[2]["capability"])
        with self.assertRaisesRegex(harness.HarnessError, "presence vector"):
            harness.verify_direct_handshake(child, self.case(child, "no-offer"))
        changed = copy.deepcopy(child.events[2])
        changed["capability"]["intervalMs"] = {"state": "unobserved", "kind": "unobserved", "value": None}
        with self.assertRaises(harness.HarnessError):
            harness.validate_windows_direct(changed)
        receiver = self.child("receiver", [True, False, False, False])
        receiver.events[2]["capability"] = copy.deepcopy(capability)
        with self.assertRaises(harness.HarnessError):
            harness.validate_windows_direct(receiver.events[2])
        for name in ("intervalMs", "maxBatchBytes"):
            receiver.events[2]["capability"][name] = {"state": "unobserved", "kind": "unobserved", "value": None}
        harness.validate_windows_direct(receiver.events[2])
        with self.assertRaisesRegex(harness.HarnessError, "presence vector"):
            harness.verify_direct_handshake(receiver, self.case(receiver, "offer-declined"))
        receiver.events[2].update(stage="terminal", controlType="reject", capability=None)
        harness.validate_windows_direct(receiver.events[2])
        with self.assertRaises(harness.HarnessError):
            harness.verify_direct_handshake(receiver, self.case(receiver, "offer-declined"))
        write = self.child("sender", [False] * 4).events[0]
        for changed in ({"fieldType": "object"}, {"versionState": "value", "version": 2}):
            with self.subTest(changed=changed), self.assertRaises(harness.HarnessError):
                harness.validate_windows_direct({**write, **changed})

    def test_new_fence_is_required_complete_and_lossless_without_summing_subsets(self):
        for role in ("sender", "receiver"):
            for mutation in ("missing", "duplicate", "premature", "scope", "fence", "schema", "count", "decimal",
                             "overflow", "integer", "retired", "complete", "saturated", "latch"):
                if mutation == "latch" and role == "sender":
                    continue
                with self.subTest(role=role, mutation=mutation):
                    child = self.child(role)
                    evidence = child.events[-2]
                    if mutation == "missing":
                        del child.events[-2]
                    elif mutation == "duplicate":
                        child.events.insert(-1, copy.deepcopy(evidence))
                    elif mutation == "premature":
                        child.events.insert(0, child.events.pop(-2))
                    else:
                        changes = {"scope": {"scope": "senderControlWrites"},
                                   "fence": {"producerFence": "configuration"},
                                   "schema": {"schema": "unapproved"},
                                   "count": {"droppedCount": "1"}, "decimal": {"droppedCount": "00"},
                                   "overflow": {"droppedCount": str(2 ** 63)},
                                   "integer": {"droppedCount": 0}, "retired": {"retiredAndDrained": False},
                                   "complete": {"complete": False}, "saturated": {"countSaturated": True},
                                   "latch": {"handshakeObservationFailed": True}}
                        evidence.update(changes[mutation])
                    with self.assertRaises(harness.HarnessError):
                        harness.verify_direct_handshake(child, self.case(child))
        child = self.child()
        evidence = child.events[-2]
        evidence.update({name: "1" for name in harness.DIRECT_COUNTERS}, complete=False)
        harness.validate_windows_direct(evidence)
        with self.assertRaisesRegex(harness.HarnessError, "lossy"):
            harness.verify_direct_handshake(child, self.case(child))

    def test_parent_completion_correlation_and_later_failure_are_mandatory(self):
        for mutation in ("unjoined", "stdout", "stderr", "exit", "failure", "reader", "run", "scenario",
                         "result", "after-result", "duplicate-result", "role"):
            with self.subTest(mutation=mutation):
                child = self.child()
                case = self.case(child)
                if mutation == "unjoined":
                    child._completed_process = None
                elif mutation in ("stdout", "stderr"):
                    setattr(child, "_" + mutation + "_eof", False)
                elif mutation == "exit":
                    child.process.returncode = 1
                elif mutation == "failure":
                    child.failure = "late output failure"
                elif mutation == "reader":
                    child.readers = [SimpleNamespace(is_alive=lambda: True)]
                elif mutation == "run":
                    child.run = "other"
                elif mutation == "scenario":
                    child.scenario = "telemetry-fallback"
                elif mutation == "result":
                    child.events[-1]["error"] = "output failed"
                elif mutation == "after-result":
                    child.events.append({"event": "state"})
                elif mutation == "duplicate-result":
                    child.terminals.append(child.terminals[0])
                else:
                    child.role = "receiver"
                with self.assertRaises(harness.HarnessError):
                    harness.verify_direct_handshake(child, case)
        child = self.child()
        harness.verify_direct_handshake(child, self.case(child))
        child.failure = "failure after an earlier complete fence"
        with self.assertRaises(harness.HarnessError):
            harness.verify_direct_handshake(child, self.case(child))

    def test_live_case_cannot_promote_handshake_or_proxy_to_full_transaction(self):
        for role in ("sender", "receiver"):
            child = self.child(role) if role == "sender" else ReceiverControlWriteMappingTest().child()
            sender, receiver = (child.events, []) if role == "sender" else ([], child.events)
            with self.subTest(role=role), self.assertRaisesRegex(harness.HarnessError, "full Windows STATUS"):
                harness.verify_case_evidence(sender, receiver, self.case(child), child)
            with self.assertRaisesRegex(harness.HarnessError, "parent-owned"):
                harness.verify_case_evidence(sender, receiver, self.case(child))
        child = self.child()
        proxy = TelemetryAdapterV2Test().windows([True] * 4, True)[0]
        child.events.insert(0, {**proxy, "runId": child.run, "scenario": child.scenario})
        with self.assertRaisesRegex(harness.HarnessError, "proxy"):
            harness.verify_direct_handshake(child, self.case(child))

    def test_reader_rejects_duplicate_json_and_collect_requires_eof_and_last_result(self):
        child = self.child()
        child.process.stdout = io.BytesIO(b'{"runId":"one","runId":"two"}\n')
        child._read_events()
        self.assertIn("duplicate JSON field", child.failure)
        for mutation in (None, "stdout", "after-result"):
            child = self.child()
            child.deadline = 100
            child.until = lambda predicate, timeout: child.events[-1]
            child.process.wait = lambda timeout: 0
            if mutation == "stdout":
                child._stdout_eof = False
            elif mutation == "after-result":
                child.incoming.put({"event": "state"})
            with self.subTest(mutation=mutation), patch.object(harness.time, "monotonic", return_value=0):
                if mutation is None:
                    child.collect_terminal()
                    self.assertIs(child.process, child._completed_process)
                else:
                    with self.assertRaises(harness.HarnessError):
                        child.collect_terminal()
                    self.assertIsNone(child._completed_process)


class ReceiverControlWriteMappingTest(unittest.TestCase):
    """Source-derived final serializer fixtures, never Windows runtime captures."""

    def child(self, selected=True):
        child = DirectHandshakeMappingTest().child("receiver", [True] * 4 if selected else
                                                  [True, False, False, False])
        common = {"runId": child.run, "scenario": child.scenario, "schema": harness.RECEIVER_WRITE_SCHEMA}
        boundary = {**common, "event": "directReceiverControlWrite", "localEndpoint": "receiver",
                    "direction": "receiverToSender", "phase": "writeCompleted",
                    "provenance": "localGeneratedValidated", "validation": "valid", "issue": "none",
                    "connectionOrdinal": 1, "localAtNs": "0"}
        writes = []
        if selected:
            for sequence in (1, 2):
                writes.append({**boundary, "stage": "status", "controlType": "status", "terminal": None,
                               "status": {"version": 2, "sequence": sequence, "atNs": 0, "final": sequence == 2,
                                          "dropped": 0, "coalesced": 0, "omitted": 0, "unsent": 0,
                                          "currentRows": 0, "eventsRows": 64,
                                          "hasFirstPressure": False, "hasFirstFailure": False}})
            writes.append({**boundary, "stage": "terminal", "controlType": "sessionEnd", "status": None,
                           "terminal": {"finalSequence": {"state": "value", "kind": "string", "value": "2"},
                                        "cleanupSucceeded": {"state": "value", "kind": "boolean", "value": True},
                                        "finalSkipReason": {"state": "absent", "kind": "missing", "value": None}}})
        fence = {**common, "event": "directReceiverControlWriteEvidence", "scope": "receiverControlWrites",
                 "producerFence": "receiverControlWriteObservationCompletion",
                 "observerEnabled": True, "producerJoined": True, "retiredAndDrained": True,
                 "controlWriteObservationFailed": False, "countSaturated": False,
                 "expectedStagesComplete": True, "complete": True,
                 **{field: "0" for field in harness.DIRECT_COUNTERS}}
        child.events = child.events[:7] + writes + [child.events[7], fence, child.events[-1]]
        return child

    def case(self, child):
        return DirectHandshakeMappingTest().case(child, "negotiated-v2" if
                                                child.scenario == "telemetry-supported" else "offer-declined")

    def test_selected_and_fallback_map_only_actual_receiver_writes(self):
        for selected in (True, False):
            with self.subTest(selected=selected):
                child = self.child(selected)
                case = self.case(child)
                proof = harness.verify_receiver_control_writes(child, case)
                self.assertEqual("receiver-control-writes-only", proof["scope"])
                self.assertIs(selected, proof["selected"])
                self.assertEqual(child.events[7:-3] + [child.events[-2]], proof["rawWindowsEvents"])
                self.assertEqual(8, len(proof["handshake"]["rawWindowsEvents"]))
                self.assertNotIn("receiverTransactionComplete", proof)
                with self.assertRaisesRegex(harness.HarnessError, "pending sender admitted-control"):
                    harness.verify_case_evidence([], child.events, case, child)
        child = self.child()
        child.events[7]["status"].update(atNs=2 ** 63 - 1, dropped=2 ** 63 - 1, currentRows=64)
        proof = harness.verify_receiver_control_writes(child, self.case(child))
        self.assertEqual(2 ** 63 - 1, proof["rawWindowsEvents"][0]["status"]["dropped"])

    def test_terminal_presence_null_skip_and_cleanup_false_are_preserved_not_success(self):
        variants = [
            {"finalSequence": {"state": state, "kind": kind, "value": None}}
            for state, kind in (("absent", "missing"), ("null", "null"))
        ]
        variants += [{"cleanupSucceeded": {"state": "absent", "kind": "missing", "value": None}},
                     {"cleanupSucceeded": {"state": "value", "kind": "boolean", "value": False}}]
        variants += [{"finalSequence": {"state": "null", "kind": "null", "value": None},
                      "finalSkipReason": {"state": "value", "kind": "string", "value": reason}}
                     for reason in ("preparationTimeout", "preparationFailed", "unavailable", "writeSkipped")]
        for fields in variants:
            for control in ("sessionEnd", "stop", "error"):
                with self.subTest(fields=fields, control=control):
                    child = self.child()
                    event = child.events[9]
                    event["controlType"] = control
                    event["terminal"].update(fields)
                    original = copy.deepcopy(event)
                    harness.validate_receiver_control_write(event)
                    self.assertEqual(original, event)
                    with self.assertRaises(harness.HarnessError):
                        harness.verify_receiver_control_writes(child, self.case(child))
        for control in ("stop", "error", "reject"):
            child = self.child()
            child.events[9]["controlType"] = control
            with self.subTest(control=control), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, self.case(child))

    def test_closed_schema_endpoint_numeric_and_terminal_type_boundaries(self):
        invalid = [
            (7, ("schema",), harness.DIRECT_SCHEMAS["receiver"]),
            (7, ("localEndpoint",), "sender"), (7, ("direction",), "senderToReceiver"),
            (7, ("phase",), "consumed"), (7, ("provenance",), "receivedValidated"),
            (7, ("validation",), "invalid"), (7, ("issue",), "otherProtocolRejection"),
            (7, ("connectionOrdinal",), True), (7, ("connectionOrdinal",), 0),
            (7, ("connectionOrdinal",), 2 ** 63), (7, ("connectionOrdinal",), 1.0),
            (7, ("localAtNs",), "00"), (7, ("localAtNs",), 0),
            (7, ("localAtNs",), str(2 ** 63)), (7, ("localAtNs",), "\u0661"),
            (7, ("runId",), "bad space"), (7, ("scenario",), "dual-track"),
            (7, ("status", "version"), True), (7, ("status", "version"), 2.0),
            (7, ("status", "sequence"), 0), (7, ("status", "sequence"), True),
            (7, ("status", "sequence"), 2 ** 63), (7, ("status", "atNs"), -1),
            (7, ("status", "dropped"), "0"), (7, ("status", "coalesced"), False),
            (7, ("status", "omitted"), 2 ** 63), (7, ("status", "unsent"), 0.0),
            (7, ("status", "currentRows"), 65), (7, ("status", "eventsRows"), -1),
            (7, ("status", "eventsRows"), True), (7, ("status", "final"), 0),
            (7, ("status", "hasFirstPressure"), 1), (7, ("status", "hasFirstFailure"), None),
            (7, ("terminal",), {}), (9, ("status",), {}),
            (9, ("terminal", "finalSequence"), {"state": "unobserved", "kind": "unobserved", "value": None}),
            (9, ("terminal", "finalSequence"), {"state": "value", "kind": "string", "value": "02"}),
            (9, ("terminal", "finalSequence"), {"state": "value", "kind": "string", "value": "0"}),
            (9, ("terminal", "finalSequence"), {"state": "value", "kind": "string", "value": str(2 ** 63)}),
            (9, ("terminal", "finalSequence"), {"state": "value", "kind": "number", "value": 2}),
            (9, ("terminal", "cleanupSucceeded"), {"state": "null", "kind": "null", "value": None}),
            (9, ("terminal", "cleanupSucceeded"), {"state": "value", "kind": "boolean", "value": 1}),
            (9, ("terminal", "finalSkipReason"), {"state": "null", "kind": "null", "value": None}),
            (9, ("terminal", "finalSkipReason"), {"state": "value", "kind": "string", "value": "unknown"}),
            (9, ("terminal", "finalSkipReason"), {"state": "value", "kind": "string", "value": "unavailable"}),
        ]
        for index, path, value in invalid:
            child = self.child()
            target = child.events[index]
            for key in path[:-1]:
                target = target[key]
            target[path[-1]] = value
            with self.subTest(path=path, value=value), self.assertRaises(harness.HarnessError):
                harness.validate_receiver_control_write(child.events[index])
        for index, path in ((7, ()), (7, ("status",)), (9, ("terminal",)),
                            (9, ("terminal", "finalSequence")), (-2, ())):
            for key in ("token", "pid", "raw"):
                child = self.child()
                target = child.events[index]
                for item in path:
                    target = target[item]
                target[key] = "forbidden"
                with self.subTest(index=index, path=path, key=key), self.assertRaises(harness.HarnessError):
                    harness.validate_receiver_control_write(child.events[index])
        child = self.child()
        del child.events[7]["status"]["atNs"]
        with self.assertRaises(harness.HarnessError):
            harness.validate_receiver_control_write(child.events[7])

    def test_actual_stage_order_sequences_and_same_ordinal_are_required(self):
        for mutation in ("missing-status", "missing-terminal", "duplicate-status", "duplicate-terminal",
                         "missing-handshake", "reordered-handshake", "write-before-accept",
                         "write-after-handshake-fence", "sequence-gap", "wrong-final-reference",
                         "no-final", "early-final", "cross-ordinal", "fallback-write"):
            child = self.child(mutation != "fallback-write")
            if mutation == "missing-status":
                del child.events[7:9]
            elif mutation == "missing-terminal":
                del child.events[9]
            elif mutation == "duplicate-status":
                child.events.insert(8, copy.deepcopy(child.events[7]))
            elif mutation == "duplicate-terminal":
                child.events.insert(10, copy.deepcopy(child.events[9]))
            elif mutation == "missing-handshake":
                del child.events[5]
            elif mutation == "reordered-handshake":
                child.events[4], child.events[5] = child.events[5], child.events[4]
            elif mutation == "write-before-accept":
                child.events.insert(6, child.events.pop(7))
            elif mutation == "write-after-handshake-fence":
                child.events.insert(10, child.events.pop(9))
            elif mutation == "sequence-gap":
                child.events[8]["status"]["sequence"] = 3
            elif mutation == "wrong-final-reference":
                child.events[9]["terminal"]["finalSequence"]["value"] = "1"
            elif mutation == "no-final":
                child.events[8]["status"]["final"] = False
            elif mutation == "early-final":
                child.events[7]["status"]["final"] = True
            elif mutation == "cross-ordinal":
                child.events[8]["connectionOrdinal"] = 2
            else:
                event = copy.deepcopy(self.child().events[7])
                event["scenario"] = child.scenario
                child.events.insert(7, event)
            with self.subTest(mutation=mutation), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, self.case(child))

    def test_separate_joined_lossless_fence_never_substitutes_for_events(self):
        for field in harness.RECEIVER_WRITE_BOOLEANS:
            child = self.child()
            child.events[-2][field] = not child.events[-2][field]
            with self.subTest(field=field), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, self.case(child))
            child.events[-2][field] = 1
            with self.assertRaises(harness.HarnessError):
                harness.validate_receiver_control_write(child.events[-2])
        for counters in ({"droppedCount": "1"}, {"invalidObservationCount": "1"},
                         {"rejectedAfterRetireCount": "1"},
                         {field: "1" for field in harness.DIRECT_COUNTERS}):
            child = self.child()
            child.events[-2].update(counters)
            if len(counters) == 3:
                harness.validate_receiver_control_write(child.events[-2])
            with self.subTest(counters=counters), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, self.case(child))
        for mutation in ("missing", "duplicate", "premature", "wrong-scope", "wrong-fence", "counter-type"):
            child = self.child()
            if mutation == "missing":
                del child.events[-2]
            elif mutation == "duplicate":
                child.events.insert(-1, copy.deepcopy(child.events[-2]))
            elif mutation == "premature":
                child.events.insert(7, child.events.pop(-2))
            elif mutation == "wrong-scope":
                child.events[-2]["scope"] = "receiverControlHandshake"
            elif mutation == "wrong-fence":
                child.events[-2]["producerFence"] = "receiverHandshakeObservationCompletion"
            else:
                child.events[-2]["droppedCount"] = 0
            with self.subTest(mutation=mutation), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, self.case(child))

    def test_parent_completion_late_failure_proxy_and_unbound_output_fail_closed(self):
        for mutation in ("not-completed", "exit", "stdout", "stderr", "reader", "result", "late-failure",
                         "after-result", "run", "scenario", "role", "proxy"):
            child = self.child()
            case = self.case(child)
            if mutation == "not-completed":
                child._completed_process = None
            elif mutation == "exit":
                child.process.returncode = 1
            elif mutation in ("stdout", "stderr"):
                setattr(child, "_" + mutation + "_eof", False)
            elif mutation == "reader":
                child.readers = [SimpleNamespace(is_alive=lambda: True)]
            elif mutation == "result":
                child.terminals[0]["status"] = "fail"
            elif mutation == "late-failure":
                harness.verify_receiver_control_writes(child, case)
                child.failure = "later output failure"
            elif mutation == "after-result":
                child.events.append(copy.deepcopy(child.events[7]))
            elif mutation in ("run", "scenario"):
                child.events[7]["runId" if mutation == "run" else "scenario"] = "different"
            elif mutation == "role":
                child.role = "sender"
            else:
                event = TelemetryAdapterV2Test().windows([True] * 4, True)[0]
                child.events.insert(7, {**event, "runId": child.run, "scenario": child.scenario})
            with self.subTest(mutation=mutation), self.assertRaises(harness.HarnessError):
                harness.verify_receiver_control_writes(child, case)
        child = self.child()
        with self.assertRaisesRegex(harness.HarnessError, "parent-owned"):
            harness.verify_case_evidence([], child.events, self.case(child))
        child = self.child()
        child.events = [child.events[7], child.events[-2], child.events[-1]]
        with self.assertRaises(harness.HarnessError):
            harness.verify_receiver_control_writes(child, self.case(child))


class SenderLocalIntakeMappingTest(unittest.TestCase):
    """Source-derived final intake schema with simulated completion, not runtime captures."""

    def child(self, selected=True, declined=False):
        vector = [True] * 4 if selected else [True, False, False, False] if declined else [False] * 4
        child = DirectHandshakeMappingTest().child("sender", vector)
        child.sender_intake_requested = True
        common = {"runId": child.run, "scenario": child.scenario, "schema": harness.SENDER_INTAKE_SCHEMA}
        configuration = {**common, "event": "directSenderLocalIntakeConfiguration", "enabled": True,
                         "sinkBinding": "sameObserverAsControlObserver"}
        records = []
        if selected:
            for source in ReceiverControlWriteMappingTest().child().events[7:10]:
                records.append({**copy.deepcopy(source), **common, "event": "directSenderLocalIntake",
                                "localEndpoint": "sender", "phase": "consumed", "provenance": "receivedValidated"})
        fence = {**common, "event": "directSenderLocalIntakeEvidence", "scope": "senderLocalTelemetryIntake",
                 "producerFence": "senderIntakeReaderSettlementAndProducerSeal", "connectionOrdinal": 1,
                 "observerEnabled": True, "readerSettlementSucceeded": True, "producerCompleted": True,
                 "failed": False, "retiredAndDrained": True, "countSaturated": False,
                 "expectedStagesComplete": True, "complete": True,
                 **{field: "0" for field in harness.DIRECT_COUNTERS}}
        child.events = [configuration] + child.events[:6] + records + child.events[6:-1] + [fence, child.events[-1]]
        return child

    def case(self, child, expectation=None):
        return DirectHandshakeMappingTest().case(child, expectation or (
            "negotiated-v2" if child.scenario == "telemetry-supported" else "no-offer"))

    def test_selected_no_offer_and_declined_map_local_intake_not_bilateral(self):
        for selected, declined, expectation in ((True, False, "negotiated-v2"), (False, False, "no-offer"),
                                                (False, True, "offer-declined")):
            child = self.child(selected, declined)
            case = self.case(child, expectation)
            proof = harness.verify_sender_local_intake(child, case)
            with self.subTest(expectation=expectation):
                self.assertEqual("sender-local-intake-only", proof["scope"])
                self.assertIs(selected, proof["selected"])
                self.assertEqual([child.events[0]] + child.events[7:-4] + [child.events[-2]],
                                 proof["rawWindowsEvents"])
                self.assertEqual(8, len(proof["handshake"]["rawWindowsEvents"]))
                self.assertEqual(1, proof["connectionOrdinal"])
                self.assertNotIn("receiverTransactionComplete", proof)
                with self.assertRaisesRegex(harness.HarnessError, "separately authorized fresh identities"):
                    harness.verify_case_evidence(child.events, [], case, child)
        child = self.child()
        child.events[7]["status"].update(sequence=2 ** 63 - 1, atNs=2 ** 63 - 1, dropped=2 ** 63 - 1)
        harness.validate_sender_local_intake(child.events[7])
        child.events[9]["terminal"]["finalSequence"]["value"] = str(2 ** 63 - 1)
        harness.validate_sender_local_intake(child.events[9])
        child = self.child(False)
        for event in child.events:
            event["scenario"] = "dual-track"
        child.scenario = "dual-track"
        harness.verify_sender_local_intake(child, self.case(child))

    def test_parent_launch_opt_in_is_required_without_changing_legacy_defaults(self):
        argv = ["dotnet", "harness.dll", "sender", "1234", "unit", "telemetry-supported"]
        for args, expected in ((argv, False), (argv + ["--observe-intake"], True),
                               (argv + ["--observe-intake", "--observe-intake"], False),
                               (["dotnet", "harness.dll", "receiver", "unit", "telemetry-supported",
                                 "extra", "--observe-intake"], False)):
            with patch.object(harness.Child, "__init__", return_value=None):
                child = harness.WindowsChild(args, ".", "unit", "telemetry-supported")
            self.assertIs(expected, child.sender_intake_requested)
        for enabled in (False, None, 1):
            child = self.child()
            child.sender_intake_requested = enabled
            with self.subTest(enabled=enabled), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, self.case(child))
        child = DirectHandshakeMappingTest().child()
        harness.verify_direct_handshake(child, self.case(child))
        with self.assertRaisesRegex(harness.HarnessError, "opt-in"):
            harness.verify_sender_local_intake(child, self.case(child))
        with self.assertRaisesRegex(harness.HarnessError, "pending sender admitted-control"):
            harness.verify_case_evidence(child.events, [], self.case(child), child)

    def test_configuration_fence_and_endpoint_schemas_are_closed_and_not_interchangeable(self):
        mutations = [
            (0, "enabled", 1), (0, "enabled", False), (0, "sinkBinding", "separateObserver"),
            (0, "schema", harness.RECEIVER_WRITE_SCHEMA), (0, "runId", "bad space"),
            (7, "schema", harness.DIRECT_SCHEMAS["sender"]), (7, "localEndpoint", "receiver"),
            (7, "direction", "senderToReceiver"), (7, "phase", "writeCompleted"),
            (7, "provenance", "localGeneratedValidated"), (7, "validation", "invalid"),
            (7, "issue", "otherProtocolRejection"), (7, "connectionOrdinal", True),
            (7, "connectionOrdinal", 1.0), (7, "connectionOrdinal", 0), (7, "connectionOrdinal", 2 ** 63),
            (7, "localAtNs", "00"), (7, "localAtNs", 0), (7, "localAtNs", str(2 ** 63)),
            (-2, "connectionOrdinal", True), (-2, "connectionOrdinal", 0), (-2, "connectionOrdinal", 1.0),
            (-2, "connectionOrdinal", 2 ** 63), (-2, "scope", "senderControlHandshake"),
            (-2, "producerFence", "senderRunCompleted"), (-2, "droppedCount", 0),
            (-2, "droppedCount", "01"), (-2, "droppedCount", str(2 ** 63)),
        ]
        mutations += [(-2, field, 1) for field in harness.SENDER_INTAKE_BOOLEANS]
        for index, field, value in mutations:
            child = self.child()
            child.events[index][field] = value
            with self.subTest(index=index, field=field, value=value), self.assertRaises(harness.HarnessError):
                harness.validate_sender_local_intake(child.events[index])
        for index in (0, 7, 9, -2):
            for field in ("token", "pid", "readerTask", "raw"):
                event = copy.deepcopy(self.child().events[index])
                event[field] = "forbidden"
                with self.subTest(index=index, field=field), self.assertRaises(harness.HarnessError):
                    harness.validate_sender_local_intake(event)
            event = copy.deepcopy(self.child().events[index])
            del event["schema"]
            with self.assertRaises(harness.HarnessError):
                harness.validate_sender_local_intake(event)
        child = self.child()
        with self.assertRaises(harness.HarnessError):
            harness.validate_receiver_control_write(child.events[7])
        with self.assertRaises(harness.HarnessError):
            harness.validate_windows_direct(child.events[-2])

    def test_payload_types_and_absent_null_false_skip_are_preserved_but_not_clean_success(self):
        for field, value in (("version", True), ("version", 2.0), ("sequence", 0), ("sequence", True),
                             ("atNs", -1), ("dropped", "0"), ("coalesced", False), ("omitted", 2 ** 63),
                             ("unsent", 0.0), ("currentRows", 65), ("eventsRows", True),
                             ("final", 1), ("hasFirstPressure", None), ("hasFirstFailure", 0)):
            child = self.child()
            child.events[7]["status"][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(harness.HarnessError):
                harness.validate_sender_local_intake(child.events[7])
        variants = [
            {"finalSequence": {"state": state, "kind": kind, "value": None}}
            for state, kind in (("absent", "missing"), ("null", "null"))
        ]
        variants += [{"cleanupSucceeded": {"state": "value", "kind": "boolean", "value": False}},
                     {"cleanupSucceeded": {"state": "absent", "kind": "missing", "value": None}}]
        variants += [{"finalSequence": {"state": "null", "kind": "null", "value": None},
                      "finalSkipReason": {"state": "value", "kind": "string", "value": value}}
                     for value in ("preparationTimeout", "preparationFailed", "unavailable", "writeSkipped")]
        for fields in variants:
            child = self.child()
            child.events[9]["terminal"].update(fields)
            before = copy.deepcopy(child.events[9])
            harness.validate_sender_local_intake(child.events[9])
            self.assertEqual(before, child.events[9])
            with self.subTest(fields=fields), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, self.case(child))
        for field, value in (
                ("finalSequence", {"state": "unobserved", "kind": "unobserved", "value": None}),
                ("finalSequence", {"state": "value", "kind": "string", "value": "02"}),
                ("finalSequence", {"state": "value", "kind": "number", "value": 2}),
                ("cleanupSucceeded", {"state": "null", "kind": "null", "value": None}),
                ("cleanupSucceeded", {"state": "value", "kind": "boolean", "value": 1}),
                ("finalSkipReason", {"state": "null", "kind": "null", "value": None}),
                ("finalSkipReason", {"state": "value", "kind": "string", "value": "unavailable"})):
            child = self.child()
            child.events[9]["terminal"][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(harness.HarnessError):
                harness.validate_sender_local_intake(child.events[9])
        for index, field in ((7, "status"), (9, "terminal")):
            child = self.child()
            child.events[index][field]["raw"] = "forbidden"
            with self.assertRaises(harness.HarnessError):
                harness.validate_sender_local_intake(child.events[index])

    def test_actual_config_stages_single_helper_ordinal_and_fences_are_required(self):
        for mutation in ("no-config", "duplicate-config", "late-config", "no-intake", "no-terminal",
                         "duplicate-status", "duplicate-terminal", "reordered-status", "gap", "early-final",
                         "no-final", "reference", "stop", "error", "reject", "before-accept", "after-write-fence",
                         "cross-ordinal", "wrong-helper", "unbound", "no-new-fence", "duplicate-fence",
                         "premature-fence", "no-old-fence", "no-handshake-fence", "fallback-intake"):
            child = self.child(mutation != "fallback-intake")
            case = self.case(child)
            if mutation == "no-config":
                del child.events[0]
            elif mutation == "duplicate-config":
                child.events.insert(0, copy.deepcopy(child.events[0]))
            elif mutation == "late-config":
                child.events.insert(2, child.events.pop(0))
            elif mutation == "no-intake":
                del child.events[7:10]
            elif mutation == "no-terminal":
                del child.events[9]
            elif mutation == "duplicate-status":
                child.events.insert(8, copy.deepcopy(child.events[7]))
            elif mutation == "duplicate-terminal":
                child.events.insert(10, copy.deepcopy(child.events[9]))
            elif mutation == "reordered-status":
                child.events[7], child.events[8] = child.events[8], child.events[7]
            elif mutation == "gap":
                child.events[8]["status"]["sequence"] = 3
            elif mutation == "early-final":
                child.events[7]["status"]["final"] = True
            elif mutation == "no-final":
                child.events[8]["status"]["final"] = False
            elif mutation == "reference":
                child.events[9]["terminal"]["finalSequence"]["value"] = "1"
            elif mutation in ("stop", "error", "reject"):
                child.events[9]["controlType"] = mutation
            elif mutation == "before-accept":
                child.events.insert(6, child.events.pop(7))
            elif mutation == "after-write-fence":
                child.events.insert(10, child.events.pop(9))
            elif mutation == "cross-ordinal":
                child.events[7]["connectionOrdinal"] = 2
            elif mutation == "wrong-helper":
                child.events[-2]["connectionOrdinal"] = 2
            elif mutation == "unbound":
                child.events[-2]["connectionOrdinal"] = None
                harness.validate_sender_local_intake(child.events[-2])
            elif mutation == "no-new-fence":
                del child.events[-2]
            elif mutation == "duplicate-fence":
                child.events.insert(-1, copy.deepcopy(child.events[-2]))
            elif mutation == "premature-fence":
                child.events.insert(-4, child.events.pop(-2))
            elif mutation == "no-old-fence":
                del child.events[-4]
            elif mutation == "no-handshake-fence":
                del child.events[-3]
            else:
                event = copy.deepcopy(self.child().events[7])
                event["scenario"] = child.scenario
                child.events.insert(7, event)
            with self.subTest(mutation=mutation), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, case)

    def test_settlement_producer_bool_sticky_failure_and_shared_loss_are_independent_gates(self):
        for field in harness.SENDER_INTAKE_BOOLEANS:
            child = self.child()
            child.events[-2][field] = not child.events[-2][field]
            with self.subTest(field=field), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, self.case(child))
        for counters in ({"droppedCount": "1"}, {"invalidObservationCount": "1"},
                         {"rejectedAfterRetireCount": "1"},
                         {field: "1" for field in harness.DIRECT_COUNTERS}):
            child = self.child()
            child.events[-2].update(counters)
            if len(counters) == 3:
                harness.validate_sender_local_intake(child.events[-2])
            with self.subTest(counters=counters), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, self.case(child))
        child = self.child()
        child.events[-3]["droppedCount"] = "1"
        with self.assertRaises(harness.HarnessError):
            harness.verify_sender_local_intake(child, self.case(child))
        child = self.child()
        harness.verify_sender_local_intake(child, self.case(child))
        child.events[-2]["failed"] = True
        with self.assertRaises(harness.HarnessError):
            harness.verify_sender_local_intake(child, self.case(child))

    def test_parent_output_late_failure_proxy_and_unbound_list_fail_closed(self):
        for mutation in ("incomplete", "stdout", "stderr", "live-reader", "exit", "result", "late-failure",
                         "after-result", "run", "scenario", "role", "proxy", "receiver-substitution"):
            child = self.child()
            case = self.case(child)
            if mutation == "incomplete":
                child._completed_process = SimpleNamespace(returncode=0)
            elif mutation in ("stdout", "stderr"):
                setattr(child, "_" + mutation + "_eof", False)
            elif mutation == "live-reader":
                child.readers = [SimpleNamespace(is_alive=lambda: True)]
            elif mutation == "exit":
                child.process.returncode = 1
            elif mutation == "result":
                child.terminals[0]["status"] = "fail"
            elif mutation == "late-failure":
                harness.verify_sender_local_intake(child, case)
                child.failure = "later output failure"
            elif mutation == "after-result":
                child.events.append(copy.deepcopy(child.events[7]))
            elif mutation in ("run", "scenario"):
                child.events[7]["runId" if mutation == "run" else "scenario"] = "different"
            elif mutation == "role":
                child.role = "receiver"
            elif mutation == "proxy":
                event = TelemetryAdapterV2Test().windows([True] * 4, True)[0]
                child.events.insert(7, {**event, "runId": child.run, "scenario": child.scenario})
            else:
                event = ReceiverControlWriteMappingTest().child().events[-2]
                child.events[-2] = {**event, "runId": child.run, "scenario": child.scenario}
            with self.subTest(mutation=mutation), self.assertRaises(harness.HarnessError):
                harness.verify_sender_local_intake(child, case)
        child = self.child()
        with self.assertRaisesRegex(harness.HarnessError, "parent-owned"):
            harness.verify_case_evidence(child.events, [], self.case(child))
        with self.assertRaises(harness.HarnessError):
            harness.verify_sender_local_intake(child, {**self.case(child), "direction": "android-to-windows"})


class ParentContractTest(unittest.TestCase):
    def test_telemetry_requires_four_stages_and_matching_ordered_final(self):
        sender = [{"event": "telemetry-negotiation", "stage": stage, "direction": direction,
                   "supported": True} for stage, direction in (
                       ("sender-hello", "sent"), ("receiver-hello", "received"),
                       ("session-request", "sent"), ("session-accept", "received"))]
        final = {"event": "telemetry-status", "direction": "sent", "seq": "7", "version": 2, "final": True}
        terminal = {"event": "terminal-control", "direction": "sent", "type": "SESSION_END",
                    "finalSeq": "7", "cleanupSucceeded": True, "finalSkipReason": None}
        self.assertEqual("7", harness.verify_telemetry_evidence(sender, [final, terminal], True)["finalSeq"])
        invalid = (
            (sender[:-1], [final, terminal]),
            (sender, [terminal, final]),
            (sender, [final, {**terminal, "finalSeq": "8"}]),
            (sender, [final, {**terminal, "cleanupSucceeded": False}]),
            (sender, [terminal]),
        )
        for offers, events in invalid:
            with self.subTest(offers=offers, events=events), self.assertRaises(harness.HarnessError):
                harness.verify_telemetry_evidence(offers, events, True)
        received_final = {**final, "direction": "received"}
        received_terminal = {**terminal, "direction": "received"}
        received = sender + [received_final, received_terminal]
        self.assertEqual("received and matched",
                         harness.verify_telemetry_evidence(received, [final, terminal], True)["senderFinalObservation"])
        with self.assertRaises(harness.HarnessError):
            harness.verify_telemetry_evidence(sender + [{**received_final, "seq": "8"}], [final, terminal], True)

    def test_fallback_is_not_mislabeled_as_negotiated_final_success(self):
        sender = [{"event": "telemetry-negotiation", "stage": stage, "direction": direction,
                   "supported": supported} for stage, direction, supported in (
                       ("sender-hello", "sent", True), ("receiver-hello", "received", False),
                       ("session-request", "sent", False), ("session-accept", "received", False))]
        terminal = {"event": "terminal-control", "direction": "sent", "type": "SESSION_END",
                    "finalSeq": None, "cleanupSucceeded": None, "finalSkipReason": None}
        result = harness.verify_telemetry_evidence(sender, [terminal], False)
        self.assertFalse(result["negotiated"])
        with self.assertRaises(harness.HarnessError):
            harness.verify_telemetry_evidence(sender, [terminal], True)
        with self.assertRaises(harness.HarnessError):
            harness.verify_telemetry_evidence(sender, [{**terminal, "finalSeq": "7"}], False)

    def test_telemetry_output_rejects_noncanonical_sequences_and_peer_material(self):
        event = {"run": "r", "scenario": "telemetry-v2", "id": "start", "mode": "modeled",
                 "event": "telemetry-status", "direction": "sent", "seq": "7", "version": 2, "final": True}
        harness.Child.validate_event(event)
        for extra in ({"seq": "07"}, {"seq": 7}, {"seq": "-1"},
                      {"rows": ["not-allowed"]}, {"mediaToken": "not-allowed"}):
            with self.subTest(extra=extra), self.assertRaises(harness.HarnessError):
                harness.Child.validate_event({**event, **extra})

    def test_runtime_manifest_rejects_hash_and_directory_membership_drift(self):
        with tempfile.TemporaryDirectory(prefix="android-runtime-test-") as folder:
            root = Path(folder)
            host = root / "dotnet.exe"
            host.write_bytes(b"test-host")
            framework = root / "shared" / "Microsoft.NETCore.App" / "10.0.15"
            framework.mkdir(parents=True)
            fxr = root / "host" / "fxr" / "10.0.15"
            fxr.mkdir(parents=True)
            fxr_dll = fxr / "hostfxr.dll"
            fxr_dll.write_bytes(b"test-fxr")
            deps = framework / "Microsoft.NETCore.App.deps.json"
            deps.write_bytes(b"test-deps")
            library = framework / "coreclr.dll"
            library.write_bytes(b"test-library")
            data = {"root": folder, "host": "dotnet.exe", "runtime": "Microsoft.NETCore.App 10.0.15 win-arm64",
                    "directories": [str(fxr.relative_to(root)), str(framework.relative_to(root))], "files": [
                        {"path": str(path.relative_to(root)), "size": path.stat().st_size,
                         "sha256": hashlib.sha256(path.read_bytes()).hexdigest().upper()}
                        for path in (host, library, fxr_dll, deps)]}
            manifest = root / "manifest.json"
            manifest.write_text(json.dumps(data), encoding="utf-8")
            digest = hashlib.sha256(manifest.read_bytes()).hexdigest().upper()
            harness.verify_runtime_manifest(manifest, digest, host)
            library.write_bytes(b"changed-data")
            with self.assertRaisesRegex(harness.HarnessError, "drift"):
                harness.verify_runtime_manifest(manifest, digest, host)
            library.write_bytes(b"test-library")
            (framework / "unexpected.dll").write_bytes(b"unexpected")
            with self.assertRaisesRegex(harness.HarnessError, "membership"):
                harness.verify_runtime_manifest(manifest, digest, host)

    def test_selected_runtime_must_match_hashed_framework_and_hostfxr(self):
        root = Path(tempfile.gettempdir()) / "modeled-dotnet"
        ready = {"runtimeVersion": "10.0.15", "runtimeArchitecture": "arm64",
                 "runtimeDirectory": str(root / "shared" / "Microsoft.NETCore.App" / "10.0.15"),
                 "hostFxrPath": str(root / "host" / "fxr" / "10.0.15" / "hostfxr.dll")}
        harness.verify_runtime_selection(ready, {"root": str(root)})
        for extra in ({"runtimeVersion": "10.0.16"}, {"runtimeArchitecture": "x64"}, {"hostFxrPath": "elsewhere.dll"}):
            with self.subTest(extra=extra), self.assertRaises(harness.HarnessError):
                harness.verify_runtime_selection({**ready, **extra}, {"root": str(root)})

    def test_missing_v2_handoff_length_fails_before_any_child_launch(self):
        with tempfile.TemporaryDirectory(prefix="android-handoff-test-") as folder:
            path = Path(folder) / "handoff.json"
            path.write_text("{}", encoding="utf-8")
            with patch.object(harness, "verify_dotnet", return_value="dotnet"), \
                    patch.object(harness, "Child") as child, patch.object(harness, "WindowsChild") as windows:
                with self.assertRaisesRegex(harness.HarnessError, "externally pinned byte length"):
                    harness.telemetry_interop(["java"], folder, "dotnet", folder, Path(folder),
                                              "unused-android-manifest", "unused-sha", path, "0" * 64)
                child.assert_not_called()
                windows.assert_not_called()

    def test_v2_dispatch_preserves_per_role_aliases_and_gates_each_case_without_legacy_host_launch(self):
        with tempfile.TemporaryDirectory(prefix="android-v2-dispatch-") as folder:
            launch = str(Path(folder) / "android.json")
            cases = [{"id": name, "direction": profile[0], "androidScenario": profile[1],
                      "expectation": profile[2], "windowsScenario": "telemetry-supported" if
                      profile[2] == "negotiated-v2" else "telemetry-fallback"}
                     for name, profile in harness.CASE_PROFILES.items()]
            handoff = {"android": {"launch": {"path": launch, "sha256": "A" * 64}}, "cases": cases}
            runtime = {"schema": "redraincast.runtime-proof.v2"}

            def dispatch(*args, **kwargs):
                args[9]()
                args[9]()
                return {"directions": [{"caseId": kwargs["case"]["id"],
                                        "windowsScenario": args[8]}]}

            with patch.object(harness, "verify_telemetry_handoff", return_value=(handoff, runtime)) as gate, \
                    patch.object(harness, "verify_android"), patch.object(harness, "interop", side_effect=dispatch), \
                    patch.object(harness, "verify_dotnet", side_effect=AssertionError("legacy host launch")), \
                    patch.object(harness, "Child", side_effect=AssertionError("Android child launch")), \
                    patch.object(harness, "WindowsChild", side_effect=AssertionError("Windows child launch")):
                report = harness.telemetry_interop(
                    ["java"], folder, str(Path(folder) / "dotnet.exe"), folder, Path(folder),
                    launch, "A" * 64, str(Path(folder) / "handoff.json"), "B" * 64, 123)
            self.assertEqual(9, gate.call_count)
            self.assertEqual([case["id"] for case in cases], [case["caseId"] for case in report["cases"]])
            self.assertEqual(["telemetry-supported"] * 2 + ["telemetry-fallback"] * 2,
                             [case["windowsScenario"] for case in report["cases"]])
            for case in report["cases"]:
                self.assertEqual(["before", "after"], [check["phase"] for check in case["identityChecks"]])

    def test_missing_duplicate_and_nonzero_terminal_fail(self):
        for exit_code, terminals in ((0, []), (1, [{"ok": True}]), (0, [{"ok": True}, {"ok": True}]), (0, [{"ok": False}])):
            with self.subTest(exit_code=exit_code, terminals=terminals):
                with self.assertRaises(harness.HarnessError):
                    harness.Child.verify_terminal(exit_code, terminals)

    def test_exactly_one_successful_terminal_and_zero_exit(self):
        harness.Child.verify_terminal(0, [{"ok": True}])

    def test_windows_partial_result_is_allowed_but_unknown_completeness_is_not(self):
        result = {"status": "pass", "cleanup": "complete", "completeness": "partial", "error": None}
        harness.WindowsChild.verify_terminal(0, [result])
        for extra in ({"completeness": "unknown"}, {"cleanup": "unknown"}, {"error": "failure"}):
            with self.subTest(extra=extra), self.assertRaises(harness.HarnessError):
                harness.WindowsChild.verify_terminal(0, [{**result, **extra}])

    def test_correlated_output_rejects_control_secrets_and_invalid_pts(self):
        proof = {"run": "r", "scenario": "baseline", "id": "1", "event": "proof",
                 "mode": "modeled", "kind": "video-rendered", "track": 1, "generation": 1,
                 "ptsUs": "1000000"}
        harness.Child.validate_event(proof)
        for extra in ({"mediaToken": "not-a-real-token"}, {"ptsUs": "-1"}, {"generation": True}):
            with self.subTest(extra=extra):
                with self.assertRaises(harness.HarnessError):
                    harness.Child.validate_event({**proof, **extra})

    def test_missing_terminal_is_rejected_from_an_actual_owned_child(self):
        child = harness.Child([sys.executable, "-c", "pass"], str(Path(__file__).parent), "r")
        try:
            with self.assertRaisesRegex(harness.HarnessError, "exited"):
                child.until(lambda event: event["event"] == "terminal", timeout=5)
        finally:
            child.close()

    def test_windows_output_byte_overflow_fails_an_actual_owned_child(self):
        child = harness.WindowsChild(
            [sys.executable, "-c", "import sys; sys.stdout.write('x'*4097+'\\n')"],
            str(Path(__file__).parent), "r", "dual-track")
        try:
            with self.assertRaisesRegex(harness.HarnessError, "overflow"):
                child.until(lambda event: event["event"] == "result", timeout=5)
        finally:
            child.close()

    def test_runtime_dependency_drift_is_rejected_before_launch(self):
        with tempfile.TemporaryDirectory(prefix="android-harness-test-") as folder:
            runtime_folder = Path(folder) / "runtime"
            runtime_folder.mkdir()
            artifact = runtime_folder / "runtime.bin"
            artifact.write_bytes(b"modeled-runtime")
            files = {str(artifact): {"bytes": artifact.stat().st_size,
                                    "sha256": hashlib.sha256(artifact.read_bytes()).hexdigest().upper()}}
            identity = {"files": files, "directories": {str(runtime_folder): ["runtime.bin"]}, "missing": []}
            encoded = json.dumps(identity, sort_keys=True, separators=(",", ":")).encode("utf-8")
            manifest = Path(folder) / "manifest.json"
            manifest.write_text(json.dumps({"argv": ["java"], "cwd": folder, **identity,
                                            "sha256": hashlib.sha256(encoded).hexdigest().upper()}), encoding="utf-8")
            harness.verify_android(manifest, ["java"], folder)
            artifact.write_bytes(b"changed-runtime")
            with self.assertRaisesRegex(harness.HarnessError, "drift|changed"):
                harness.verify_android(manifest, ["java"], folder)
            artifact.write_bytes(b"modeled-runtime")
            (runtime_folder / "unexpected.class").write_bytes(b"unexpected")
            with self.assertRaisesRegex(harness.HarnessError, "directory contents changed"):
                harness.verify_android(manifest, ["java"], folder)


if __name__ == "__main__":
    unittest.main()
