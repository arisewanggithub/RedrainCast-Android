"""Parent-owned local child runner; modeled Android JVM output is not native playback."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PureWindowsPath
import queue
import re
import shutil
import stat
import subprocess
import sys
import threading
import time

MAX_LINE = 16_384
MAX_BYTES = 1_048_576
MAX_EVENTS = 4096
MAX_COMMANDS = 64
CHILD_WALL_SECONDS = 120
sys.dont_write_bytecode = True


class HarnessError(RuntimeError):
    pass


def canonical_sequence(value):
    return (isinstance(value, str) and value.isascii() and value.isdigit() and len(value) <= 19 and
            0 < int(value) <= 9_223_372_036_854_775_807 and str(int(value)) == value)


def verify_telemetry_evidence(sender_events, receiver_events, negotiated):
    stages = ("sender-hello", "receiver-hello", "session-request", "session-accept")
    supported = {}
    for events in (sender_events, receiver_events):
        observed_stages = []
        seen = set()
        for event in events:
            if event.get("event") != "telemetry-negotiation":
                continue
            stage = event.get("stage")
            value = event.get("supported")
            key = (stage, event.get("direction"))
            if (stage not in stages or type(value) is not bool or
                    event.get("direction") not in ("sent", "received") or key in seen):
                raise HarnessError("invalid or duplicate telemetry negotiation evidence")
            seen.add(key)
            observed_stages.append(stages.index(stage))
            if stage in supported and supported[stage] != value:
                raise HarnessError("peer telemetry negotiation evidence disagrees")
            supported[stage] = value
        if observed_stages != sorted(observed_stages):
            raise HarnessError("telemetry negotiation evidence out of order")
    if set(supported) != set(stages):
        raise HarnessError("missing four-stage telemetry negotiation evidence")
    if negotiated:
        if not all(supported.values()):
            raise HarnessError("telemetry v2 was not negotiated")
    elif supported["session-request"] or supported["session-accept"]:
        raise HarnessError("fallback unexpectedly selected telemetry")

    receiver_status = [event for event in receiver_events if event.get("event") == "telemetry-status"]
    terminals = [(index, event) for index, event in enumerate(receiver_events)
                 if event.get("event") == "terminal-control"]
    if len(terminals) != 1:
        raise HarnessError("missing or duplicate receiver terminal control")
    terminal_index, terminal = terminals[0]
    if terminal.get("direction") != "sent" or terminal.get("type") != "SESSION_END":
        raise HarnessError("receiver did not send expected SESSION_END")
    received_terminals = [event for event in sender_events if event.get("event") == "terminal-control"]
    if len(received_terminals) > 1 or any(
            event.get("direction") != "received" or event.get("type") != "SESSION_END"
            for event in received_terminals):
        raise HarnessError("contradictory sender terminal observation")
    if not negotiated:
        if receiver_status or any(event.get("event") == "telemetry-status" for event in sender_events):
            raise HarnessError("fallback emitted session telemetry")
        if any(event.get(field) is not None for event in [terminal, *received_terminals]
               for field in ("finalSeq", "cleanupSucceeded", "finalSkipReason")):
            raise HarnessError("fallback terminal carried telemetry metadata")
        return {"negotiated": False, "finalSeq": None, "receiverFinal": "not negotiated"}

    finals = [(index, event) for index, event in enumerate(receiver_events)
              if event.get("event") == "telemetry-status" and event.get("final") is True]
    if len(finals) != 1:
        raise HarnessError("missing or duplicate receiver final STATUS")
    final_index, final = finals[0]
    sequence = final.get("seq")
    if not canonical_sequence(sequence):
        raise HarnessError("invalid receiver final sequence")
    if (final.get("version") != 2 or final.get("direction") != "sent" or
            final_index >= terminal_index or terminal.get("finalSeq") != sequence or
            terminal.get("cleanupSucceeded") is not True or terminal.get("finalSkipReason") is not None):
        raise HarnessError("receiver final STATUS/terminal sequence or cleanup mismatch")
    received_finals = [event for event in sender_events
                       if event.get("event") == "telemetry-status" and event.get("final") is True]
    if len(received_finals) > 1 or any(
            event.get("direction") != "received" or event.get("seq") != sequence or event.get("version") != 2
            for event in received_finals):
        raise HarnessError("contradictory sender final STATUS observation")
    if any(event.get("finalSeq") != sequence or event.get("cleanupSucceeded") is not True or
           event.get("finalSkipReason") is not None for event in received_terminals):
        raise HarnessError("sender terminal observation differs from receiver")
    return {"negotiated": True, "finalSeq": sequence, "receiverFinal": "sent and matched",
            "senderFinalObservation": "received and matched" if received_finals and received_terminals
            else "unverified: missing actual sender read evidence"}


WIRE_STAGES = {"helloOffer": "sender-hello", "helloAck": "receiver-hello",
               "sessionRequest": "session-request", "sessionAccept": "session-accept"}
WINDOWS_TELEMETRY_FIELDS = {
    "telemetryHandshake": {"stage", "present", "supported", "suppressed", "observation", "direction",
                           "fieldPresence", "fieldType", "capabilityVersion", "unsupportedReason"},
    "telemetryBatch": {"seq", "final", "version"},
    "telemetryTerminal": {"type", "finalSeq", "cleanupSucceeded", "finalMatched", "complete",
                          "finalSeqPresent", "cleanupSucceededPresent", "finalSkipReasonPresent"},
    "telemetryProxyError": {"error"},
}


def validate_windows_telemetry(event):
    name = event["event"]
    metadata = {key: value for key, value in event.items() if key not in ("runId", "scenario", "id")}
    if name in ("telemetryBatch", "telemetryTerminal"):
        for field, expected in (("observation", "forwarded"), ("direction", "receiverToSender")):
            if field in metadata and metadata.pop(field) != expected:
                raise HarnessError(f"{name}: invalid forwarded receiver-flow evidence")
    _object_fields(metadata,
                   {"event"} | WINDOWS_TELEMETRY_FIELDS[name], name)
    if name == "telemetryProxyError":
        raise HarnessError("Windows telemetry observer reported an error")
    if name == "telemetryHandshake":
        stage = event["stage"]
        if (stage not in WIRE_STAGES or any(type(event[field]) is not bool for field in
                                          ("present", "supported", "suppressed")) or
                event["present"] != event["supported"] or event["observation"] != "forwarded"):
            raise HarnessError("invalid Windows handshake support/observation")
        expected_flow = ("senderToReceiver" if stage in ("helloOffer", "sessionRequest")
                         else "receiverToSender")
        if event["direction"] != expected_flow:
            raise HarnessError("Windows handshake wire-flow disagreement")
        if event["suppressed"]:
            raise HarnessError("proxy mutation does not satisfy a clean telemetry case")
        presence = event["fieldPresence"]
        field_type = event["fieldType"]
        version = event["capabilityVersion"]
        reason = event["unsupportedReason"]
        if presence not in ("present", "absent"):
            raise HarnessError("Windows capability field presence is unavailable")
        if field_type is not None and field_type not in (
                "object", "array", "string", "number", "true", "false", "null", "undefined"):
            raise HarnessError("invalid capability JSON field type")
        if version is not None and (type(version) is not int or not -(2 ** 31) <= version < 2 ** 31):
            raise HarnessError("invalid observed capability version")
        if reason is not None and reason not in ("unsupported-version", "unsupported-parameters", "invalid"):
            raise HarnessError("invalid typed unsupported capability reason")
        if presence == "absent" and (
                event["supported"] or field_type is not None or version is not None or reason is not None):
            raise HarnessError("contradictory absent capability evidence")
        if presence == "present" and field_type is None:
            raise HarnessError("present capability lacks its actual JSON type")
        if event["supported"] and (
                presence != "present" or field_type != "object" or version != 2 or reason is not None):
            raise HarnessError("supported telemetry lacks canonical v2 field evidence")
    elif name == "telemetryBatch":
        if not canonical_sequence(event["seq"]) or type(event["final"]) is not bool or type(
                event["version"]) is not int or event["version"] != 2:
            raise HarnessError("invalid or unproven Windows v2 batch")
    else:
        if (event["type"] not in ("SessionEnd", "Stop", "Error") or any(
                type(event[field]) is not bool for field in
                ("finalMatched", "complete", "finalSeqPresent", "cleanupSucceededPresent", "finalSkipReasonPresent"))):
            raise HarnessError("invalid Windows terminal metadata")
        if event["finalSeq"] is not None and not canonical_sequence(event["finalSeq"]):
            raise HarnessError("invalid Windows terminal sequence")
        if event["cleanupSucceeded"] is not None and type(event["cleanupSucceeded"]) is not bool:
            raise HarnessError("invalid Windows terminal cleanup")
        if ((not event["finalSeqPresent"] and event["finalSeq"] is not None) or
                (not event["cleanupSucceededPresent"] and event["cleanupSucceeded"] is not None)):
            raise HarnessError("Windows terminal presence/value disagreement")


DIRECT_SCHEMAS = {
    "sender": "redraincast.direct-sender-handshake.v1",
    "receiver": "redraincast.direct-receiver-handshake.v1",
}
DIRECT_HANDSHAKE_FIELDS = {
    "event", "schema", "runId", "scenario", "localEndpoint", "direction", "stage", "phase",
    "provenance", "controlType", "validation", "issue", "connectionOrdinal", "localAtNs", "capability",
}
DIRECT_COUNTERS = {"droppedCount", "invalidObservationCount", "rejectedAfterRetireCount"}
DIRECT_FENCE_FIELDS = {
    "event", "runId", "scenario", "scope", "producerFence", "retiredAndDrained",
    "countSaturated", "complete",
} | DIRECT_COUNTERS
DIRECT_NUMBERS = ("version", "intervalMs", "maxBatchBytes")
DIRECT_WRITE_FIELDS = {
    "event", "runId", "scenario", "stage", "direction", "phase", "provenance",
    "connectionOrdinal", "localAtNs", "fieldPresence", "fieldType", "outcome", "selected",
} | set(DIRECT_NUMBERS) | {name + "State" for name in DIRECT_NUMBERS}
DIRECT_EVENTS = {
    "directTelemetry", "directTelemetryEvidence", "directSenderHandshake", "directSenderHandshakeEvidence",
    "directReceiverHandshake", "directReceiverHandshakeEvidence",
}
RECEIVER_WRITE_SCHEMA = "redraincast.direct-receiver-control-write.v1"
RECEIVER_WRITE_EVENTS = {"directReceiverControlWrite", "directReceiverControlWriteEvidence"}
RECEIVER_STATUS_FIELDS = {
    "version", "sequence", "atNs", "final", "dropped", "coalesced", "omitted", "unsent",
    "currentRows", "eventsRows", "hasFirstPressure", "hasFirstFailure",
}
RECEIVER_WRITE_BOOLEANS = {
    "observerEnabled", "producerJoined", "retiredAndDrained", "controlWriteObservationFailed",
    "countSaturated", "expectedStagesComplete", "complete",
}
SENDER_INTAKE_SCHEMA = "redraincast.direct-sender-local-intake.v1"
SENDER_INTAKE_EVENTS = {
    "directSenderLocalIntakeConfiguration", "directSenderLocalIntake", "directSenderLocalIntakeEvidence",
}
SENDER_INTAKE_BOOLEANS = {
    "observerEnabled", "readerSettlementSucceeded", "producerCompleted", "failed", "retiredAndDrained",
    "countSaturated", "expectedStagesComplete", "complete",
}


def _direct_integer(value, maximum=2 ** 63 - 1):
    return type(value) is int and 0 < value <= maximum


def _direct_decimal(value):
    return value == "0" or canonical_sequence(value)


def _direct_field(field, sender):
    _object_fields(field, {"state", "kind", "value"}, "direct capability integer")
    state, kind, value = field["state"], field["kind"], field["value"]
    if state == "value" and kind == "number" and _direct_integer(value, 2 ** 31 - 1):
        return
    pairs = [("unobserved", "unobserved")]
    if sender:
        pairs += [("absent", "missing"), ("null", "null")]
        if state == "invalid" and kind in ("object", "array", "string", "number", "boolean") and value is None:
            return
    if value is not None or (state, kind) not in pairs:
        raise HarnessError("invalid direct capability integer state/kind/value")


def _direct_capability(capability, stage, sender):
    _object_fields(capability, {"outcome", "containerKind", "selected", *DIRECT_NUMBERS}, "direct capability")
    for name in DIRECT_NUMBERS:
        _direct_field(capability[name], sender)
    outcome, container, selected = capability["outcome"], capability["containerKind"], capability["selected"]
    if outcome not in ("absent", "supported", "unsupportedVersion", "unsupportedParameters"):
        raise HarnessError("invalid direct capability outcome")
    if selected is not None and type(selected) is not bool:
        raise HarnessError("invalid direct capability selection")
    values = tuple(capability[name]["value"] for name in DIRECT_NUMBERS)
    states = tuple(capability[name]["state"] for name in DIRECT_NUMBERS)
    if outcome == "absent":
        valid = container == "missing" and states == ("unobserved",) * 3
    elif outcome == "supported":
        valid = container == "object" and states == ("value",) * 3 and values == (2, 1000, 8192)
    elif outcome == "unsupportedVersion":
        subordinate = all(state != "unobserved" for state in states[1:]) if sender else (
            states[1:] == ("unobserved", "unobserved"))
        valid = container == "object" and states[0] == "value" and values[0] != 2 and subordinate
    elif outcome == "unsupportedParameters":
        valid = (container == "object" and states == ("value",) * 3 and values[0] == 2 and
                 values[1:] != (1000, 8192))
    else:
        valid = False
    hello = stage in ("helloOffer", "helloAck")
    expected_selected = (None if hello or sender and outcome.startswith("unsupported")
                         else outcome == "supported")
    if not valid or selected is not expected_selected:
        raise HarnessError("contradictory direct capability outcome/selection")


def validate_windows_direct(event):
    """Validate metadata only; a valid record does not establish a successful handshake."""
    if not isinstance(event, dict) or event.get("event") not in tuple(DIRECT_EVENTS):
        raise HarnessError("unknown direct Windows event")
    name = event["event"]
    receiver = name.startswith("directReceiver")
    role = "receiver" if receiver else "sender"
    if (not isinstance(event.get("runId"), str) or
            re.fullmatch(r"[A-Za-z0-9_-]{1,64}", event["runId"]) is None or
            event.get("scenario") not in (("telemetry-supported", "telemetry-fallback") if receiver else
                                          ("dual-track", "telemetry-supported", "telemetry-fallback"))):
        raise HarnessError("invalid direct Windows correlation")
    if name.endswith("Evidence"):
        fields = DIRECT_FENCE_FIELDS | ({"schema"} if name != "directTelemetryEvidence" else set())
        if receiver:
            fields |= {"handshakeObservationFailed"}
        _object_fields(event, fields, "direct evidence")
        scope = ("receiverControlHandshake" if receiver else
                 "senderControlWrites" if name == "directTelemetryEvidence" else "senderControlHandshake")
        fence = "receiverHandshakeObservationCompletion" if receiver else "senderRunCompleted"
        if (event["scope"] != scope or event["producerFence"] != fence or
                name != "directTelemetryEvidence" and event["schema"] != DIRECT_SCHEMAS[role] or
                any(type(event[field]) is not bool for field in
                    ("retiredAndDrained", "countSaturated", "complete")) or
                receiver and type(event["handshakeObservationFailed"]) is not bool or
                any(not _direct_decimal(event[field]) for field in DIRECT_COUNTERS)):
            raise HarnessError("invalid direct evidence schema/fence/counters")
        if any(int(event[field]) > int(event["droppedCount"]) for field in
               ("invalidObservationCount", "rejectedAfterRetireCount")):
            raise HarnessError("direct evidence subset exceeds dropped count")
        return
    _object_fields(event, DIRECT_WRITE_FIELDS if name == "directTelemetry" else DIRECT_HANDSHAKE_FIELDS,
                   "direct handshake")
    if not _direct_integer(event["connectionOrdinal"]) or not _direct_decimal(event["localAtNs"]):
        raise HarnessError("invalid direct ordinal/local clock")
    stage, phase = event["stage"], event["phase"]
    if name == "directTelemetry":
        if (stage not in ("helloOffer", "sessionRequest") or event["direction"] != "senderToReceiver" or
                phase != "writeCompleted" or event["provenance"] != "localGeneratedValidated"):
            raise HarnessError("invalid direct sender write boundary")
        for field in DIRECT_NUMBERS:
            state, value = event[field + "State"], event[field]
            if (state not in ("unobserved", "absent", "null", "value", "invalid") or
                    (not _direct_integer(value, 2 ** 31 - 1) if state == "value" else value is not None)):
                raise HarnessError("invalid direct write integer state/value")
        outcome = event["outcome"]
        states = tuple(event[field + "State"] for field in DIRECT_NUMBERS)
        values = tuple(event[field] for field in DIRECT_NUMBERS)
        if outcome == "absent":
            valid = (event["fieldPresence"] == "absent" and event["fieldType"] == "missing" and
                     states == ("unobserved",) * 3)
        else:
            valid = event["fieldPresence"] == "present" and event["fieldType"] == "object"
            if outcome == "supported":
                valid &= states == ("value",) * 3 and values == (2, 1000, 8192)
            elif outcome == "unsupportedVersion":
                valid &= states[0] == "value" and values[0] != 2 and all(
                    state != "unobserved" for state in states[1:])
            elif outcome == "unsupportedParameters":
                valid &= states == ("value",) * 3 and values[0] == 2 and values[1:] != (1000, 8192)
            else:
                valid = False
        selected = None if stage == "helloOffer" or outcome in (
            "unsupportedVersion", "unsupportedParameters") else outcome == "supported"
        if not valid or event["selected"] is not selected:
            raise HarnessError("contradictory direct write presence/outcome")
        return
    if event["schema"] != DIRECT_SCHEMAS[role] or event["localEndpoint"] != role:
        raise HarnessError("invalid direct handshake schema/endpoint")
    control = "hello" if stage in ("helloOffer", "helloAck") else stage
    if event["controlType"] != control:
        if not (receiver and stage == "terminal" and event["controlType"] == "reject"):
            raise HarnessError("direct handshake stage/control mismatch")
    inbound = (stage in ("helloOffer", "sessionRequest") if receiver else
               stage in ("helloAck", "sessionAccept"))
    if inbound:
        if event["direction"] != ("senderToReceiver" if receiver else "receiverToSender"):
            raise HarnessError("invalid direct inbound direction")
        if phase == "readCompleted":
            if (event["provenance"], event["validation"], event["issue"], event["capability"]) != (
                    "uninspectedWire", "uninspected", "none", None):
                raise HarnessError("invalid direct uninspected read")
            return
        if (phase not in (("validated", "consumed") if receiver and stage == "sessionRequest" else
                          ("validated",)) or event["provenance"] != "receivedValidated"):
            raise HarnessError("invalid direct validation boundary")
        if event["validation"] == "invalid":
            issues = ("otherProtocolRejection", "unnegotiated") if receiver and stage == "sessionRequest" else (
                "otherProtocolRejection",)
            if phase != "validated" or event["issue"] not in issues or event["capability"] is not None:
                raise HarnessError("invalid direct protocol rejection")
            return
    elif not (receiver and stage in ("helloAck", "sessionAccept", "terminal") and
              event["direction"] == "receiverToSender" and phase == "writeCompleted" and
              event["provenance"] == "localGeneratedValidated"):
        raise HarnessError("invalid direct outbound boundary")
    if event["validation"] != "valid" or event["issue"] != "none":
        raise HarnessError("invalid direct validated observation")
    if stage == "terminal":
        if event["capability"] is not None:
            raise HarnessError("setup REJECT cannot project a capability")
    else:
        _direct_capability(event["capability"], stage, not receiver)


def validate_receiver_control_write(event):
    """Validate the receiver-only write schema, without promoting packet claims to proof."""
    if not isinstance(event, dict) or event.get("event") not in tuple(RECEIVER_WRITE_EVENTS):
        raise HarnessError("unknown direct receiver control-write event")
    evidence = event["event"] == "directReceiverControlWriteEvidence"
    fields = (DIRECT_FENCE_FIELDS | {"schema", *RECEIVER_WRITE_BOOLEANS} if evidence else
              DIRECT_HANDSHAKE_FIELDS - {"capability"} | {"status", "terminal"})
    _object_fields(event, fields, "direct receiver control-write")
    if (event["schema"] != RECEIVER_WRITE_SCHEMA or not isinstance(event["runId"], str) or
            re.fullmatch(r"[A-Za-z0-9_-]{1,64}", event["runId"]) is None or
            event["scenario"] not in ("telemetry-supported", "telemetry-fallback")):
        raise HarnessError("invalid direct receiver control-write schema/correlation")
    if evidence:
        if (event["scope"] != "receiverControlWrites" or
                event["producerFence"] != "receiverControlWriteObservationCompletion" or
                any(type(event[field]) is not bool for field in RECEIVER_WRITE_BOOLEANS) or
                any(not _direct_decimal(event[field]) for field in DIRECT_COUNTERS)):
            raise HarnessError("invalid receiver control-write fence/types")
        if any(int(event[field]) > int(event["droppedCount"]) for field in
               ("invalidObservationCount", "rejectedAfterRetireCount")):
            raise HarnessError("receiver control-write subset exceeds dropped count")
        return
    if ((event["localEndpoint"], event["direction"], event["phase"], event["provenance"],
         event["validation"], event["issue"]) !=
            ("receiver", "receiverToSender", "writeCompleted", "localGeneratedValidated", "valid", "none") or
            not _direct_integer(event["connectionOrdinal"]) or not _direct_decimal(event["localAtNs"])):
        raise HarnessError("invalid receiver control-write endpoint/boundary/ordinal/time")
    _validate_control_payload(event)


def _validate_control_payload(event):
    """The acknowledged receiver-write and sender-intake schemas share only this payload."""
    if event["stage"] == "status" and event["controlType"] == "status":
        if event["terminal"] is not None:
            raise HarnessError("STATUS cannot contain terminal projection")
        status = event["status"]
        _object_fields(status, RECEIVER_STATUS_FIELDS, "receiver STATUS")
        if (type(status["version"]) is not int or status["version"] != 2 or
                not _direct_integer(status["sequence"]) or
                any(type(status[field]) is not int or not 0 <= status[field] <= 2 ** 63 - 1
                    for field in ("atNs", "dropped", "coalesced", "omitted", "unsent")) or
                any(type(status[field]) is not int or not 0 <= status[field] <= 64
                    for field in ("currentRows", "eventsRows")) or
                any(type(status[field]) is not bool for field in ("final", "hasFirstPressure", "hasFirstFailure"))):
            raise HarnessError("invalid receiver STATUS numeric/boolean metadata")
        return
    if (event["stage"] != "terminal" or event["controlType"] not in ("stop", "sessionEnd", "error") or
            event["status"] is not None):
        raise HarnessError("invalid receiver telemetry-terminal boundary")
    terminal = event["terminal"]
    _object_fields(terminal, {"finalSequence", "cleanupSucceeded", "finalSkipReason"}, "receiver terminal")
    for name, field in terminal.items():
        _object_fields(field, {"state", "kind", "value"}, "receiver terminal field")
        state, kind, value = field["state"], field["kind"], field["value"]
        if (state, kind, value) == ("absent", "missing", None):
            continue
        if name == "finalSequence":
            valid = ((state, kind, value) == ("null", "null", None) or
                     state == "value" and kind == "string" and canonical_sequence(value))
        elif name == "cleanupSucceeded":
            valid = state == "value" and kind == "boolean" and type(value) is bool
        else:
            valid = (state == "value" and kind == "string" and value in
                     ("preparationTimeout", "preparationFailed", "unavailable", "writeSkipped"))
        if not valid:
            raise HarnessError("invalid receiver terminal presence/kind/value")
    if terminal["finalSequence"]["state"] == terminal["finalSkipReason"]["state"] == "value":
        raise HarnessError("receiver terminal cannot contain both final sequence and skip")


def validate_sender_local_intake(event):
    if not isinstance(event, dict) or event.get("event") not in tuple(SENDER_INTAKE_EVENTS):
        raise HarnessError("unknown direct sender local-intake event")
    name = event["event"]
    if name == "directSenderLocalIntakeConfiguration":
        fields = {"event", "schema", "runId", "scenario", "enabled", "sinkBinding"}
    elif name == "directSenderLocalIntakeEvidence":
        fields = DIRECT_FENCE_FIELDS | {"schema", "connectionOrdinal", *SENDER_INTAKE_BOOLEANS}
    else:
        fields = DIRECT_HANDSHAKE_FIELDS - {"capability"} | {"status", "terminal"}
    _object_fields(event, fields, "direct sender local intake")
    if (event["schema"] != SENDER_INTAKE_SCHEMA or not isinstance(event["runId"], str) or
            re.fullmatch(r"[A-Za-z0-9_-]{1,64}", event["runId"]) is None or
            event["scenario"] not in ("dual-track", "telemetry-supported", "telemetry-fallback")):
        raise HarnessError("invalid direct sender local-intake schema/correlation")
    if name == "directSenderLocalIntakeConfiguration":
        if event["enabled"] is not True or event["sinkBinding"] != "sameObserverAsControlObserver":
            raise HarnessError("sender local intake requires explicit enabled shared-sink configuration")
        return
    if name == "directSenderLocalIntakeEvidence":
        if (event["scope"] != "senderLocalTelemetryIntake" or
                event["producerFence"] != "senderIntakeReaderSettlementAndProducerSeal" or
                event["connectionOrdinal"] is not None and not _direct_integer(event["connectionOrdinal"]) or
                any(type(event[field]) is not bool for field in SENDER_INTAKE_BOOLEANS) or
                any(not _direct_decimal(event[field]) for field in DIRECT_COUNTERS)):
            raise HarnessError("invalid sender local-intake fence/binding/types")
        if any(int(event[field]) > int(event["droppedCount"]) for field in
               ("invalidObservationCount", "rejectedAfterRetireCount")):
            raise HarnessError("sender local-intake subset exceeds dropped count")
        return
    if ((event["localEndpoint"], event["direction"], event["phase"], event["provenance"],
         event["validation"], event["issue"]) !=
            ("sender", "receiverToSender", "consumed", "receivedValidated", "valid", "none") or
            not _direct_integer(event["connectionOrdinal"]) or not _direct_decimal(event["localAtNs"])):
        raise HarnessError("invalid sender local-intake boundary/ordinal/time")
    _validate_control_payload(event)


def verify_direct_handshake(child, case):
    """Map one completed parent-owned Windows child, without claiming a full transaction."""
    role = "sender" if case.get("direction") == "windows-to-android" else "receiver"
    if case.get("direction") not in ("windows-to-android", "android-to-windows") or not isinstance(
            child, WindowsChild) or child.role != role:
        raise HarnessError("direct handshake lacks parent-bound Windows role")
    if (child._completed_process is not child.process or child.process.returncode != 0 or child.failure or
            not child._stdout_eof or not child._stderr_eof or any(reader.is_alive() for reader in child.readers)):
        raise HarnessError("direct handshake requires successful exit and complete output")
    child.verify_terminal(child.process.returncode, child.terminals)
    if (not child.events or child.events[-1] is not child.terminals[0] or
            child.run != case.get("id") or child.scenario != case.get("windowsScenario")):
        raise HarnessError("direct handshake terminal/case correlation mismatch")
    raw = []
    records = []
    fences = []
    for index, event in enumerate(child.events):
        child.validate_correlated_event(event)
        name = event["event"]
        if name in WINDOWS_TELEMETRY_FIELDS or name in (
                "telemetry-negotiation", "telemetry-status", "terminal-control"):
            raise HarnessError("proxy/unapproved Windows evidence is not eligible for direct mapping")
        if name not in DIRECT_EVENTS:
            continue
        if name.startswith("directReceiver") != (role == "receiver"):
            raise HarnessError("direct observer belongs to another process role")
        raw.append(event)
        (fences if name.endswith("Evidence") else records).append((index, event))
    if role == "sender":
        expected = [("directTelemetry", "helloOffer", "writeCompleted"),
                    ("directSenderHandshake", "helloAck", "readCompleted"),
                    ("directSenderHandshake", "helloAck", "validated"),
                    ("directTelemetry", "sessionRequest", "writeCompleted"),
                    ("directSenderHandshake", "sessionAccept", "readCompleted"),
                    ("directSenderHandshake", "sessionAccept", "validated")]
        fence_names = ["directTelemetryEvidence", "directSenderHandshakeEvidence"]
        canonical = (0, 2, 3, 5)
    else:
        expected = [("directReceiverHandshake", "helloOffer", "readCompleted"),
                    ("directReceiverHandshake", "helloOffer", "validated"),
                    ("directReceiverHandshake", "helloAck", "writeCompleted"),
                    ("directReceiverHandshake", "sessionRequest", "readCompleted"),
                    ("directReceiverHandshake", "sessionRequest", "validated"),
                    ("directReceiverHandshake", "sessionRequest", "consumed"),
                    ("directReceiverHandshake", "sessionAccept", "writeCompleted")]
        fence_names = ["directReceiverHandshakeEvidence"]
        canonical = (1, 2, 5, 6)
    if [(event["event"], event["stage"], event["phase"]) for _, event in records] != expected:
        raise HarnessError("missing, duplicate, rejected or out-of-order direct handshake stages")
    ordinals = {event["connectionOrdinal"] for _, event in records}
    if len(ordinals) != 1:
        raise HarnessError("cross-ordinal direct handshake evidence")
    if any(event.get("validation") == "invalid" for _, event in records):
        raise HarnessError("direct handshake protocol rejection")
    if ([event["event"] for _, event in fences] != fence_names or
            not fences or fences[0][0] <= records[-1][0]):
        raise HarnessError("missing, duplicate or premature direct handshake fence")
    for _, fence in fences:
        if (not fence["retiredAndDrained"] or not fence["complete"] or fence["countSaturated"] or
                fence.get("handshakeObservationFailed", False) or
                any(fence[field] != "0" for field in DIRECT_COUNTERS)):
            raise HarnessError("incomplete or lossy direct handshake fence")
    if role == "receiver" and records[4][1]["capability"] != records[5][1]["capability"]:
        raise HarnessError("validated/consumed request capability mismatch")
    expectation = case.get("expectation")
    if expectation not in ("negotiated-v2", "no-offer", "offer-declined"):
        raise HarnessError("unapproved direct case expectation")
    vector = ([True] * 4 if expectation == "negotiated-v2" else
              [False] * 4 if expectation == "no-offer" else [True, False, False, False])
    stages = {}
    for stage, record_index, supported in zip(WIRE_STAGES.values(), canonical, vector):
        event = records[record_index][1]
        outcome = event["outcome"] if event["event"] == "directTelemetry" else event["capability"]["outcome"]
        presence = "absent" if outcome == "absent" else "present"
        if (outcome == "supported") is not supported or presence != ("present" if supported else "absent"):
            raise HarnessError(f"{stage}: wrong explicit direct stage/presence vector")
        stages[stage] = {"supported": supported, "fieldPresence": presence, "observation": event}
    return {"scope": "control-handshake-only", "localEndpoint": role,
            "connectionOrdinal": next(iter(ordinals)), "stages": stages, "rawWindowsEvents": raw,
            "limitation": "not STATUS/final/terminal, peer receipt or cleanup evidence"}


def _verify_control_stop_stages(records, selected):
    if not selected:
        if records:
            raise HarnessError("unselected telemetry cannot supply control observations")
        return
    if (len(records) < 2 or records[-1]["controlType"] != "sessionEnd" or
            any(event["stage"] != "status" for event in records[:-1])):
        raise HarnessError("modeled stop requires STATUS then exactly one SESSION_END")
    for sequence, event in enumerate(records[:-1], 1):
        status = event["status"]
        if status["sequence"] != sequence or status["final"] is not (sequence == len(records) - 1):
            raise HarnessError("STATUS requires contiguous sequences and exactly last final")
    terminal = records[-1]["terminal"]
    if (terminal["finalSequence"] != {"state": "value", "kind": "string", "value": str(len(records) - 1)} or
            terminal["cleanupSucceeded"] != {"state": "value", "kind": "boolean", "value": True} or
            terminal["finalSkipReason"] != {"state": "absent", "kind": "missing", "value": None}):
        raise HarnessError("successful-stop requires matching final sequence, cleanup true, no skip")


def verify_receiver_control_writes(child, case):
    """Prove only the receiver's scoped writes for the agreed modeled sender-stop scenario."""
    if case.get("direction") != "android-to-windows":
        raise HarnessError("receiver control writes require parent-bound receiver direction")
    handshake = verify_direct_handshake(child, case)
    writes = [(index, event) for index, event in enumerate(child.events)
              if event["event"] == "directReceiverControlWrite"]
    fences = [(index, event) for index, event in enumerate(child.events)
              if event["event"] == "directReceiverControlWriteEvidence"]
    handshake_fence = next(index for index, event in enumerate(child.events)
                           if event["event"] == "directReceiverHandshakeEvidence")
    accept_index = next(index for index, event in enumerate(child.events)
                        if event["event"] == "directReceiverHandshake" and event["stage"] == "sessionAccept")
    if len(fences) != 1 or fences[0][0] <= handshake_fence:
        raise HarnessError("missing, duplicate or premature receiver control-write fence")
    fence = fences[0][1]
    if (any(not fence[field] for field in
            ("observerEnabled", "producerJoined", "retiredAndDrained", "expectedStagesComplete", "complete")) or
            fence["controlWriteObservationFailed"] or fence["countSaturated"] or
            any(fence[field] != "0" for field in DIRECT_COUNTERS)):
        raise HarnessError("incomplete or lossy receiver control-write fence")
    if any(not accept_index < index < handshake_fence or
           event["connectionOrdinal"] != handshake["connectionOrdinal"] for index, event in writes):
        raise HarnessError("receiver control writes precede acceptance/follow fence or cross ordinals")
    selected = handshake["stages"]["session-accept"]["supported"]
    _verify_control_stop_stages([event for _, event in writes], selected)
    return {"scope": "receiver-control-writes-only", "localEndpoint": "receiver", "handshake": handshake,
            "connectionOrdinal": handshake["connectionOrdinal"], "selected": selected,
            "rawWindowsEvents": [event for _, event in writes] + [fence],
            "limitation": "local writes only; sender admission, bilateral transaction and cleanup unproved"}


