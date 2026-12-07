package dev.redrain.cast.harness

import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import dev.redrain.cast.diagnostics.ReceiverTelemetrySession
import dev.screencopy.sender.Wire
import org.json.JSONObject
import org.screencopy.receiver.net.ReceiverControlObservation
import dev.screencopy.sender.SenderIntakeObservation
import java.util.concurrent.atomic.AtomicReference

internal class HarnessTelemetry(
    private val role: String,
    private val negotiated: Boolean,
    private val emit: (String, JSONObject) -> Unit
) {
    private val finalSequence = AtomicReference<String?>()
    private val terminalSequence = AtomicReference<String?>()
    private val terminalCleanup = AtomicReference<Boolean?>()
    private val terminalSeen = java.util.concurrent.atomic.AtomicBoolean()

    fun observe(type: Int, payload: ByteArray, sent: Boolean) {
        val direction = if (sent) "sent" else "received"
        val receiverTraffic = (role == "receiver") == sent
        val stage = when (type) {
            Wire.HELLO -> if (receiverTraffic) "receiver-hello" else "sender-hello"
            Wire.SESSION_REQUEST -> "session-request"
            Wire.SESSION_ACCEPT -> "session-accept"
            else -> null
        }

        if (stage != null) {
            val json = Wire.parseJson(payload)
            val helloRole = if (receiverTraffic) "receiver" else "sender"
            if (type == Wire.HELLO && json.optString("role") != helloRole) return
            val supported = SessionTelemetryProtocol.supported(json)
            emit("telemetry-negotiation", JSONObject().put("stage", stage)
                .put("direction", direction).put("supported", supported))
            return
        }
        if (!receiverTraffic) return
        if (type == Wire.STATUS) {
            val json = Wire.parseJson(payload)
            if (json.optString("state") != "session-telemetry") return
            if (!negotiated || json.opt("version") != 2) throw HarnessFailure("UNEXPECTED_TELEMETRY")
            val batch = SessionTelemetryProtocol.parse(payload, "receiver")
            val sequence = batch.sequence.toString()
            if (batch.final && !finalSequence.compareAndSet(null, sequence))
                throw HarnessFailure("DUPLICATE_TELEMETRY_FINAL")
            emit("telemetry-status", JSONObject().put("direction", direction)
                .put("seq", sequence).put("final", batch.final).put("version", 2))
            return
        }
        val terminalType = when (type) {
            Wire.SESSION_END -> "SESSION_END"
            Wire.STOP -> "STOP"
            Wire.ERROR -> "ERROR"
            else -> return
        }
        val json = Wire.parseJson(payload)
        if (!terminalSeen.compareAndSet(false, true)) throw HarnessFailure("DUPLICATE_RECEIVER_TERMINAL")
        val rawSequence = json.opt("finalSeq")
        val sequence = if (rawSequence == null || rawSequence === JSONObject.NULL) null
            else SessionTelemetryProtocol.number(rawSequence).also {
                if (it <= 0) throw HarnessFailure("INVALID_FINAL_SEQUENCE")
            }.toString()
        val cleanup = json.opt("cleanupSucceeded")
        if (cleanup != null && cleanup !is Boolean) throw HarnessFailure("INVALID_TERMINAL_CLEANUP")
        val skip = json.opt("finalSkipReason")
        if (skip != null && (skip !is String ||
                ReceiverTelemetrySession.FinalSkipReason.entries.none { it.name == skip }))
            throw HarnessFailure("INVALID_FINAL_SKIP")
        if (!negotiated && (json.has("finalSeq") || json.has("cleanupSucceeded") || json.has("finalSkipReason")))
            throw HarnessFailure("UNNEGOTIATED_TERMINAL_TELEMETRY")
        terminalSequence.set(sequence)
        terminalCleanup.set(cleanup as Boolean?)
        emit("terminal-control", JSONObject().put("direction", direction).put("type", terminalType)
            .put("finalSeq", sequence ?: JSONObject.NULL)
            .put("cleanupSucceeded", cleanup ?: JSONObject.NULL).put("finalSkipReason", skip ?: JSONObject.NULL))
    }

    fun verifyFinal() {
        if (!terminalSeen.get()) throw HarnessFailure("MISSING_RECEIVER_TERMINAL")
        if (negotiated && (finalSequence.get() == null || terminalSequence.get() != finalSequence.get() ||
                terminalCleanup.get() != true))
            throw HarnessFailure("INCOMPLETE_TELEMETRY_FINAL")
    }
}