def verify_sender_local_intake(child, case):
    """Prove opted-in local intake only, never remote consumption or bilateral success."""
    if (case.get("direction") != "windows-to-android" or not isinstance(child, WindowsChild) or
            getattr(child, "sender_intake_requested", False) is not True):
        raise HarnessError("sender local intake lacks parent-owned explicit opt-in")
    handshake = verify_direct_handshake(child, case)
    configurations = [(index, event) for index, event in enumerate(child.events)
                      if event["event"] == "directSenderLocalIntakeConfiguration"]
    records = [(index, event) for index, event in enumerate(child.events)
               if event["event"] == "directSenderLocalIntake"]
    fences = [(index, event) for index, event in enumerate(child.events)
              if event["event"] == "directSenderLocalIntakeEvidence"]
    setup_start = next(index for index, event in enumerate(child.events) if event["event"] == "directTelemetry")
    accept_index = next(index for index, event in enumerate(child.events)
                        if event["event"] == "directSenderHandshake" and event["stage"] == "sessionAccept" and
                        event["phase"] == "validated")
    write_fence = next(index for index, event in enumerate(child.events)
                       if event["event"] == "directTelemetryEvidence")
    handshake_fence = next(index for index, event in enumerate(child.events)
                           if event["event"] == "directSenderHandshakeEvidence")
    if len(configurations) != 1 or configurations[0][0] >= setup_start:
        raise HarnessError("missing, duplicate or late sender local-intake configuration")
    if len(fences) != 1 or fences[0][0] <= handshake_fence:
        raise HarnessError("missing, duplicate or premature sender local-intake fence")
    fence = fences[0][1]
    if (any(not fence[field] for field in ("observerEnabled", "readerSettlementSucceeded", "producerCompleted",
                                          "retiredAndDrained", "expectedStagesComplete", "complete")) or
            fence["failed"] or fence["countSaturated"] or
            any(fence[field] != "0" for field in DIRECT_COUNTERS)):
        raise HarnessError("unsettled, failed or lossy sender local-intake fence")
    if (fence["connectionOrdinal"] != handshake["connectionOrdinal"] or
            any(not accept_index < index < write_fence or
                event["connectionOrdinal"] != fence["connectionOrdinal"] for index, event in records)):
        raise HarnessError("sender local intake is out of order or bound to another helper/connection")
    selected = handshake["stages"]["session-accept"]["supported"]
    _verify_control_stop_stages([event for _, event in records], selected)
    return {"scope": "sender-local-intake-only", "localEndpoint": "sender", "handshake": handshake,
            "connectionOrdinal": handshake["connectionOrdinal"], "selected": selected,
            "rawWindowsEvents": [configurations[0][1]] + [event for _, event in records] + [fence],
            "limitation": "local intake acceptance only; peer consumption, cleanup and bilateral success unproved"}


def verify_case_evidence(sender_events, receiver_events, case, windows_child=None):
    windows_events = sender_events if case.get("direction") == "windows-to-android" else receiver_events
    if windows_child is not None:
        if windows_events is not windows_child.events:
            raise HarnessError("Windows observations are not the parent-owned child's events")
        if case.get("direction") == "android-to-windows":
            verify_receiver_control_writes(windows_child, case)
        elif getattr(windows_child, "sender_intake_requested", False):
            verify_sender_local_intake(windows_child, case)
            raise HarnessError("direct endpoint evidence verified; full Windows STATUS/final/terminal transaction "
                               "blocked pending separately authorized fresh identities and bilateral validation")
        else:
            verify_direct_handshake(windows_child, case)
        raise HarnessError("direct endpoint evidence verified; full Windows STATUS/final/terminal transaction "
                           "blocked pending sender admitted-control/fence and authorized bilateral validation")
    if any(event.get("event") in DIRECT_EVENTS | RECEIVER_WRITE_EVENTS | SENDER_INTAKE_EVENTS
           for event in windows_events):
        raise HarnessError("direct mapping requires a completed parent-owned Windows child")
    if (case["expectation"] not in ("negotiated-v2", "no-offer", "offer-declined") or
            case["direction"] not in ("windows-to-android", "android-to-windows")):
        raise HarnessError("unapproved telemetry case expectation/direction")
    expected = ([True] * 4 if case["expectation"] == "negotiated-v2" else
                [False] * 4 if case["expectation"] == "no-offer" else [True, False, False, False])
    windows_role = "sender" if case["direction"] == "windows-to-android" else "receiver"
    stages = list(WIRE_STAGES.values())
    supported = {}
    presence = {}
    boundaries = []
    raw_windows = []
    raw_android = []
    sender_final = False
    sender_terminal = False
    for role, events in (("sender", sender_events), ("receiver", receiver_events)):
        windows = role == windows_role
        order = []
        seen = set()
        finals = []
        terminals = []
        receiver_traffic_seen = False
        for index, event in enumerate(events):
            name = event.get("event")
            stage = None
            if windows:
                if name not in WINDOWS_TELEMETRY_FIELDS:
                    continue
                validate_windows_telemetry(event)
                raw_windows.append(event)
                if name == "telemetryHandshake":
                    stage = WIRE_STAGES[event["stage"]]
                    value = event["supported"]
                    presence[stage] = event["fieldPresence"]
                elif name == "telemetryBatch":
                    receiver_traffic_seen = True
                    if case["expectation"] != "negotiated-v2":
                        raise HarnessError("fallback emitted receiver telemetry")
                    if event["final"]:
                        finals.append((index, event["seq"]))
                elif name == "telemetryTerminal":
                    receiver_traffic_seen = True
                    terminals.append((index, event))
            else:
                if name not in ("telemetry-negotiation", "telemetry-status", "terminal-control"):
                    continue
                raw_android.append(event)
                if name == "telemetry-negotiation":
                    stage = event["stage"]
                    value = event["supported"]
                    should_send = (role == "sender") == (stage in ("sender-hello", "session-request"))
                    if event.get("direction") != ("sent" if should_send else "received"):
                        raise HarnessError("Android stage endpoint direction disagreement")
                receiver_traffic = (role == "receiver") == (event.get("direction") == "sent")
                if name in ("telemetry-status", "terminal-control") and not receiver_traffic:
                    raise HarnessError("contradictory Android receiver-traffic observation")
                if name == "telemetry-status":
                    receiver_traffic_seen = True
                    if case["expectation"] != "negotiated-v2":
                        raise HarnessError("fallback emitted receiver telemetry")
                    if event["version"] != 2:
                        raise HarnessError("Android stored-version parsing is not v2 proof")
                    if event["final"]:
                        finals.append((index, event["seq"]))
                elif name == "terminal-control":
                    receiver_traffic_seen = True
                    terminals.append((index, event))
            if stage is not None:
                if stage not in stages or stage in seen or type(value) is not bool:
                    raise HarnessError("duplicate or invalid stage observation")
                seen.add(stage)
                order.append(stages.index(stage))
                if stage in supported and supported[stage] != value:
                    raise HarnessError(f"{stage}: peer telemetry stage disagreement")
                supported[stage] = value
        if order != sorted(order):
            raise HarnessError("telemetry stages out of order at observation boundary")
        if not receiver_traffic_seen:
            continue
        if len(terminals) != 1:
            raise HarnessError("missing or duplicate terminal at observation boundary")
        terminal_index, terminal = terminals[0]
        sender_terminal |= not windows and role == "sender"
        terminal_type = terminal["type"]
        if terminal_type != ("SessionEnd" if windows else "SESSION_END"):
            raise HarnessError("ordinary sender STOP did not produce expected SESSION_END")
        negotiated = case["expectation"] == "negotiated-v2"
        if not negotiated:
            batches = any(event.get("event") == ("telemetryBatch" if windows else "telemetry-status")
                          for event in events)
            if batches or finals or terminal["finalSeq"] is not None or terminal["cleanupSucceeded"] is not None:
                raise HarnessError("fallback emitted receiver telemetry")
            if windows and any(terminal[field] for field in (
                    "finalSeqPresent", "cleanupSucceededPresent", "finalSkipReasonPresent")):
                raise HarnessError("fallback terminal has telemetry fields, even if null")
            if windows and (terminal["finalMatched"] or terminal["complete"]):
                raise HarnessError("Windows reported telemetry completion without negotiation")
            if not windows and terminal["finalSkipReason"] is not None:
                raise HarnessError("fallback terminal has skip metadata")
        else:
            if (len(finals) != 1 or finals[0][0] >= terminal_index or
                    not canonical_sequence(finals[0][1]) or terminal["finalSeq"] != finals[0][1] or
                    terminal["cleanupSucceeded"] is not True):
                raise HarnessError("final STATUS/terminal sequence, order or cleanup mismatch")
            if windows and (not terminal["finalSeqPresent"] or not terminal["cleanupSucceededPresent"] or
                            terminal["finalSkipReasonPresent"] or not terminal["finalMatched"]):
                raise HarnessError("Windows final presence/skip evidence failed happy path")
            if not windows and terminal["finalSkipReason"] is not None:
                raise HarnessError("Android final was skipped")
            if not windows and role == "sender":
                sender_final = True
        boundaries.append({"observer": "windows-forwarder" if windows else f"android-{role}-socket",
                           "finalSeq": terminal["finalSeq"], "cleanupSucceeded": terminal["cleanupSucceeded"],
                           "windowsReportedComplete": terminal["complete"] if windows else None})
    for index, stage in enumerate(stages):
        if stage not in supported or stage not in presence:
            raise HarnessError(f"{stage}: missing actual stage/field-presence evidence; no echo/config inference")
        if supported[stage] != expected[index] or presence[stage] != ("present" if expected[index] else "absent"):
            raise HarnessError(f"{stage}: wrong explicit {case['expectation']} stage/presence vector")
    if not boundaries:
        raise HarnessError("missing receiver terminal wire evidence")
    sequences = {boundary["finalSeq"] for boundary in boundaries}
    if len(sequences) != 1:
        raise HarnessError("peer final sequences disagree")
    return {"expectation": case["expectation"], "stageVector": expected, "boundaries": boundaries,
            "receiverTransactionComplete": case["expectation"] == "negotiated-v2",
            "senderTerminalObservation": "actual Android socket read" if sender_terminal else "unverified",
            "senderFinalObservation": ("not negotiated" if case["expectation"] != "negotiated-v2" else
                                       "actual Android socket read" if sender_final else "unverified"),
            "rawWindowsEvents": raw_windows, "rawAndroidEvents": raw_android,
            "limitation": "no-offer does not test offered-but-declined Windows sender" if
            case["expectation"] == "no-offer" else "forwarding is not destination consumption"}