internal class HarnessReceiverEvidence(
    private val observation: ReceiverControlObservation,
    private val negotiated: Boolean,
    private val emit: (String, JSONObject) -> Unit
) {
    fun publish() {
        val joined = observation.completion.isDone && !observation.completion.isCompletedExceptionally
        val records = mutableListOf<ReceiverControlObservation.Record>()
        if (joined && observation.retire()) {
            while (true) records.add(observation.poll() ?: break)
        }
        records.forEach { emit("receiver-control-observation", serialize(it)) }
        val ordinals = records.map { it.ordinal }.distinct()
        val stages = records.filter { it.capability != null || it.stage in setOf("helloOffer", "sessionRequest", "setupReject") }
        val expected = listOf("helloOffer" to "readCompleted", "helloOffer" to "validated",
            "helloAck" to "writeCompleted", "sessionRequest" to "readCompleted",
            "sessionRequest" to "validated", "sessionRequest" to "accepted", "sessionAccept" to "writeCompleted")
        val statuses = records.filter { it.stage == "status" }
        val terminals = records.filter { it.stage == "terminal" }
        val terminal = terminals.singleOrNull()
        val metadata = terminal?.terminal
        val cleanStop = terminal?.controlType == "sessionEnd" && metadata != null && if (negotiated) {
            statuses.isNotEmpty() && statuses.withIndex().all { (index, record) ->
                record.status?.let { it.sequence == index + 1L && it.final == (index == statuses.lastIndex) } == true
            } && metadata.finalSequence.value == statuses.last().status?.sequence.toString() &&
                metadata.cleanupSucceeded.value == true && metadata.finalSkipReason.state == "absent"
        } else statuses.isEmpty() && metadata.finalSequence.state == "absent" &&
            metadata.cleanupSucceeded.state == "absent" && metadata.finalSkipReason.state == "absent"
        val expectedStagesComplete = stages.map { it.stage to it.phase } == expected &&
            records.take(expected.size).map { it.stage to it.phase } == expected &&
            records.drop(expected.size).dropLast(1).all { it.stage == "status" } &&
            stages.all { it.validation != "invalid" } &&
            stages.lastOrNull()?.capability?.selected == negotiated &&
            stages.filter { it.stage == "sessionRequest" && it.phase != "readCompleted" }
                .all { it.capability?.selected == negotiated } &&
            terminal != null && records.lastOrNull() === terminal && cleanStop
        val complete = joined && observation.producerSealed && observation.retiredAndDrained &&
            !observation.failed && !observation.countSaturated && observation.droppedCount == 0L &&
            observation.invalidObservationCount == 0L && observation.rejectedAfterRetireCount == 0L &&
            ordinals.size == 1 && expectedStagesComplete
        emit("receiver-control-evidence", JSONObject().put("schema", "redraincast.android-receiver-control.v1")
            .put("scope", "receiverHandshakeAndControlWrites")
            .put("producerFence", "receiverAllRegisteredControlProducersJoined")
            .put("observerEnabled", true).put("connectionOrdinal", ordinals.singleOrNull()?.toString() ?: JSONObject.NULL)
            .put("producerSealed", observation.producerSealed).put("producerJoined", joined)
            .put("failed", observation.failed).put("retiredAndDrained", observation.retiredAndDrained)
            .put("droppedCount", observation.droppedCount.toString())
            .put("invalidObservationCount", observation.invalidObservationCount.toString())
            .put("rejectedAfterRetireCount", observation.rejectedAfterRetireCount.toString())
            .put("countSaturated", observation.countSaturated).put("expectedStagesComplete", expectedStagesComplete)
            .put("complete", complete))
        if (!complete) throw HarnessFailure("INCOMPLETE_RECEIVER_CONTROL_EVIDENCE")
    }

    companion object {
        private fun field(value: ReceiverControlObservation.Field<*>) =
            JSONObject().put("state", value.state).put("kind", value.kind).put("value", value.value ?: JSONObject.NULL)

        fun serializeStatus(value: ReceiverControlObservation.Status) = JSONObject().put("version", value.version)
            .put("sequence", value.sequence.toString()).put("atNs", value.atNs.toString()).put("final", value.final)
            .put("dropped", value.dropped.toString()).put("coalesced", value.coalesced.toString())
            .put("omitted", value.omitted.toString()).put("unsent", value.unsent.toString())
            .put("currentRows", value.currentRows).put("eventsRows", value.eventsRows)
            .put("hasFirstPressure", value.hasFirstPressure).put("hasFirstFailure", value.hasFirstFailure)

        fun serializeTerminal(value: ReceiverControlObservation.Terminal) = JSONObject()
            .put("finalSequence", field(value.finalSequence)).put("cleanupSucceeded", field(value.cleanupSucceeded))
            .put("finalSkipReason", field(value.finalSkipReason))

        fun serialize(record: ReceiverControlObservation.Record): JSONObject {
            val capability = record.capability?.let {
                JSONObject().put("outcome", it.outcome).put("containerKind", it.containerKind)
                    .put("selected", it.selected ?: JSONObject.NULL).put("version", field(it.version))
                    .put("intervalMs", field(it.intervalMs)).put("maxBatchBytes", field(it.maxBatchBytes))
            }
            val status = record.status?.let(::serializeStatus)
            val terminal = record.terminal?.let(::serializeTerminal)
            return JSONObject().put("schema", "redraincast.android-receiver-control.v1")
                .put("endpoint", "receiver").put("connectionOrdinal", record.ordinal.toString())
                .put("localAtNs", record.localAtNs.toString()).put("stage", record.stage).put("phase", record.phase)
                .put("direction", record.direction).put("provenance", record.provenance)
                .put("controlType", record.controlType).put("validation", record.validation).put("issue", record.issue)
                .put("capability", capability ?: JSONObject.NULL).put("status", status ?: JSONObject.NULL)
                .put("terminal", terminal ?: JSONObject.NULL)
        }
    }
}