def command(runtime, java):
    data = json.loads(Path(runtime).read_text(encoding="utf-8"))
    return [str(java), *data["jvmArgs"], "-cp", data["classpath"], data["main"]], data["cwd"]


def manifest(runtime, java):
    runtime = Path(runtime).resolve()
    data = json.loads(runtime.read_text(encoding="utf-8"))
    paths = [runtime, Path(data["robolectricJar"])]
    paths.extend(Path(entry) for entry in data["classpath"].split(os.pathsep))
    test_config = Path(data["classpath"].split(os.pathsep)[0]) / "com" / "android" / "tools" / "test_config.properties"
    for line in test_config.read_text(encoding="utf-8").splitlines():
        if line.startswith(("android_merged_assets=", "android_merged_manifest=", "android_resource_apk=")):
            value = line.split("=", 1)[1].replace("\\\\", "\\")
            paths.append(Path(data["cwd"]) / value)
    java_home = Path(java).resolve().parent.parent
    paths.extend([java_home / "release", java_home / "bin", java_home / "lib"])
    root = Path(__file__).resolve().parent.parent
    paths.extend((root / "app" / "src" / "test" / "java" / "dev" / "redrain" / "cast" / "harness").glob("*.kt"))
    paths.extend(Path(__file__).parent.glob("android-harness*"))
    files = {}
    directories = {}
    missing = []
    for path in paths:
        if not path.exists():
            # AGP lists a javac output directory even for a Kotlin-only test source set.
            if path.name == "classes" and "compileDebugUnitTestJavaWithJavac" in str(path):
                missing.append(str(path.resolve()))
                continue
            raise HarnessError(f"missing Android runtime dependency: {path}")
        candidates = list(path.rglob("*")) if path.is_dir() else [path]
        if path.is_dir():
            directories[str(path.resolve())] = sorted(str(candidate.relative_to(path)) for candidate in candidates if candidate.is_file())
        for candidate in candidates:
            if candidate.is_file():
                with candidate.open("rb") as stream:
                    digest = hashlib.file_digest(stream, "sha256").hexdigest().upper()
                files[str(candidate.resolve())] = {"bytes": candidate.stat().st_size, "sha256": digest}
    identity = {"files": files, "directories": directories, "missing": missing}
    encoded = json.dumps(identity, sort_keys=True, separators=(",", ":")).encode("utf-8")
    argv, cwd = command(runtime, java)
    return {"argv": argv, "cwd": cwd, **identity,
            "sha256": hashlib.sha256(encoded).hexdigest().upper(),
            "storage": "shared mutable outputs/cached dependencies; rehash before and after execution"}


def validate_android_evidence_event(event, common):
    name = event["event"]
    receiver = name.startswith("receiver-")
    observation = name.endswith("-observation")
    schema = "redraincast.android-receiver-control.v1" if receiver else "redraincast.android-sender-intake.v1"
    base = {"schema", "connectionOrdinal"}
    counters = {"droppedCount", "invalidObservationCount", "rejectedAfterRetireCount"}
    if observation:
        fields = base | {"endpoint", "localAtNs", "direction", "phase", "provenance",
                         "controlType", "validation", "issue", "status", "terminal"}
        if receiver:
            fields |= {"stage", "capability"}
    else:
        fields = base | counters | {"scope", "producerFence", "observerEnabled", "failed",
                                    "retiredAndDrained", "countSaturated", "expectedStagesComplete", "complete"}
        fields |= ({"producerSealed", "producerJoined"} if receiver else
                   {"selectionBoundary", "selectionValidated", "selected", "helperBound",
                    "readerSettlementSucceeded", "producerCompleted"})
    if set(event) != common | fields or event.get("mode") != "modeled" or event["schema"] != schema:
        raise HarnessError("invalid Android evidence fields or schema")
    ordinal = event["connectionOrdinal"]
    if ordinal is not None and not canonical_sequence(ordinal):
        raise HarnessError("invalid Android evidence ordinal")
    if not observation:
        booleans = fields - base - counters - {"scope", "producerFence", "selectionBoundary", "selected"}
        if any(type(event[field]) is not bool for field in booleans) or any(
                not _direct_decimal(event[field]) for field in counters):
            raise HarnessError("invalid Android evidence fence types")
        if receiver:
            expected = ("receiverHandshakeAndControlWrites", "receiverAllRegisteredControlProducersJoined")
        else:
            expected = ("senderLocalTelemetryAdmission", "senderReaderAndOuterRunSettlement")
            if event["selectionBoundary"] != "acceptedSessionTelemetryAndSenderAcceptedState" or (
                    event["selected"] is not None and type(event["selected"]) is not bool):
                raise HarnessError("invalid Android sender evidence selection")
        if (event["scope"], event["producerFence"]) != expected:
            raise HarnessError("invalid Android evidence fence")
        return
    if ordinal is None or not _direct_decimal(event["localAtNs"]):
        raise HarnessError("invalid Android observation identity")
    if receiver:
        if event["endpoint"] != "receiver" or event["stage"] not in (
                "helloOffer", "helloAck", "sessionRequest", "sessionAccept", "setupReject", "status", "terminal"):
            raise HarnessError("invalid Android receiver observation")
        inbound = event["stage"] in ("helloOffer", "sessionRequest")
        phase = event["phase"]
        if inbound:
            valid_boundary = (event["direction"] == "senderToReceiver" and
                              phase in ("readCompleted", "validated", "accepted") and
                              event["provenance"] == ("uninspectedWire" if phase == "readCompleted"
                                                       else "receivedValidated"))
        else:
            valid_boundary = (event["direction"], phase, event["provenance"]) == (
                "receiverToSender", "writeCompleted", "localGeneratedValidated")
        if not valid_boundary or event["issue"] != "none" or event["validation"] != (
                "uninspected" if phase == "readCompleted" else "valid"):
            raise HarnessError("invalid Android receiver observation boundary")
        expected_type = {"helloOffer": "hello", "helloAck": "hello", "sessionRequest": "sessionRequest",
                         "sessionAccept": "sessionAccept", "setupReject": "reject", "status": "status"}
        if event["stage"] in expected_type and event["controlType"] != expected_type[event["stage"]]:
            raise HarnessError("invalid Android receiver control type")
        if event["stage"] == "terminal" and event["controlType"] not in ("stop", "sessionEnd", "error"):
            raise HarnessError("invalid Android receiver terminal")
        has_capability = event["stage"] in ("helloOffer", "helloAck", "sessionRequest", "sessionAccept") \
            and phase != "readCompleted"
        if (event["capability"] is not None) != has_capability:
            raise HarnessError("invalid Android receiver capability boundary")
        if event["capability"] is not None:
            _direct_capability(event["capability"], event["stage"], False)
    elif (event["endpoint"], event["direction"], event["phase"], event["provenance"],
          event["validation"], event["issue"]) != (
              "sender", "receiverToSender", "locallyAdmitted", "receivedValidated", "valid", "none"):
        raise HarnessError("invalid Android sender observation")
    if event["controlType"] == "status":
        status = event["status"]
        _object_fields(status, RECEIVER_STATUS_FIELDS, "Android telemetry STATUS")
        names = ("sequence", "atNs", "dropped", "coalesced", "omitted", "unsent")
        if any(not _direct_decimal(status[field]) for field in names) or not canonical_sequence(status["sequence"]):
            raise HarnessError("invalid Android telemetry STATUS counters")
        converted = dict(status)
        converted.update({field: int(status[field]) for field in names})
        _validate_control_payload({"stage": "status", "controlType": "status",
                                   "status": converted, "terminal": event["terminal"]})
    elif event["controlType"] in ("stop", "sessionEnd", "error"):
        _validate_control_payload({"stage": "terminal", "controlType": event["controlType"],
                                   "status": event["status"], "terminal": event["terminal"]})
    elif event["status"] is not None or event["terminal"] is not None:
        raise HarnessError("unexpected Android observation payload")


def verify_android_evidence(events, role):
    name = "receiver-control-evidence" if role == "receiver" else "sender-intake-evidence"
    fences = [event for event in events if event["event"] == name]
    if len(fences) != 1:
        raise HarnessError("Android evidence did not reach a complete producer settlement")
    fence = fences[0]
    required = {"observerEnabled", "retiredAndDrained", "expectedStagesComplete", "complete"} | (
        {"producerSealed", "producerJoined"} if role == "receiver" else
        {"selectionValidated", "readerSettlementSucceeded", "producerCompleted"})
    if any(fence[field] is not True for field in required) or fence["failed"] or fence["countSaturated"] or any(
            fence[field] != "0" for field in
            ("droppedCount", "invalidObservationCount", "rejectedAfterRetireCount")):
        raise HarnessError("Android evidence did not reach a complete producer settlement")
    observations = [event for event in events if event["event"] == (
        "receiver-control-observation" if role == "receiver" else "sender-intake-observation")]
    if any(event["connectionOrdinal"] != fence["connectionOrdinal"] for event in observations):
        raise HarnessError("Android evidence ordinal mismatch")
    if role == "sender" and fence["selected"] is False:
        if observations or fence["helperBound"]:
            raise HarnessError("unselected Android intake has observations")
        return
    if role == "sender" and (fence["selected"] is not True or fence["helperBound"] is not True):
        raise HarnessError("Android sender intake was not bound")
    if not observations or observations[-1]["controlType"] != "sessionEnd":
        raise HarnessError("Android evidence lacks terminal observation")
    statuses = [event["status"] for event in observations if event["controlType"] == "status"]
    if statuses and ([status["sequence"] for status in statuses] !=
                     [str(index) for index in range(1, len(statuses) + 1)] or
                     [status["final"] for status in statuses] != [False] * (len(statuses) - 1) + [True]):
        raise HarnessError("Android evidence STATUS ordering mismatch")