internal class HarnessSenderEvidence(
    private val observation: SenderIntakeObservation,
    private val emit: (String, JSONObject) -> Unit
) {
    fun publish() {
        val records = mutableListOf<SenderIntakeObservation.Record>()
        if (observation.readerSettlementSucceeded && observation.producerCompleted && observation.retire())
            while (true) records.add(observation.poll() ?: break)
        records.forEach { record ->
            emit("sender-intake-observation", JSONObject().put("schema", "redraincast.android-sender-intake.v1")
                .put("endpoint", "sender").put("connectionOrdinal", record.ordinal.toString())
                .put("localAtNs", record.localAtNs.toString()).put("direction", "receiverToSender")
                .put("phase", "locallyAdmitted").put("provenance", "receivedValidated")
                .put("validation", "valid").put("issue", "none").put("controlType", record.controlType)
                .put("status", record.status?.let(HarnessReceiverEvidence::serializeStatus) ?: JSONObject.NULL)
                .put("terminal", record.terminal?.let(HarnessReceiverEvidence::serializeTerminal) ?: JSONObject.NULL))
        }
        val statuses = records.filter { it.status != null }
        val terminal = records.lastOrNull()
        val metadata = terminal?.terminal
        val stages = if (observation.selected == false) records.isEmpty() else {
            observation.selected == true && observation.helperBound && statuses.isNotEmpty() &&
                records.size == statuses.size + 1 && records.dropLast(1).all { it.status != null } &&
                statuses.withIndex().all { (index, value) ->
                    value.status?.let { it.sequence == index + 1L && it.final == (index == statuses.lastIndex) } == true
                } && terminal?.controlType == "sessionEnd" && metadata != null &&
                metadata.finalSequence.value == statuses.last().status?.sequence.toString() &&
                metadata.cleanupSucceeded.value == true && metadata.finalSkipReason.state == "absent"
        }
        val complete = observation.selectionValidated && observation.readerSettlementSucceeded &&
            observation.producerCompleted && observation.retiredAndDrained && !observation.failed &&
            observation.droppedCount == 0L && observation.invalidObservationCount == 0L &&
            observation.rejectedAfterRetireCount == 0L && !observation.countSaturated && stages
        emit("sender-intake-evidence", JSONObject().put("schema", "redraincast.android-sender-intake.v1")
            .put("scope", "senderLocalTelemetryAdmission").put("producerFence", "senderReaderAndOuterRunSettlement")
            .put("observerEnabled", true)
            .put("selectionBoundary", "acceptedSessionTelemetryAndSenderAcceptedState")
            .put("connectionOrdinal", observation.connectionOrdinal?.toString() ?: JSONObject.NULL)
            .put("selectionValidated", observation.selectionValidated)
            .put("selected", observation.selected ?: JSONObject.NULL).put("helperBound", observation.helperBound)
            .put("readerSettlementSucceeded", observation.readerSettlementSucceeded)
            .put("producerCompleted", observation.producerCompleted).put("failed", observation.failed)
            .put("retiredAndDrained", observation.retiredAndDrained)
            .put("droppedCount", observation.droppedCount.toString())
            .put("invalidObservationCount", observation.invalidObservationCount.toString())
            .put("rejectedAfterRetireCount", observation.rejectedAfterRetireCount.toString())
            .put("countSaturated", observation.countSaturated).put("expectedStagesComplete", stages)
            .put("complete", complete))
        if (!complete) throw HarnessFailure("INCOMPLETE_SENDER_INTAKE_EVIDENCE")
    }
}