class Child:
    terminal_name = "terminal"
    max_line = MAX_LINE
    output_line_limit = MAX_LINE
    max_commands = MAX_COMMANDS

    def __init__(self, argv, cwd, run, scenario="baseline"):
        self.run = run
        self.scenario = scenario
        self.events = []
        self.terminals = []
        self.incoming = queue.Queue(maxsize=256)
        self.failure = None
        self.commands = 0
        self.input_bytes = 0
        self.identifiers = set()
        self.stderr_tail = bytearray()
        self._stdout_eof = False
        self._stderr_eof = False
        self._completed_process = None
        self.deadline = time.monotonic() + CHILD_WALL_SECONDS
        self.process = subprocess.Popen(
            argv, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE
        )
        self.readers = [
            threading.Thread(target=self._read_events, daemon=True),
            threading.Thread(target=self._read_errors, daemon=True),
        ]
        for reader in self.readers:
            reader.start()

    def _fail(self, message):
        if self.failure is None:
            self.failure = message
        try:
            self.incoming.put_nowait(None)
        except queue.Full:
            pass

    def _read_events(self):
        total = 0
        count = 0
        try:
            while True:
                line = self.process.stdout.readline(self.output_line_limit + 1)
                if not line:
                    self._stdout_eof = True
                    self.incoming.put_nowait(None)
                    return
                total += len(line)
                count += 1
                if len(line) > self.output_line_limit or not line.endswith(b"\n") or total > MAX_BYTES or count > MAX_EVENTS + 1:
                    raise HarnessError("child stdout overflow/truncation")
                event = json.loads(line.decode("utf-8", errors="strict"), object_pairs_hook=_unique_json)
                self.validate_correlated_event(event)
                self.incoming.put_nowait(event)
        except queue.Full:
            self._fail("EVENT_QUEUE_OVERFLOW")
        except (ValueError, UnicodeError, OSError, HarnessError) as error:
            self._fail(str(error))

    def _read_errors(self):
        total = 0
        try:
            while True:
                chunk = self.process.stderr.read(4096)
                if not chunk:
                    self._stderr_eof = True
                    return
                total += len(chunk)
                self.stderr_tail.extend(chunk)
                if len(self.stderr_tail) > 8192:
                    del self.stderr_tail[:-8192]
                if total > MAX_BYTES:
                    self._fail("child stderr overflow")
                    return
        except OSError as error:
            self._fail(str(error))

    def send(self, name, identifier, **fields):
        data = self.command_data(name, identifier, fields)
        encoded = (json.dumps(data, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8")
        self.commands += 1
        self.input_bytes += len(encoded)
        if len(encoded) > self.max_line + 1 or self.commands > self.max_commands or self.input_bytes > MAX_BYTES:
            raise HarnessError("parent command overflow")
        if identifier in self.identifiers:
            raise HarnessError("duplicate command id")
        self.identifiers.add(identifier)
        try:
            self.process.stdin.write(encoded)
            self.process.stdin.flush()
        except (OSError, BrokenPipeError) as error:
            raise HarnessError("child command pipe closed") from error

    def until(self, predicate, timeout=30):
        deadline = min(self.deadline, time.monotonic() + timeout)
        if self.failure:
            raise HarnessError(self.failure)
        for event in self.events:
            if predicate(event):
                return event
        while True:
            if self.failure:
                raise HarnessError(self.failure)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise HarnessError("child event deadline")
            try:
                event = self.incoming.get(timeout=remaining)
            except queue.Empty as error:
                raise HarnessError("child event deadline") from error
            if self.failure:
                raise HarnessError(self.failure)
            if event is None:
                raise HarnessError("child exited before expected event/terminal")
            self.events.append(event)
            if event["event"] == self.terminal_name:
                self.terminals.append(event)
                if not self.terminal_success(event):
                    raise HarnessError("child terminal failure: " + str(event.get("code", event.get("error"))))
            if predicate(event):
                return event

    def finish(self):
        self.send("finish", "finish")
        self.collect_terminal()

    def collect_terminal(self):
        self._completed_process = None
        self.until(lambda event: event["event"] == self.terminal_name, timeout=20)
        remaining = self.deadline - time.monotonic()
        if remaining <= 0:
            raise HarnessError("child wall deadline")
        try:
            exit_code = self.process.wait(timeout=min(10, remaining))
        except subprocess.TimeoutExpired as error:
            raise HarnessError("child exit timeout") from error
        for reader in self.readers:
            reader.join(timeout=2)
        if self.failure:
            raise HarnessError(self.failure)
        if any(reader.is_alive() for reader in self.readers) or not self._stdout_eof or not self._stderr_eof:
            raise HarnessError("child output readers did not finish")
        while True:
            try:
                event = self.incoming.get_nowait()
            except queue.Empty:
                break
            if event is not None:
                self.events.append(event)
                if event["event"] == self.terminal_name:
                    self.terminals.append(event)
        self.verify_terminal(exit_code, self.terminals)
        if not self.events or self.events[-1] is not self.terminals[0]:
            raise HarnessError("child emitted events after its terminal result")
        self._completed_process = self.process

    def command_data(self, name, identifier, fields):
        return {"run": self.run, "scenario": self.scenario, "id": identifier, "command": name, **fields}

    def validate_correlated_event(self, event):
        if not isinstance(event, dict) or event.get("run") != self.run or event.get("scenario") != self.scenario:
            raise HarnessError("child correlation mismatch")
        if event.get("id") not in self.identifiers or not isinstance(event.get("event"), str):
            raise HarnessError("invalid event shape")
        self.validate_event(event)

    @staticmethod
    def terminal_success(event):
        return event.get("ok") is True

    @staticmethod
    def validate_event(event):
        common = {"run", "scenario", "id", "event", "mode"}
        if event.get("event") in {"receiver-control-observation", "receiver-control-evidence",
                                  "sender-intake-observation", "sender-intake-evidence"}:
            validate_android_evidence_event(event, common)
            return
        shapes = {
            "ready": {"host", "port", "protocol"}, "started": {"protocol"}, "accepted": set(),
            "streaming": set(), "proof": {"kind", "track", "generation", "ptsUs"},
            "stop-requested": set(), "stop-sent": set(), "sender-finished": set(),
            "session-end-sent": set(), "session-end-observed": set(),
            "telemetry-negotiation": {"stage", "direction", "supported"},
            "telemetry-status": {"direction", "seq", "final", "version"},
            "terminal-control": {"direction", "type", "finalSeq", "cleanupSucceeded", "finalSkipReason"},
            "terminal": {"ok", "code", "recovery"},
        }
        extra = shapes.get(event.get("event"))
        if extra is None or set(event) != common | extra or event.get("mode") != "modeled":
            raise HarnessError("unsupported event fields/control material")
        if event["event"] == "ready" and (
                event["host"] != "127.0.0.1" or type(event["port"]) is not int or
                not 0 < event["port"] <= 65535 or type(event["protocol"]) is not int or event["protocol"] != 4):
            raise HarnessError("receiver did not prove local bound port")
        if event["event"] == "started" and (type(event["protocol"]) is not int or event["protocol"] != 4):
            raise HarnessError("Android sender is not modeled V4")
        if event["event"].startswith("telemetry-") or event["event"] == "terminal-control":
            if event["direction"] not in ("sent", "received"):
                raise HarnessError("invalid telemetry evidence direction")
        if event["event"] == "telemetry-negotiation" and (
                event["stage"] not in ("sender-hello", "receiver-hello", "session-request", "session-accept") or
                type(event["supported"]) is not bool):
            raise HarnessError("invalid telemetry negotiation evidence")
        if event["event"] == "telemetry-status" and (
                type(event["final"]) is not bool or type(event["version"]) is not int or event["version"] != 2 or
                not canonical_sequence(event["seq"])):
            raise HarnessError("invalid telemetry STATUS evidence")
        if event["event"] == "terminal-control" and (
                event["type"] not in ("SESSION_END", "STOP", "ERROR") or
                event["finalSeq"] is not None and not canonical_sequence(event["finalSeq"]) or
                event["cleanupSucceeded"] is not None and type(event["cleanupSucceeded"]) is not bool or
                event["finalSkipReason"] not in (None, "UNAVAILABLE", "PREPARATION_TIMEOUT",
                                               "PREPARATION_FAILED", "WRITE_SKIPPED")):
            raise HarnessError("invalid receiver terminal evidence")
        if event["event"] == "proof":
            if (event["kind"] not in {"source-queued", "video-rendered", "audio-submitted",
                                     "stream-recovery-key", "stream-recovery-complete"}
                    or type(event["track"]) is not int or event["track"] not in (1, 2)
                    or type(event["generation"]) is not int or event["generation"] < 1
                    or not isinstance(event["ptsUs"], str) or not event["ptsUs"].isascii()
                    or not event["ptsUs"].isdigit() or len(event["ptsUs"]) > 19
                    or int(event["ptsUs"]) > 9_223_372_036_854_775_807):
                raise HarnessError("invalid source proof")
        if event["event"] == "terminal" and (
                type(event["ok"]) is not bool or not isinstance(event["code"], str)
                or len(event["code"]) > 80 or event["recovery"] != "untested"):
            raise HarnessError("invalid terminal shape")

    @staticmethod
    def verify_terminal(exit_code, terminals):
        if exit_code != 0:
            raise HarnessError(f"child nonzero exit: {exit_code}")
        if len(terminals) != 1 or terminals[0].get("ok") is not True:
            raise HarnessError("missing, duplicate, or failed terminal result")

    def close(self):
        # This parent touches only the exact Popen instances it created, never process names.
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=5)
        for stream in (self.process.stdin, self.process.stdout, self.process.stderr):
            stream.close()
        for reader in self.readers:
            reader.join(timeout=2)


class WindowsChild(Child):
    """Adapter for the definitive dual-track contract; never the superseded CLI."""
    terminal_name = "result"
    max_line = 4096
    output_line_limit = 4097
    max_commands = 1024

    def __init__(self, argv, cwd, run, scenario="dual-track"):
        self.role = argv[2] if len(argv) > 2 and argv[2] in ("sender", "receiver") else None
        self.sender_intake_requested = (self.role == "sender" and len(argv) == 7 and
                                        argv[-1] == "--observe-intake")
        super().__init__(argv, cwd, run, scenario)

    def command_data(self, name, identifier, fields):
        return {"id": identifier, "command": name, **fields}

    def validate_correlated_event(self, event):
        if not isinstance(event, dict) or event.get("runId") != self.run or event.get("scenario") != self.scenario:
            raise HarnessError("Windows child correlation mismatch")
        if "id" in event and event["id"] not in self.identifiers:
            raise HarnessError("Windows command correlation mismatch")
        allowed = {"ready", "sessionAccepted", "open", "source", "config", "packet", "injectedFailure",
                   "recoveryHeld", "recoveryComplete", "recoveryKeyDecoded", "state", "sourceDisposed",
                   "playbackDisposed", "sessionEndSent", "sessionRetired", "result", "armed", "ack",
                   "telemetry-negotiation", "telemetry-status", "terminal-control"} | set(
                       WINDOWS_TELEMETRY_FIELDS) | DIRECT_EVENTS | RECEIVER_WRITE_EVENTS | SENDER_INTAKE_EVENTS
        if not isinstance(event.get("event"), str) or event["event"] not in allowed:
            raise HarnessError("unknown Windows event")
        if event["event"] in SENDER_INTAKE_EVENTS:
            validate_sender_local_intake(event)
            if (getattr(self, "role", None) != "sender" or
                    getattr(self, "sender_intake_requested", False) is not True):
                raise HarnessError("sender local intake belongs to another role or lacks explicit parent opt-in")
            return
        if event["event"] in RECEIVER_WRITE_EVENTS:
            validate_receiver_control_write(event)
            if getattr(self, "role", None) != "receiver":
                raise HarnessError("receiver control observer belongs to another parent-owned role")
            return
        if event["event"] in DIRECT_EVENTS:
            validate_windows_direct(event)
            expected_role = "receiver" if event["event"].startswith("directReceiver") else "sender"
            if getattr(self, "role", None) != expected_role:
                raise HarnessError("direct observer belongs to another parent-owned role")
            return
        if event["event"] in WINDOWS_TELEMETRY_FIELDS:
            validate_windows_telemetry(event)
            return
        if event["event"] == "ready":
            role = event.get("role")
            if event.get("modeled") is not True or type(event.get("protocol")) is not int or event["protocol"] != 4:
                raise HarnessError("Windows readiness is not modeled V4")
            if role == "receiver":
                if (event.get("bindAddress") != "127.0.0.1" or type(event.get("port")) is not int or
                        not 0 < event["port"] <= 65535):
                    raise HarnessError("Windows receiver did not prove local bound port")
            elif role != "sender" or event.get("connectAddress") != "127.0.0.1":
                raise HarnessError("Windows sender did not prove local target")
        if event["event"] in ("telemetry-negotiation", "telemetry-status", "terminal-control"):
            metadata = {key: value for key, value in event.items() if key not in ("runId", "scenario", "id")}
            Child.validate_event({"run": self.run, "scenario": self.scenario, "id": "wire",
                                  "mode": "modeled", **metadata})
            return
        fields = {"event", "runId", "scenario", "id", "role", "modeled", "bindAddress", "connectAddress",
                  "port", "protocol", "videoCodec", "audioCodec", "tracks", "track", "ptsUs", "payloadLength",
                  "payloadSha256", "session", "generation", "flags", "state", "message", "command", "status",
                  "completeness", "cleanup", "error", "runtimeVersion", "runtimeArchitecture",
                  "runtimeDirectory", "hostFxrPath", "processArchitecture", "hostfxrPath",
                  "telemetryWorkerEnabled"}
        if set(event) - fields:
            raise HarnessError("forbidden Windows control material")
        if "telemetryWorkerEnabled" in event and type(event["telemetryWorkerEnabled"]) is not bool:
            raise HarnessError("invalid Windows sender worker configuration")
        if "ptsUs" in event:
            value = event["ptsUs"]
            if (not isinstance(value, str) or not value.isascii() or len(value) > 20
                    or (value != "-1" and (not value.isdigit() or str(int(value)) != value))
                    or not -1 <= int(value) <= 9_223_372_036_854_775_807):
                raise HarnessError("invalid Windows source PTS")
            if value == "-1" and event["event"] != "config":
                raise HarnessError("non-config Windows PTS cannot be negative")

    @staticmethod
    def terminal_success(event):
        return (event.get("status") == "pass" and event.get("cleanup") == "complete" and
                event.get("completeness") in ("complete", "partial") and event.get("error") is None)

    @staticmethod
    def verify_terminal(exit_code, terminals):
        if exit_code != 0 or len(terminals) != 1 or not WindowsChild.terminal_success(terminals[0]):
            raise HarnessError("Windows missing/failed result or nonzero exit")


WINDOWS_ARTIFACTS = {
    "RedrainCast.V3Harness.dll": "CC698DAF22025B61CE85CE59AACD07C6FE7E69FB52706D555AD913268389FFB4",
    "RedrainCast.Protocol.dll": "9F497A9199CC67C592CF68DE2DED7C89D6E2F688FBCCA573C073E838223B5C32",
    "RedrainCast.Receive.Core.dll": "9673D14B2E0096D9F1960084A40ED22B936AD7C8432486E44E70439978590392",
    "RedrainCast.Send.Core.dll": "4F7D873B30AB3936EA1C9123B5DCF13FE944A0B6AB4EFBAB0E82889D7652B611",
    "RedrainCast.V3Harness.deps.json": "2F7E64EEC4218F072F5E429663FEEE540111B98BBD1A3294784EBC1D44332465",
    "RedrainCast.V3Harness.runtimeconfig.json": "256DDA2706E1151BB95987B6B5BE610BF68D64E058285B19E7E958222FC90414",
}


def verify_windows(directory):
    if {entry.name for entry in directory.iterdir()} != set(WINDOWS_ARTIFACTS):
        raise HarnessError("unexpected or missing Windows bundle file")
    for name, expected in WINDOWS_ARTIFACTS.items():
        with (directory / name).open("rb") as artifact:
            actual = hashlib.file_digest(artifact, "sha256").hexdigest().upper()
        if actual != expected:
            raise HarnessError(f"Windows artifact changed: {name}; request fresh owner handoff")


def verify_android(manifest_path, argv, cwd, expected_manifest_sha=None):
    content = Path(manifest_path).read_bytes()
    if expected_manifest_sha is not None and hashlib.sha256(content).hexdigest().upper() != expected_manifest_sha.upper():
        raise HarnessError("Android manifest file identity changed")
    data = json.loads(content.decode("utf-8"))
    if data["argv"] != argv or data["cwd"] != cwd:
        raise HarnessError("Android runtime argv/cwd drift")
    for name in data["missing"]:
        if Path(name).exists():
            raise HarnessError(f"Android classpath root appeared: {name}")
    for name, expected in data["directories"].items():
        root = Path(name)
        if not root.is_dir():
            raise HarnessError(f"Android dependency directory missing: {name}")
        actual = sorted(str(path.relative_to(root)) for path in root.rglob("*") if path.is_file())
        if actual != expected:
            raise HarnessError(f"Android dependency directory contents changed: {name}")
    for name, expected in data["files"].items():
        path = Path(name)
        if not path.is_file() or path.stat().st_size != expected["bytes"]:
            raise HarnessError(f"Android dependency missing/size drift: {name}")
        with path.open("rb") as stream:
            actual = hashlib.file_digest(stream, "sha256").hexdigest().upper()
        if actual != expected["sha256"]:
            raise HarnessError(f"Android dependency changed: {name}")
    identity = {key: data[key] for key in ("files", "directories", "missing")}
    encoded = json.dumps(identity, sort_keys=True, separators=(",", ":")).encode("utf-8")
    if hashlib.sha256(encoded).hexdigest().upper() != data["sha256"]:
        raise HarnessError("Android dependency manifest integrity mismatch")


def verify_dotnet(dotnet):
    resolved = shutil.which(dotnet)
    if resolved is None:
        raise HarnessError("agreed native dotnet host missing")
    with Path(resolved).open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest().upper()
    if digest != "8725E70A4968DEE1971FA08C75705814F9AE60929AABA65C75690251BAFF6361":
        raise HarnessError("agreed native dotnet host identity changed")
    runtime = subprocess.run([resolved, "--list-runtimes"], capture_output=True, timeout=5, check=True)
    lines = runtime.stdout.decode("utf-8", errors="strict").splitlines()
    if not any(line.startswith("Microsoft.NETCore.App 10.0.15 ") for line in lines):
        raise HarnessError("agreed dotnet 10.0.15 shared runtime missing")
    return resolved


INVENTORY_SCHEMA = "redraincast.inventory.v2"
HANDOFF_SCHEMA = "redraincast.telemetry-handoff.v2"
INVENTORY_SPEC_FIELDS = {"schema", "kind", "root", "scope", "exclusions", "reparsePolicy"}


def _object_fields(value, fields, context):
    if not isinstance(value, dict) or set(value) != set(fields):
        raise HarnessError(f"{context}: invalid fields")


def _ordinal(value):
    return value.encode("utf-16-be")


def _sha256(value, context):
    if (not isinstance(value, str) or len(value) != 64 or
            any(character not in "0123456789ABCDEF" for character in value)):
        raise HarnessError(f"{context}: invalid SHA-256")
    return value


def _unique_json(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise HarnessError(f"duplicate JSON field: {key}")
        result[key] = value
    return result


def read_identity_reference(reference):
    _object_fields(reference, {"path", "size", "sha256"}, "identity reference")
    if (not isinstance(reference["path"], str) or not Path(reference["path"]).is_absolute() or
            type(reference["size"]) is not int or reference["size"] < 0):
        raise HarnessError("identity reference: invalid absolute path/byte length")
    expected = _sha256(reference["sha256"], reference["path"])
    path = Path(reference["path"])
    _reject_reparse(path)
    if not path.is_file():
        raise HarnessError(f"{path}: manifest missing")
    content = path.read_bytes()
    if len(content) != reference["size"]:
        raise HarnessError(f"{path}: manifest byte length changed")
    if hashlib.sha256(content).hexdigest().upper() != expected:
        raise HarnessError(f"{path}: manifest SHA-256 changed")
    try:
        return json.loads(content.decode("utf-8", errors="strict"), object_pairs_hook=_unique_json)
    except (ValueError, UnicodeError) as error:
        raise HarnessError(f"{path}: invalid UTF-8 JSON") from error


def _relative_name(value, context, allow_root=False):
    if not isinstance(value, str) or not value:
        raise HarnessError(f"{context}: invalid relative Windows path")
    path = PureWindowsPath(value)
    if (path.is_absolute() or path.drive or path.root or str(path) != value or
            (value == "." and not allow_root) or
            any(part == ".." or any(character in part for character in ':<>"|?*\0') or
                part.endswith((" ", "."))
                for part in path.parts)):
        raise HarnessError(f"{context}: invalid relative Windows path {value!r}")
    return value


def _names(values, context, allow_root=False):
    if not isinstance(values, list):
        raise HarnessError(f"{context}: expected path array")
    result = [_relative_name(value, context, allow_root) for value in values]
    if len({value.casefold() for value in result}) != len(result):
        raise HarnessError(f"{context}: duplicate/case-colliding path")
    if result != sorted(result, key=_ordinal):
        raise HarnessError(f"{context}: paths must be ordinal sorted")
    return result


def _reject_reparse(path):
    for candidate in (path, *path.parents):
        try:
            information = candidate.lstat()
        except FileNotFoundError:
            continue
        if (stat.S_ISLNK(information.st_mode) or
                getattr(information, "st_file_attributes", 0) &
                getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0)):
            raise HarnessError(f"{candidate}: reparse/link paths are not permitted")


def inventory_v2(spec):
    """Enumerate the declared scope, not the entire repository or build graph."""
    _object_fields(spec, INVENTORY_SPEC_FIELDS, "inventory spec")
    if spec["schema"] != INVENTORY_SCHEMA or spec["kind"] not in ("source", "bundle", "runtime"):
        raise HarnessError("unsupported inventory schema/kind")
    if spec["reparsePolicy"] != "reject":
        raise HarnessError("unsupported inventory reparse policy")
    if not isinstance(spec["root"], str) or not Path(spec["root"]).is_absolute():
        raise HarnessError("inventory root must be absolute")
    root = Path(spec["root"])
    _reject_reparse(root)
    if not root.is_dir():
        raise HarnessError(f"{root}: inventory root missing")
    if root != root.resolve():
        raise HarnessError(f"{root}: inventory root is not canonical")
    scope = spec["scope"]
    _object_fields(scope, {"trees", "files", "childSetRoots"}, "inventory scope")
    trees = _names(scope["trees"], "scope trees", True)
    explicit = _names(scope["files"], "scope files")
    memberships = _names(scope["childSetRoots"], "scope child sets", True)
    if not (trees or explicit or memberships):
        raise HarnessError("inventory scope is empty")
    _object_fields(spec["exclusions"], {"directoryNames"}, "inventory exclusions")
    excluded = _names(spec["exclusions"]["directoryNames"], "excluded directory names")
    if any(len(PureWindowsPath(name).parts) != 1 for name in excluded):
        raise HarnessError("exclusions must be directory basenames")
    excluded = {name.casefold() for name in excluded}
    files = {}
    directories = set()
    identities = {}

    def named(path):
        return str(PureWindowsPath(*path.relative_to(root).parts))

    def remember(path):
        name = named(path)
        previous = identities.setdefault(name.casefold(), name)
        if previous != name:
            raise HarnessError(f"{root}: case-colliding paths {previous!r}, {name!r}")
        return name

    def file_entry(path):
        _reject_reparse(path)
        if not path.is_file():
            raise HarnessError(f"{path}: scoped file missing or wrong type")
        name = remember(path)
        with path.open("rb") as stream:
            before = os.fstat(stream.fileno())
            digest = hashlib.file_digest(stream, "sha256").hexdigest().upper()
            after = os.fstat(stream.fileno())
        _reject_reparse(path)
        current = path.stat()
        # Windows stat/fstat expose different ctime semantics; use last-write time and file ID.
        signatures = {(entry.st_size, entry.st_mtime_ns, entry.st_ino)
                      for entry in (before, after, current)}
        if len(signatures) != 1:
            raise HarnessError(f"{path}: file changed while hashing (size,mtime,id): {sorted(signatures)}")
        files[name] = {"path": name, "size": current.st_size, "sha256": digest}

    def visit(path):
        _reject_reparse(path)
        if not path.is_dir():
            raise HarnessError(f"{path}: scoped directory missing or wrong type")
        if path != root:
            directories.add(remember(path))
        for child in sorted(path.iterdir(), key=lambda entry: _ordinal(entry.name)):
            if child.name.casefold() in excluded and child.is_dir():
                continue
            _reject_reparse(child)
            if child.is_dir():
                visit(child)
            elif child.is_file():
                file_entry(child)
            else:
                raise HarnessError(f"{child}: unsupported scoped entry type")

    def scoped(name):
        if any(part.casefold() in excluded for part in PureWindowsPath(name).parts):
            raise HarnessError(f"{root}: explicit scope enters excluded directory {name}")
        return root.joinpath(*PureWindowsPath(name).parts)

    for name in trees:
        visit(scoped(name))
    for name in explicit:
        file_entry(scoped(name))
    child_sets = []
    for name in memberships:
        directory = scoped(name)
        _reject_reparse(directory)
        if not directory.is_dir():
            raise HarnessError(f"{directory}: child-set directory missing")
        entries = []
        seen = set()
        for child in sorted(directory.iterdir(), key=lambda entry: _ordinal(entry.name)):
            _reject_reparse(child)
            _relative_name(child.name, "child-set entry")
            if child.name.casefold() in seen:
                raise HarnessError(f"{directory}: case-colliding child-set entries")
            seen.add(child.name.casefold())
            if not child.is_file() and not child.is_dir():
                raise HarnessError(f"{child}: unsupported child-set entry type")
            entries.append({"name": child.name, "type": "directory" if child.is_dir() else "file"})
        child_sets.append({"path": name, "entries": entries})
    return {**spec, "directories": sorted(directories, key=_ordinal),
            "files": [files[name] for name in sorted(files, key=_ordinal)], "childSets": child_sets}


def verify_inventory_v2(reference, expected_kind=None):
    data = read_identity_reference(reference)
    _object_fields(data, INVENTORY_SPEC_FIELDS | {"directories", "files", "childSets"}, "inventory")
    if expected_kind is not None and data["kind"] != expected_kind:
        raise HarnessError(f"{reference['path']}: inventory kind mismatch")
    actual = inventory_v2({key: data[key] for key in INVENTORY_SPEC_FIELDS})
    _names(data["directories"], "inventoried directories")
    if not isinstance(data["files"], list) or not isinstance(data["childSets"], list):
        raise HarnessError("inventory files/childSets must be arrays")
    for entry in data["files"]:
        _object_fields(entry, {"path", "size", "sha256"}, "inventory file")
        if type(entry["size"]) is not int or entry["size"] < 0:
            raise HarnessError(f"{entry['path']}: invalid file size")
        _sha256(entry["sha256"], entry["path"])
    _names([entry["path"] for entry in data["files"]], "inventoried files")
    for group in data["childSets"]:
        _object_fields(group, {"path", "entries"}, "inventory child set")
        if not isinstance(group["entries"], list):
            raise HarnessError("child-set entries must be an array")
        for entry in group["entries"]:
            _object_fields(entry, {"name", "type"}, "child-set entry")
            _relative_name(entry["name"], "child-set entry")
            if len(PureWindowsPath(entry["name"]).parts) != 1 or entry["type"] not in ("file", "directory"):
                raise HarnessError("invalid child-set entry")
        _names([entry["name"] for entry in group["entries"]], "child-set entries")
    _names([group["path"] for group in data["childSets"]], "inventoried child sets", True)
    differences = []
    for category, key in (("directory", "directories"), ("file", "files"), ("child-set", "childSets")):
        expected = ({name: name for name in data[key]} if key == "directories" else
                    {entry["path"]: entry for entry in data[key]})
        observed = ({name: name for name in actual[key]} if key == "directories" else
                    {entry["path"]: entry for entry in actual[key]})
        for name in sorted(expected.keys() | observed.keys(), key=_ordinal):
            if name not in observed:
                differences.append(f"{category} missing: {name}")
            elif name not in expected:
                differences.append(f"{category} added: {name}")
            elif expected[name] != observed[name]:
                if key == "files":
                    for field in ("size", "sha256"):
                        if expected[name][field] != observed[name][field]:
                            differences.append(f"file {field} changed: {name}")
                elif key == "childSets":
                    before = {entry["name"]: entry["type"] for entry in expected[name]["entries"]}
                    after = {entry["name"]: entry["type"] for entry in observed[name]["entries"]}
                    for child in sorted(before.keys() | after.keys(), key=_ordinal):
                        if before.get(child) != after.get(child):
                            differences.append(f"child-set membership changed: {name}\\{child}")
    if differences:
        raise HarnessError(f"{data['root']}: inventory drift\n" + "\n".join(differences))
    return data, Path(data["root"]), {entry["path"]: entry for entry in data["files"]}


def _inventory_group(references, kind):
    if not isinstance(references, list) or not references:
        raise HarnessError(f"{kind}: inventory references must be a nonempty array")
    documents = []
    files = set()
    for reference in references:
        data, root, entries = verify_inventory_v2(reference, kind)
        documents.append((data, root))
        for name in entries:
            path = root.joinpath(*PureWindowsPath(name).parts)
            if path in files:
                raise HarnessError(f"{path}: overlapping {kind} inventory files")
            files.add(path)
    return documents, files


def verify_runtime_v2(config, dotnet):
    _object_fields(config, {"inventories", "expected", "evidence"}, "runtime contract")
    if config["evidence"] != "loaded-module":
        raise HarnessError("runtime contract requires actual loaded-module evidence; no trace fallback")
    expected = config["expected"]
    _object_fields(expected, {"runtimeVersion", "processArchitecture", "runtimeDirectory", "hostfxrPath"},
                   "expected runtime")
    if any(not isinstance(value, str) or not value for value in expected.values()):
        raise HarnessError("expected runtime fields must be nonempty strings")
    if expected["processArchitecture"].casefold() != "arm64":
        raise HarnessError("Windows harness requires the agreed native ARM64 runtime")
    if (len(expected["runtimeVersion"].split(".")) != 3 or
            any(not part.isascii() or not part.isdigit() for part in expected["runtimeVersion"].split("."))):
        raise HarnessError("expected runtimeVersion must be an explicit three-part version")
    for name in ("runtimeDirectory", "hostfxrPath"):
        if not Path(expected[name]).is_absolute():
            raise HarnessError(f"{name}: expected absolute runtime path")
    host = Path(dotnet)
    if not host.is_absolute():
        raise HarnessError("dotnet: expected absolute executable path")
    documents, files = _inventory_group(config["inventories"], "runtime")
    framework = Path(expected["runtimeDirectory"])
    fxr = Path(expected["hostfxrPath"])
    required = {host, fxr, framework / "coreclr.dll", framework / "System.Private.CoreLib.dll",
                framework / "Microsoft.NETCore.App.deps.json"}
    for path in sorted(required - files, key=lambda value: _ordinal(str(value))):
        raise HarnessError(f"{path}: selected runtime file is not inventoried")
    if fxr.name.lower() != "hostfxr.dll" or framework.name != expected["runtimeVersion"]:
        raise HarnessError("runtime contract hostfxr/framework path mismatch")
    for directory in (framework, fxr.parent):
        covered = False
        parent_recorded = False
        for data, root in documents:
            for name in data["scope"]["trees"]:
                tree = root.joinpath(*PureWindowsPath(name).parts)
                covered |= directory == tree or directory.is_relative_to(tree)
            for group in data["childSets"]:
                parent = root.joinpath(*PureWindowsPath(group["path"]).parts)
                parent_recorded |= parent == directory.parent and {
                    "name": directory.name, "type": "directory"} in group["entries"]
        if not covered:
            raise HarnessError(f"{directory}: selected runtime tree is not fully inventoried")
        if not parent_recorded:
            raise HarnessError(f"{directory.parent}: runtime version parent membership not inventoried")
    return {"schema": "redraincast.runtime-proof.v2", "expected": expected,
            "evidence": "loaded-module", "inventories": config["inventories"],
            "files": len(files), "dotnet": str(host),
            "scope": "declared host/selected runtime trees and parent names; not all loaded DLLs or OS dependencies"}


CASE_PROFILES = {
    "windows-to-android-v2": ("windows-to-android", "telemetry-v2", "negotiated-v2"),
    "android-to-windows-v2": ("android-to-windows", "telemetry-v2", "negotiated-v2"),
    "windows-to-android-no-offer": ("windows-to-android", "telemetry-fallback", "no-offer"),
    "android-to-windows-declined": ("android-to-windows", "telemetry-fallback", "offer-declined"),
}


def validate_case_profiles(cases):
    if not isinstance(cases, list) or len(cases) != len(CASE_PROFILES):
        raise HarnessError("handoff requires exactly four explicit role-specific cases")
    seen = set()
    for case in cases:
        _object_fields(case, {"id", "direction", "androidScenario", "windowsScenario", "expectation"},
                       "case profile")
        identifier = case["id"]
        if not isinstance(identifier, str) or identifier not in CASE_PROFILES or identifier in seen:
            raise HarnessError("invalid or duplicate case ID")
        seen.add(identifier)
        if (case["direction"], case["androidScenario"], case["expectation"]) != CASE_PROFILES[identifier]:
            raise HarnessError(f"{identifier}: case shape disagreement; no-offer is not offer-declined")
        scenario = "telemetry-supported" if case["expectation"] == "negotiated-v2" else "telemetry-fallback"
        if case["windowsScenario"] != scenario:
            raise HarnessError(f"{identifier}: unagreed Windows child scenario")
    return cases


def verify_handoff_v2(reference, dotnet, windows_root, windows_directory):
    handoff = read_identity_reference(reference)
    _object_fields(handoff, {"schema", "dotnet", "cwd", "android", "sources", "bundle", "runtime", "cases"},
                   "telemetry handoff")
    if handoff["schema"] != HANDOFF_SCHEMA:
        raise HarnessError("unsupported telemetry handoff schema; v1 is not v2 identity proof")
    for field in ("dotnet", "cwd"):
        if not isinstance(handoff[field], str) or not Path(handoff[field]).is_absolute():
            raise HarnessError(f"handoff {field}: expected absolute path")
    if Path(handoff["dotnet"]) != Path(dotnet) or Path(handoff["cwd"]) != Path(windows_root):
        raise HarnessError("handoff executable/cwd mismatch")
    validate_case_profiles(handoff["cases"])
    sources, _ = _inventory_group(handoff["sources"], "source")
    if not any(root == Path(windows_root) for _, root in sources):
        raise HarnessError("Windows source inventory omits declared working tree")
    bundle, root, files = verify_inventory_v2(handoff["bundle"], "bundle")
    if (root != windows_directory or bundle["scope"] != {"trees": ["."], "files": [], "childSetRoots": []} or
            bundle["exclusions"]["directoryNames"] or not set(WINDOWS_ARTIFACTS).issubset(files)):
        raise HarnessError("Windows bundle must inventory its full recursive tree and all six required artifacts")
    runtime = verify_runtime_v2(handoff["runtime"], dotnet)
    _object_fields(handoff["android"], {"launch", "inventories"}, "Android identity contract")
    launch = read_identity_reference(handoff["android"]["launch"])
    if (not isinstance(launch, dict) or
            not {"argv", "cwd", "files", "directories", "missing", "sha256"}.issubset(launch) or
            not isinstance(launch["argv"], list) or not launch["argv"] or
            any(not isinstance(value, str) for value in launch["argv"]) or
            not Path(launch["argv"][0]).is_absolute() or
            not isinstance(launch["cwd"], str) or not Path(launch["cwd"]).is_absolute() or
            not isinstance(launch["files"], dict) or not launch["files"] or
            not isinstance(launch["directories"], dict) or not isinstance(launch["missing"], list)):
        raise HarnessError("Android launch manifest omits full argv/cwd/dependency identity")
    references = handoff["android"]["inventories"]
    if not isinstance(references, list) or not references:
        raise HarnessError("Android requires fresh source/bundle/runtime inventory references")
    kinds = set()
    android_files = set()
    for item in references:
        data, root, entries = verify_inventory_v2(item)
        kinds.add(data["kind"])
        android_files.update(root.joinpath(*PureWindowsPath(name).parts) for name in entries)
    if kinds != {"source", "bundle", "runtime"}:
        raise HarnessError("Android identity must cover source, bundle and runtime")
    for path in {Path(name) for name in launch["files"]} | {Path(launch["argv"][0])}:
        if not path.is_absolute() or path not in android_files:
            raise HarnessError(f"{path}: Android launch dependency missing from v2 inventories")
    return handoff, runtime


def verify_inventory_manifest(manifest_path, expected_sha):
    content = Path(manifest_path).read_bytes()
    if hashlib.sha256(content).hexdigest().upper() != expected_sha.upper():
        raise HarnessError("inventory manifest identity changed")
    data = json.loads(content.decode("utf-8", errors="strict"))
    root = Path(data["root"]).resolve()
    if not data["files"]:
        raise HarnessError("empty inventory manifest")
    expected_files = {}
    for entry in data["files"]:
        path = (root / entry["path"]).resolve()
        if not path.is_relative_to(root) or path in expected_files:
            raise HarnessError("runtime manifest invalid or duplicate path")
        expected_files[path] = entry
        if not path.is_file() or path.stat().st_size != entry["size"]:
            raise HarnessError("runtime file missing or size drift")
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest().upper()
        if digest != entry["sha256"].upper():
            raise HarnessError("runtime file hash drift")
    for name in data["directories"]:
        directory = (root / name).resolve()
        if not directory.is_relative_to(root) or not directory.is_dir():
            raise HarnessError("runtime manifest directory missing or invalid")
        actual = {path.resolve() for path in directory.rglob("*") if path.is_file()}
        expected = {path for path in expected_files if path.is_relative_to(directory)}
        if actual != expected:
            raise HarnessError("runtime directory membership drift")
    return data, root, expected_files


def verify_runtime_manifest(manifest_path, expected_sha, dotnet):
    data, root, expected_files = verify_inventory_manifest(manifest_path, expected_sha)
    host = (root / data["host"]).resolve()
    if host != Path(dotnet).resolve() or data["runtime"] != "Microsoft.NETCore.App 10.0.15 win-arm64":
        raise HarnessError("runtime manifest host/version mismatch")
    if host not in expected_files:
        raise HarnessError("runtime manifest omits dotnet host")
    fxr = root / "host" / "fxr" / "10.0.15"
    framework = root / "shared" / "Microsoft.NETCore.App" / "10.0.15"
    if ({(root / name).resolve() for name in data["directories"]} != {fxr, framework} or
            not {fxr / "hostfxr.dll", framework / "coreclr.dll",
                 framework / "Microsoft.NETCore.App.deps.json"}.issubset(expected_files)):
        raise HarnessError("runtime manifest omits selected hostfxr/framework inventory")
    return {"manifestSha256": expected_sha.upper(), "runtime": data["runtime"],
            "root": str(root), "files": len(expected_files),
            "scope": "listed runtime/hostfxr files only; OS dependencies and other installed versions external"}


def verify_runtime_selection(ready, runtime):
    if runtime.get("schema") == "redraincast.runtime-proof.v2":
        expected = runtime["expected"]
        for name, value in expected.items():
            observed = ready.get(name)
            if not isinstance(observed, str):
                raise HarnessError(f"{name}: actual runtime-ready evidence missing")
            if name in ("runtimeDirectory", "hostfxrPath"):
                _reject_reparse(Path(observed))
                matches = Path(observed).is_absolute() and Path(observed) == Path(value)
            else:
                matches = observed == value
            if not matches:
                raise HarnessError(f"{name}: selected runtime differs from pinned tuple")
        return
    root = Path(runtime["root"])
    if (ready.get("runtimeVersion") != "10.0.15" or ready.get("runtimeArchitecture") != "arm64" or
            not isinstance(ready.get("runtimeDirectory"), str) or
            not isinstance(ready.get("hostFxrPath"), str) or
            Path(ready["runtimeDirectory"]).resolve() !=
            (root / "shared" / "Microsoft.NETCore.App" / "10.0.15").resolve() or
            Path(ready["hostFxrPath"]).resolve() != (root / "host" / "fxr" / "10.0.15" / "hostfxr.dll").resolve()):
        raise HarnessError("Windows child selected unverified runtime/framework/hostfxr")


def runtime_resolution_identity():
    inputs = {key: value for key, value in os.environ.items()
              if key.upper().startswith(("DOTNET_", "COREHOST_", "CORECLR_", "COMPLUS_"))}
    encoded = json.dumps(inputs, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest().upper()


def verify_telemetry_handoff(path, expected_sha, dotnet, windows_root, windows_directory,
                             expected_size=None):
    if expected_size is None:
        raise HarnessError("v2 handoff requires externally pinned byte length as well as SHA-256")
    return verify_handoff_v2({"path": str(Path(path).resolve()), "size": expected_size,
                              "sha256": expected_sha}, dotnet, windows_root, windows_directory)


def interop(argv, cwd, dotnet, windows_root, windows_directory, android_manifest, android_manifest_sha,
            scenario="baseline", windows_scenario="dual-track", windows_identity_gate=None, expected_runtime=None,
            directions=None, case=None):
    v2 = expected_runtime is not None and expected_runtime.get("schema") == "redraincast.runtime-proof.v2"
    if not v2:
        dotnet = verify_dotnet(dotnet)
    windows_gate = windows_identity_gate or (lambda: verify_windows(windows_directory))
    results = []
    for direction in directions or ("windows-to-android", "android-to-windows"):
        verify_android(android_manifest, argv, cwd, android_manifest_sha)
        windows_gate()
        children = []
        run = case["id"] if case is not None else (
            direction if scenario == "baseline" else direction + "-" + scenario)
        dll = str(windows_directory / "RedrainCast.V3Harness.dll")
        try:
            if direction == "windows-to-android":
                receiver = Child(argv, cwd, run, scenario)
                children.append(receiver)
                receiver.send("start", "start", role="receiver")
                ready = receiver.until(lambda event: event["event"] == "ready")
                sender = WindowsChild([dotnet, dll, "sender", str(ready["port"]), run, windows_scenario],
                                      windows_root, run, windows_scenario)
                children.append(sender)
                sender_ready = sender.until(lambda event: event["event"] == "ready")
                if expected_runtime is not None:
                    verify_runtime_selection(sender_ready, expected_runtime)
                if case is not None and sender_ready.get("telemetryWorkerEnabled") is not (
                        case["expectation"] != "no-offer"):
                    raise HarnessError("Windows sender worker configuration disagrees with case; not wire proof")
                sender.until(lambda event: event["event"] == "sessionAccepted")
                video = receiver.until(lambda event: event.get("kind") == "video-rendered")
                audio = receiver.until(lambda event: event.get("kind") == "audio-submitted")
                sender.until(lambda event: event["event"] == "state" and event.get("state") == "Streaming")
                sender.send("stop", "stop")
                receiver.until(lambda event: event["event"] == "session-end-sent")
                sender.collect_terminal()
                receiver.finish()
                offered = [event for event in sender.events if event["event"] == "source"]
                if not any(event["track"] == 1 and event["ptsUs"] == video["ptsUs"] for event in offered):
                    raise HarnessError("Windows original video source PTS did not reach Android modeled output")
                if not any(event["track"] == 2 and int(event["ptsUs"]) <= int(audio["ptsUs"]) <
                           int(event["ptsUs"]) + 20_000 for event in offered):
                    raise HarnessError("Windows PCM source interval did not reach Android modeled output")
                observation = "unverified: Windows sender has no SESSION_END read seam"
            else:
                receiver = WindowsChild([dotnet, dll, "receiver", run, windows_scenario],
                                        windows_root, run, windows_scenario)
                children.append(receiver)
                ready = receiver.until(lambda event: event["event"] == "ready")
                if expected_runtime is not None:
                    verify_runtime_selection(ready, expected_runtime)
                if ready.get("bindAddress") != "127.0.0.1" or ready.get("protocol") != 4:
                    raise HarnessError("Windows receiver did not prove local V4 bind")
                sender = Child(argv, cwd, run, scenario)
                children.append(sender)
                sender.send("start", "start", role="sender", port=ready["port"])
                sender.until(lambda event: event["event"] == "accepted")
                video = receiver.until(lambda event: event["event"] == "packet" and event.get("track") == 1)
                audio = receiver.until(lambda event: event["event"] == "packet" and event.get("track") == 2)
                sender.until(lambda event: event["event"] == "streaming")
                sender.send("stop", "stop")
                sender.until(lambda event: event["event"] == "stop-sent")
                receiver.until(lambda event: event["event"] == "sessionEndSent")
                receiver.until(lambda event: event["event"] == "sessionRetired")
                sender.until(lambda event: event["event"] == "session-end-observed")
                sender.finish()
                receiver.send("stop", "stop")
                receiver.collect_terminal()
                offered = [event for event in sender.events if event.get("kind") == "source-queued"]
                for packet in (video, audio):
                    if not any(event["track"] == packet["track"] and event["ptsUs"] == packet["ptsUs"]
                               for event in offered):
                        raise HarnessError("Android original source PTS did not reach Windows modeled output")
                observation = "verified: Android sender read actual SESSION_END control bytes"
            result = {"direction": direction, "traffic": "verified", "mode": "modeled",
                      "videoPtsUs": video["ptsUs"], "audioPtsUs": audio["ptsUs"],
                      "sessionEndObservation": observation, "recovery": "untested"}
            if scenario != "baseline":
                android_child = receiver if direction == "windows-to-android" else sender
                verify_android_evidence(android_child.events,
                                        "receiver" if direction == "windows-to-android" else "sender")
                result["telemetry"] = (verify_case_evidence(
                    sender.events, receiver.events, case,
                    sender if direction == "windows-to-android" else receiver) if case is not None
                                       else verify_telemetry_evidence(
                                           sender.events, receiver.events, scenario == "telemetry-v2"))
            if case is not None:
                result.update({"caseId": case["id"], "androidScenario": scenario, "windowsScenario": windows_scenario})
                result["windowsReadyEvidence"] = sender_ready if direction == "windows-to-android" else ready
            results.append(result)
        finally:
            for child in reversed(children):
                child.close()
            windows_gate()
            verify_android(android_manifest, argv, cwd, android_manifest_sha)
            if not v2:
                verify_dotnet(dotnet)
    return {"directions": results, "completeness": "partial", "nativePlayback": "not tested"}


def telemetry_interop(argv, cwd, dotnet, windows_root, windows_directory, android_manifest,
                      android_manifest_sha, windows_handoff, windows_handoff_sha, windows_handoff_size=None):
    resolution_identity = runtime_resolution_identity()

    def gate():
        if runtime_resolution_identity() != resolution_identity:
            raise HarnessError("runtime resolution environment drift")
        handoff, proof = verify_telemetry_handoff(windows_handoff, windows_handoff_sha, dotnet,
                                                 windows_root, windows_directory, windows_handoff_size)
        launch = handoff["android"]["launch"]
        if (Path(launch["path"]) != Path(android_manifest) or
                launch["sha256"] != android_manifest_sha.upper()):
            raise HarnessError("Android launch identity differs from explicit CLI identity")
        verify_android(android_manifest, argv, cwd, android_manifest_sha)
        return handoff, proof

    handoff, runtime_proof = gate()
    results = []
    for case in handoff["cases"]:
        checks = []

        def case_gate():
            gate()
            checks.append({"phase": "before" if not checks else "after",
                           "ok": True,
                           "handoffSha256": windows_handoff_sha.upper(),
                           "handoffSize": windows_handoff_size,
                           "runtimeResolutionInputsSha256": resolution_identity})

        result = interop(argv, cwd, dotnet, windows_root, windows_directory,
                         android_manifest, android_manifest_sha, case["androidScenario"],
                         case["windowsScenario"], case_gate, runtime_proof,
                         directions=[case["direction"]], case=case)
        for direction in result["directions"]:
            direction["identityChecks"] = checks
            results.append(direction)
    return {"cases": results, "completeness": "partial", "nativePlayback": "not tested",
            "androidManifestSha256": android_manifest_sha.upper(),
            "windowsHandoffSha256": windows_handoff_sha.upper(), "runtimeInventory": runtime_proof,
            "runtimeResolutionInputsSha256": resolution_identity}


def self_test(argv, cwd, scenario="baseline"):
    children = []
    try:
        receiver = Child(argv, cwd, "android-self", scenario)
        children.append(receiver)
        receiver.send("start", "start", role="receiver")
        ready = receiver.until(lambda event: event["event"] == "ready")
        if ready.get("host") != "127.0.0.1" or not isinstance(ready.get("port"), int) or not 0 < ready["port"] <= 65535:
            raise HarnessError("receiver did not prove local ephemeral bind")
        sender = Child(argv, cwd, "android-self", scenario)
        children.append(sender)
        sender.send("start", "start", role="sender", port=ready["port"])
        sender.until(lambda event: event["event"] == "started")
        sender.until(lambda event: event["event"] == "accepted")
        sender.until(lambda event: event["event"] == "streaming")
        video = receiver.until(lambda event: event["event"] == "proof" and event.get("kind") == "video-rendered")
        audio = receiver.until(lambda event: event["event"] == "proof" and event.get("kind") == "audio-submitted")
        sender.send("stop", "stop")
        sender.until(lambda event: event["event"] == "stop-sent")
        receiver.until(lambda event: event["event"] == "session-end-sent")
        sender.until(lambda event: event["event"] == "session-end-observed")
        sender.finish()
        receiver.finish()
        queued = [event for event in sender.events if event.get("kind") == "source-queued"]
        if not any(event["track"] == 1 and event["ptsUs"] == video["ptsUs"] for event in queued):
            raise HarnessError("rendered PTS not sourced by the actual sender capture seam")
        audio_pts = int(audio["ptsUs"])
        if not any(event["track"] == 2 and int(event["ptsUs"]) <= audio_pts < int(event["ptsUs"]) + 20_000 for event in queued):
            raise HarnessError("audio proof not within an actual source PCM packet")
        result = {
            "ok": True, "mode": "modeled", "core": "Android V4 sender and receiver",
            "videoPtsUs": video["ptsUs"], "audioPtsUs": audio["ptsUs"],
            "stop": "sender STOP -> receiver SESSION_END -> sender observed",
            "recovery": "untested", "interop": "Android JVM-to-Android JVM only",
        }
        if scenario != "baseline":
            verify_android_evidence(sender.events, "sender")
            verify_android_evidence(receiver.events, "receiver")
            result["telemetry"] = verify_telemetry_evidence(sender.events, receiver.events, True)
        return result
    finally:
        for child in reversed(children):
            child.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("command", "manifest", "inventory", "self-test", "interop", "telemetry-interop"))
    parser.add_argument("--inventory-spec")
    parser.add_argument("--runtime", default=str(Path(__file__).resolve().parent.parent / "app" / "build" / "harness" / "runtime.json"))
    parser.add_argument("--java", default=str(Path(os.environ["LOCALAPPDATA"]) / "Copilot" / "Toolchains" / "jdk-21.0.13-x64" / "bin" / "java.exe"))
    parser.add_argument("--dotnet", default="dotnet")
    parser.add_argument("--windows-root")
    parser.add_argument("--windows-bundle")
    parser.add_argument("--android-manifest")
    parser.add_argument("--android-manifest-sha")
    parser.add_argument("--windows-handoff")
    parser.add_argument("--windows-handoff-sha")
    parser.add_argument("--windows-handoff-size", type=int)
    parser.add_argument("--scenario", choices=("baseline", "telemetry-v2"), default="baseline")
    args = parser.parse_args()
    if args.action in ("interop", "telemetry-interop") and any(
            value is None for value in (args.windows_root, args.windows_bundle, args.android_manifest)):
        parser.error("interop requires explicit --windows-root, --windows-bundle and --android-manifest")
    if args.action == "inventory":
        if args.inventory_spec is None:
            parser.error("inventory requires --inventory-spec")
        spec = json.loads(Path(args.inventory_spec).read_text(encoding="utf-8"), object_pairs_hook=_unique_json)
        print(json.dumps(inventory_v2(spec), indent=2))
        return
    argv, cwd = command(args.runtime, args.java)
    if args.action == "command":
        print(json.dumps({"argv": argv, "cwd": cwd}))
    elif args.action == "manifest":
        print(json.dumps(manifest(args.runtime, args.java), indent=2))
    elif args.action == "self-test":
        print(json.dumps(self_test(argv, cwd, args.scenario)))
    else:
        if args.scenario != "baseline":
            parser.error("use telemetry-interop's explicit cases rather than --scenario")
        if args.android_manifest_sha is None:
            parser.error("interop requires the agreed --android-manifest-sha")
        root = Path(args.windows_root)
        directory = Path(args.windows_bundle)
        if args.action == "telemetry-interop":
            if (args.windows_handoff is None or args.windows_handoff_sha is None or
                    args.windows_handoff_size is None):
                parser.error("telemetry-interop requires agreed handoff path, SHA-256 and byte length")
            print(json.dumps(telemetry_interop(argv, cwd, args.dotnet, str(root), directory,
                                             args.android_manifest, args.android_manifest_sha,
                                             args.windows_handoff, args.windows_handoff_sha,
                                             args.windows_handoff_size)))
        else:
            print(json.dumps(interop(argv, cwd, args.dotnet, str(root), directory,
                                     args.android_manifest, args.android_manifest_sha)))


if __name__ == "__main__":
    main()
