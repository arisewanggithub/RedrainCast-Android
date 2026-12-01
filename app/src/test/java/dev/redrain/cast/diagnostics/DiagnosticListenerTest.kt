package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.InetSocketAddress
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun Socket.reserveDistinctSource(address: InetAddress, destinationPort: Int) {
    bind(InetSocketAddress(address, 0))
    assertNotEquals("Shutdown probe must have a distinct source port", destinationPort, localPort)
}

internal fun diagnosticAcceptThreads(): Set<Thread> =
    Thread.getAllStackTraces().keys.filter { it.name == "remote-diagnostics-accept" }.toSet()

internal class ShutdownDiagnostics(server: DiagnosticListener, previousThreads: Set<Thread>) {
    private val listeners = (DiagnosticListener::class.java.getDeclaredField("listeners")
        .apply { isAccessible = true }.get(server) as List<*>).filterIsInstance<ServerSocket>()
        .map { it to it.localSocketAddress.toString() }
    // These are candidates created during construction; concurrent listeners can also appear.
    private val acceptThreads = diagnosticAcceptThreads() - previousThreads

    fun snapshot(destinationPort: Int, sourcePort: Int): String {
        val listenerStates = listeners.map { (listener, bound) ->
            "$bound:closed=${listener.isClosed},bound=${listener.isBound}"
        }
        val threadStates = acceptThreads.map { thread ->
            val frames = try {
                thread.stackTrace.filter {
                    it.className.startsWith("sun.nio.ch.") ||
                        it.className == DiagnosticListener::class.java.name
                }.take(8).map { "${it.className.substringAfterLast('.')}.${it.methodName}" }.toString()
            } catch (_: SecurityException) { "unavailable(SecurityException)" }
            "id=${thread.threadId()},alive=${thread.isAlive},state=${thread.state},frames=$frames"
        }
        return "listeners=$listenerStates acceptCandidates=$threadStates " +
            "linuxSockets=${linuxSocketSnapshot(destinationPort, sourcePort)}"
    }
}

private fun linuxSocketEntry(line: String, table: String, destinationPort: Int,
    sourcePort: Int): Pair<String, String>? {
    val columns = line.trim().split(Regex("\\s+"))
    if (columns.size < 10) return null
    val local = columns[1].substringAfterLast(':').toIntOrNull(16)
    val remote = columns[2].substringAfterLast(':').toIntOrNull(16)
    val role = when {
        local == destinationPort -> "destination"
        local == sourcePort && remote == destinationPort -> "probe"
        else -> return null
    }
    val inode = columns[9]
    return "$table:$role:state=${columns[3]}:inode=$inode" to inode
}

private fun linuxSocketSnapshot(destinationPort: Int, sourcePort: Int): String {
    val entries = mutableListOf<String>()
    val inodes = mutableSetOf<String>()
    for (table in listOf("tcp", "tcp6")) {
        try {
            File("/proc/net/$table").bufferedReader().useLines { lines ->
                lines.drop(1).take(16384).forEach { line ->
                    if (entries.size >= 16) return@forEach
                    val (summary, inode) = linuxSocketEntry(line, table, destinationPort, sourcePort)
                        ?: return@forEach
                    inodes.add(inode)
                    entries.add(summary)
                }
            }
        } catch (e: IOException) {
            entries.add("$table:unavailable(${e.javaClass.simpleName})")
        } catch (e: UncheckedIOException) {
            entries.add("$table:unavailable(${e.javaClass.simpleName})")
        } catch (e: SecurityException) {
            entries.add("$table:unavailable(${e.javaClass.simpleName})")
        }
    }
    val selfFds = mutableListOf<String>()
    var checked = 0
    var fdUnavailable: String? = null
    if (inodes.isNotEmpty()) {
        try {
            Files.newDirectoryStream(File("/proc/self/fd").toPath()).use { descriptors ->
                for (descriptor in descriptors) {
                    if (checked++ >= 8192 || selfFds.size >= 16) break
                    val target = try {
                        Files.readSymbolicLink(descriptor).toString()
                    } catch (e: IOException) {
                        fdUnavailable = e.javaClass.simpleName
                        continue
                    } catch (e: SecurityException) {
                        fdUnavailable = e.javaClass.simpleName
                        continue
                    }
                    val inode = target.removePrefix("socket:[").removeSuffix("]")
                    if (target.startsWith("socket:[") && inode in inodes)
                        selfFds.add("fd=${descriptor.fileName}:inode=$inode")
                }
            }
        } catch (e: IOException) {
            fdUnavailable = e.javaClass.simpleName
        } catch (e: DirectoryIteratorException) {
            fdUnavailable = e.javaClass.simpleName
        } catch (e: SecurityException) {
            fdUnavailable = e.javaClass.simpleName
        }
    }
    val matches = if (selfFds.isEmpty()) "missing-or-unknown" else selfFds.toString()
    val unavailable = fdUnavailable ?: if (inodes.isEmpty()) "not-scanned(no-matching-inodes)" else "none"
    return "entries=$entries selfFdMatches=$matches selfFdUnavailable=$unavailable " +
        "scannedFds=$checked limits=rows:16384,fds:8192,entries:16"
}

internal fun Socket.assertConnectionRefused(address: InetAddress, destinationPort: Int,
    diagnostics: ShutdownDiagnostics? = null) {
    assertThrows(java.net.ConnectException::class.java) {
        val sourcePort = localPort
        connect(InetSocketAddress(address, destinationPort), 1000)
        val snapshot = if (diagnostics == null) "" else try {
            diagnostics.snapshot(destinationPort, sourcePort)
        } catch (e: SecurityException) {
            "diagnosticsUnavailable=${e.javaClass.simpleName}"
        }
        fail("Unexpected TCP connection: local=$localSocketAddress remote=$remoteSocketAddress $snapshot")
    }
}

class DiagnosticListenerTest {
    private var sequence = 0
    private class DeferredAcceptServer : ServerSocket() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override fun close() {
            super.close()
            closed.countDown()
        }
        override fun accept(): Socket {
            entered.countDown()
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw java.io.IOException("Accept not released")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.IOException("Accept interrupted", e)
            }
            throw java.net.SocketException("Synthetic accept exit")
        }
    }

    private fun listener(recorder: DiagnosticRecorder, disconnected: () -> Unit = {}) =
        DiagnosticListener(recorder, DiagnosticIdentity(InetAddress.getLoopbackAddress()), disconnected)
    private fun client(server: DiagnosticListener) =
        Socket(InetAddress.getLoopbackAddress(), server.discovery!!.port).apply {
            soTimeout = 7000
            receiveBufferSize = 1024
        }
    private fun command(client: Socket, op: String, args: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject().put("v", 2).put("id", "r${++sequence}").put("op", op).put("args", args)
        client.outputStream.write((request.toString() + "\n").toByteArray())
        client.outputStream.flush()
        return JSONObject(String(checkNotNull(DiagnosticProtocol.readLine(client.inputStream))))
    }
    private fun start(client: Socket): String = command(client, "START", JSONObject().put("target",
        JSONObject().put("nextSession", true))
        .put("senderFlags", JSONArray(listOf("session"))).put("receiverFlags", JSONArray(listOf("session")))
        .put("durationMs", 10000).put("samplePeriodMs", 1000))
        .getJSONObject("result").getString("pairId")

    @Test fun retiredSenderTailIsDeliveredAndReplacementOrRevocationFencesIt() {
        val now = java.util.concurrent.atomic.AtomicLong(10L)
        val recorder = DiagnosticRecorder { now.get() }
        recorder.sessionStarted("sender", 933)
        val permitted = AtomicBoolean(true)
        val sender = SenderTelemetrySession(true, {}, clock = now::get,
            storageExecutor = java.util.concurrent.Executor { it.run() })
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled")) { null }
        TelemetryRegistry.beginSender(933, sender)
        val handle = checkNotNull(TelemetryRegistry.liveSession(permitted::get))
        val source = handle.openLocalRecords(recorder)
        val replacement = SenderTelemetrySession(false, {})
        try {
            recorder.observe("sender", 933, DiagnosticKind.SESSION, DiagnosticStage.ENDED)
            recorder.sessionEnded("sender", 933)
            TelemetryRegistry.end("sender", sender)
            sender.finish()
            assertTrue(handle.retired())
            val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
            assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                it.getJSONObject("data").optBoolean("final") })
            assertTrue(records.any { it.optString("kind") == "diagnostic_stopped" })
            val after = records.maxOf { it.getString("seq").toLong() }
            assertEquals("ended", source.chunk(after, null, 0).getString("status"))
            permitted.set(false)
            assertFalse(handle.current())
            assertFalse(source.current())
            permitted.set(true)
            TelemetryRegistry.fenceForNewSender()
            assertFalse(handle.current())
            assertFalse(source.current())
            TelemetryRegistry.beginSender(934, replacement)
            assertFalse(handle.current())
            assertFalse(source.current())
        } finally {
            source.cleanup()
            TelemetryRegistry.end("sender", sender)
            TelemetryRegistry.end("sender", replacement)
            sender.finish()
            replacement.finish()
        }
    }

    @Test fun uninspectedPrearmedTailIsFencedByRevocationAndReplacement() {
        for (replacement in listOf(false, true)) {
            val recorder = DiagnosticRecorder()
            val permitted = AtomicBoolean(true)
            val protocol = DiagnosticProtocol(recorder, livePermitted = permitted::get)
            val sender = SenderTelemetrySession(true, {})
            val successor = SenderTelemetrySession(true, {})
            var serial = 0
            fun command(op: String, args: JSONObject = JSONObject()) = protocol.handle(
                JSONObject().put("v", 2).put("id", "r${++serial}").put("op", op).put("args", args)
                    .toString().toByteArray())
            try {
                assertTrue(command("HELLO").getBoolean("ok"))
                assertTrue(command("LIVE_ARM", JSONObject().put("waitMs", 30_000)).getBoolean("ok"))
                recorder.sessionStarted("sender", 935)
                val arm = checkNotNull(recorder.senderPrearm(935))
                sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled")) { null }
                sender.bindLivePrearm(arm)
                TelemetryRegistry.beginSender(935, sender)
                recorder.sessionEnded("sender", 935)
                TelemetryRegistry.end("sender", sender)
                sender.finish()
                if (replacement) {
                    TelemetryRegistry.beginSender(936, successor)
                    val response = command("LIVE_INSPECT")
                    assertFalse(response.getBoolean("ok"))
                    assertEquals("ARMED_SESSION_ENDED", response.getJSONObject("error").getString("code"))
                } else {
                    val response = command("LIVE_INSPECT")
                    assertTrue(response.toString(), response.getBoolean("ok"))
                    assertTrue(protocol.beforeWrite(response))
                    permitted.set(false)
                    assertFalse(protocol.beforeWrite(response))
                    val fetch = command("LIVE_RECORD_FETCH", JSONObject().put("session", "935")
                        .put("role", "sender").put("afterSeq", "0").put("sequence", JSONObject.NULL).put("offset", 0))
                    assertFalse(fetch.getBoolean("ok"))
                    assertEquals("SESSION_ENDED", fetch.getJSONObject("error").getString("code"))
                }
            } finally {
                protocol.closeLiveRecords()
                TelemetryRegistry.end("sender", sender)
                TelemetryRegistry.end("sender", successor)
                sender.finish()
                successor.finish()
            }
        }
    }

    @Test fun senderLiveFinalizationDoesNotWaitForRecorder() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("sender", 930)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 930, { true },
            setOf("session"), LiveTrackApplicability("disabled", "disabled"), null, null, role = "sender")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val holder = Thread {
            synchronized(recorder) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }.apply { start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            TelemetryRegistry.endLiveSender(recorder, 930, finished::countDown)
            assertEquals(1L, finished.count)
        } finally {
            release.countDown()
            holder.join(2000)
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
        assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
            it.getJSONObject("data").optBoolean("final") })
        source.cleanup()
    }

    @Test fun retiredSenderTailExpiresWithoutDelivering() {
        val now = java.util.concurrent.atomic.AtomicLong(100)
        TelemetryRegistry.tailClock = now::get
        val recorder = DiagnosticRecorder { 100L }
        recorder.sessionStarted("sender", 932)
        val sender = SenderTelemetrySession(false, {})
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("disabled", "disabled")) { null }
        TelemetryRegistry.beginSender(932, sender)
        try {
            listener(recorder).use { server ->
                client(server).use { socket ->
                    command(socket, "HELLO")
                    command(socket, "LIVE_INSPECT")
                    // The listener's post-write fence must complete before retiring the session.
                    command(socket, "PING")
                    val handle = checkNotNull(TelemetryRegistry.liveSession { true })
                    recorder.sessionEnded("sender", 932)
                    TelemetryRegistry.end("sender", sender)
                    assertTrue(handle.retired())
                    now.addAndGet(10_000_000_000L)
                    assertTrue(handle.expired())
                    assertFalse(handle.current())
                    val response = command(socket, "LIVE_RECORD_FETCH", JSONObject()
                        .put("session", "932").put("role", "sender").put("afterSeq", "0")
                        .put("sequence", JSONObject.NULL).put("offset", 0))
                    assertEquals("TAIL_TIMEOUT", response.getJSONObject("error").getString("code"))
                }
            }
        } finally {
            sender.finish()
            TelemetryRegistry.tailClock = System::nanoTime
        }
    }

    @Test fun liveEndpointDrainsRetiredSenderAndReportsMissingReceiverTail() {
        val now = java.util.concurrent.atomic.AtomicLong(10L)
        val recorder = DiagnosticRecorder { now.get() }
        recorder.sessionStarted("sender", 931)
        val sender = SenderTelemetrySession(true, {}, clock = now::get,
            storageExecutor = java.util.concurrent.Executor { it.run() })
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled")) { null }
        TelemetryRegistry.beginSender(931, sender)
        try {
            listener(recorder).use { server ->
                client(server).use { socket ->
                    command(socket, "HELLO")
                    command(socket, "LIVE_INSPECT")
                    fun fetch(role: String, after: Long, seq: Long? = null, offset: Int = 0) =
                        command(socket, "LIVE_RECORD_FETCH", JSONObject().put("session", "931")
                            .put("role", role).put("afterSeq", after.toString())
                            .put("sequence", seq?.toString() ?: JSONObject.NULL).put("offset", offset))
                    fetch("sender", 0)
                    recorder.observe("sender", 931, DiagnosticKind.SESSION, DiagnosticStage.ENDED)
                    recorder.sessionEnded("sender", 931)
                    TelemetryRegistry.end("sender", sender)
                    sender.finish()
                    assertEquals("TAIL_TRUNCATED", fetch("receiver", 0).getJSONObject("error").getString("code"))
                    var after = 0L
                    var sequence: Long? = null
                    var offset = 0
                    var assembled = java.io.ByteArrayOutputStream()
                    val records = mutableListOf<JSONObject>()
                    repeat(64) {
                        val page = fetch("sender", after, sequence, offset).getJSONObject("result")
                        assertEquals("draining", page.getString("tailState"))
                        if (page.getString("status") == "ended") {
                            assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                                it.getJSONObject("data").optBoolean("final") })
                            assertTrue(records.any { it.optString("kind") == "diagnostic_stopped" })
                            return@use
                        }
                        val chunk = LiveDiagnosticChunks.parse(page.getJSONObject("chunk"))
                        sequence = chunk.sequence
                        assembled.write(chunk.bytes)
                        offset += chunk.bytes.size
                        if (offset == chunk.total) {
                            records.add(JSONObject(assembled.toString("UTF-8")))
                            after = chunk.sequence
                            sequence = null
                            offset = 0
                            assembled = java.io.ByteArrayOutputStream()
                        }
                    }
                    fail("Sender tail did not end")
                }
            }
        } finally {
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun modeRetirementBeforeWriteReturnsErrorAndPreservesTail() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("sender", 928)
        val sender = SenderTelemetrySession(true, {})
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled")) { null }
        TelemetryRegistry.beginSender(928, sender)
        val protocol = DiagnosticProtocol(recorder)
        fun request(id: String, op: String, args: JSONObject = JSONObject()) =
            protocol.handle(JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args)
                .toString().toByteArray())
        val fetchArgs = JSONObject().put("session", "928").put("role", "sender").put("afterSeq", "0")
            .put("sequence", JSONObject.NULL).put("offset", 0)
        val modeArgs = JSONObject().put("session", "928").put("sequence", "1")
            .put("track", 1).put("cut", "NORMAL")
        try {
            request("a", "HELLO")
            request("b", "LIVE_INSPECT")
            assertTrue(request("c", "LIVE_RECORD_FETCH", fetchArgs).getBoolean("ok"))
            val response = request("d", "LIVE_SET_MODE", modeArgs)
            assertTrue(response.getBoolean("ok"))
            recorder.sessionEnded("sender", 928)
            TelemetryRegistry.end("sender", sender)
            sender.finish()
            assertTrue(protocol.beforeWrite(response))
            assertEquals("SESSION_ENDED", response.getJSONObject("error").getString("code"))
            assertEquals("SESSION_ENDED", request("e", "LIVE_SET_MODE", modeArgs)
                .getJSONObject("error").getString("code"))
            val tail = request("f", "LIVE_RECORD_FETCH", fetchArgs)
            assertTrue(tail.getBoolean("ok"))
            assertEquals("draining", tail.getJSONObject("result").getString("tailState"))
            assertTrue(protocol.beforeWrite(tail))
        } finally {
            protocol.closeLiveRecords()
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun queuedRetiredTailIsFencedBeforeWriteOnReplacementOrCancellation() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("sender", 929)
        val sender = SenderTelemetrySession(true, {})
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("disabled", "disabled")) { null }
        TelemetryRegistry.beginSender(929, sender)
        val permitted = AtomicBoolean(true)
        val protocol = DiagnosticProtocol(recorder, livePermitted = permitted::get)
        fun request(id: String, op: String, args: JSONObject = JSONObject()) =
            protocol.handle(JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args)
                .toString().toByteArray())
        val args = JSONObject().put("session", "929").put("role", "sender").put("afterSeq", "0")
            .put("sequence", JSONObject.NULL).put("offset", 0)
        try {
            request("a", "HELLO")
            request("b", "LIVE_INSPECT")
            request("c", "LIVE_RECORD_FETCH", args)
            recorder.sessionEnded("sender", 929)
            TelemetryRegistry.end("sender", sender)
            sender.finish()
            val response = request("d", "LIVE_RECORD_FETCH", args)
            assertTrue(response.getBoolean("ok"))
            assertTrue(protocol.beforeWrite(response))
            permitted.set(false)
            assertFalse(protocol.beforeWrite(response))
            permitted.set(true)
            TelemetryRegistry.fenceForNewSender()
            assertFalse(protocol.beforeWrite(response))
        } finally {
            protocol.closeLiveRecords()
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun liveRecordEndpointProxiesAdmittedReceiverAndOwnSenderRecords() {
        val now = java.util.concurrent.atomic.AtomicLong(10L)
        val senderRecorder = DiagnosticRecorder { now.get() }
        val receiverRecorder = DiagnosticRecorder { now.get() }
        senderRecorder.sessionStarted("sender", 934)
        receiverRecorder.sessionStarted("receiver", 934)
        val active = AtomicBoolean(true)
        val received = java.util.concurrent.LinkedBlockingQueue<Unit>()
        val stopped = CountDownLatch(1)
        val sender = SenderTelemetrySession(true, {}, clock = now::get,
            storageExecutor = java.util.concurrent.Executor { it.run() })
        lateinit var receiver: ReceiverLiveDiagnosticBridge
        receiver = ReceiverLiveDiagnosticBridge(active::get, {
            AdmittedLiveDiagnosticSource.attach(receiverRecorder, 934, active::get,
                setOf("session", "video.progress"), LiveTrackApplicability("enabled", "disabled"), null, null)
                .also {
                    receiverRecorder.observe("receiver", 934, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                    receiverRecorder.video("receiver", 934, 1, DiagnosticVideoStage.DECODED, 10)
                    now.addAndGet(5_000_000_000L)
                }
        }, { frame, fence ->
            if (fence() && sender.acceptLiveDiagnostics(frame)) received.offer(Unit)
        })
        sender.configureLiveDiagnostics({ frame ->
            when (frame.getString("state")) {
                "live-diagnostic-request" -> receiver.request(frame)
                "live-diagnostic-stop" -> if (receiver.matchesRun(frame.optString("run"))) {
                    receiver.close()
                    stopped.countDown()
                }
            }
        }, LiveTrackApplicability("enabled", "disabled")) { null }
        TelemetryRegistry.beginSender(934, sender)
        try {
            listener(senderRecorder).use { server ->
                client(server).use { socket ->
                    command(socket, "HELLO")
                    command(socket, "LIVE_INSPECT")
                    fun fetch(role: String, after: String = "0") = command(socket, "LIVE_RECORD_FETCH",
                        JSONObject().put("session", "934").put("role", role).put("afterSeq", after)
                            .put("sequence", JSONObject.NULL).put("offset", 0))
                    assertEquals("pending", fetch("sender").getJSONObject("result").getString("status"))
                    senderRecorder.observe("sender", 934, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                    senderRecorder.video("sender", 934, 1, DiagnosticVideoStage.WRITTEN, 1)
                    now.addAndGet(5_000_000_000L)
                    val local = fetch("sender").getJSONObject("result")
                    assertEquals("available", local.getString("status"))
                    val localChunk = LiveDiagnosticChunks.parse(local.getJSONObject("chunk"))
                    assertEquals("sender", JSONObject(String(localChunk.bytes)).getString("role"))
                    assertEquals("pending", fetch("receiver").getJSONObject("result").getString("status"))
                    assertNotNull(received.poll(2, TimeUnit.SECONDS))
                    val proxied = fetch("receiver").getJSONObject("result")
                    assertEquals("available", proxied.getString("status"))
                    val remoteChunk = LiveDiagnosticChunks.parse(proxied.getJSONObject("chunk"))
                    val record = JSONObject(String(remoteChunk.bytes))
                    assertEquals("receiver", record.getString("role"))
                    assertEquals("SESSION", record.getString("kind"))
                    assertEquals("failed", record.getJSONObject("data").getString("stage"))
                }
                assertTrue(stopped.await(2, TimeUnit.SECONDS))
            }
        } finally {
            active.set(false)
            receiver.close()
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun pythonLiveRecordsCollectsActualSenderAndReceiverSources() {
        val now = java.util.concurrent.atomic.AtomicLong(10L)
        val senderRecorder = DiagnosticRecorder { now.get() }
        val receiverRecorder = DiagnosticRecorder { now.get() }
        val active = AtomicBoolean(true)
        val sender = SenderTelemetrySession(true, {}, clock = now::get,
            storageExecutor = java.util.concurrent.Executor { it.run() })
        val preparedReceiver = receiverRecorder.prepareLiveReceiver(AtomicBoolean(true))
        val receiver = ReceiverLiveDiagnosticBridge(active::get, {
            AdmittedLiveDiagnosticSource.adoptReceiver(receiverRecorder, 936, preparedReceiver, active::get)
                .also {
                    receiverRecorder.observe("receiver", 936, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                    receiverRecorder.video("receiver", 936, 1, DiagnosticVideoStage.DECODED, 10)
                    now.addAndGet(5_000_000_000L)
                }
        }, { frame, fence -> if (fence()) sender.acceptLiveDiagnostics(frame) },
            initialFence = { preparedReceiver.owner.set(false) },
            initialCleanup = { receiverRecorder.retireLiveCapture(preparedReceiver.capture.id, preparedReceiver.owner) })
        val injected = AtomicBoolean()
        sender.configureLiveDiagnostics({ frame ->
            when (frame.getString("state")) {
                "live-diagnostic-request" -> {
                    if (injected.compareAndSet(false, true)) {
                        senderRecorder.observe("sender", 936, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                        senderRecorder.video("sender", 936, 1, DiagnosticVideoStage.WRITTEN, 1)
                    }
                    receiver.request(frame)
                }
                "live-diagnostic-stop" -> if (receiver.matchesRun(frame.optString("run"))) receiver.close()
            }
        }, LiveTrackApplicability("enabled", "enabled"), startCoverage = "prearmed") { null }
        try {
            listener(senderRecorder).use { server ->
                val python = System.getenv("DIAGNOSTIC_TEST_PYTHON") ?: "python"
                val collector = File("..", "tools${File.separator}collect-diagnostics.py").absoluteFile
                val process = ProcessBuilder(python, "-B", collector.path, "--live-records", "--lan",
                    "--sender", server.endpoint, "--duration", "4").start()
                val reader = Executors.newSingleThreadExecutor()
                try {
                    val waiting = CountDownLatch(1)
                    val output = reader.submit<List<String>> {
                        process.inputStream.bufferedReader().lineSequence().map {
                            if (JSONObject(it).optString("type") == "live-records-waiting") waiting.countDown()
                            it
                        }.toList()
                    }
                    assertTrue("Python collector did not start waiting", waiting.await(5, TimeUnit.SECONDS))
                    senderRecorder.sessionStarted("sender", 936)
                    senderRecorder.observe("sender", 936, DiagnosticKind.SESSION, DiagnosticStage.ADMITTED)
                    senderRecorder.senderAudioRead(936, 3840)
                    assertTrue(receiverRecorder.bindPreparedReceiver(preparedReceiver, 936,
                        LiveTrackApplicability("enabled", "disabled"), null, null))
                    receiver.startInitialLease()
                    receiverRecorder.observe("receiver", 936, DiagnosticKind.SESSION, DiagnosticStage.ADMITTED)
                    sender.bindLivePrearm(checkNotNull(senderRecorder.senderPrearm(936)))
                    TelemetryRegistry.beginSender(936, sender)
                    assertTrue("Python live collector did not finish", process.waitFor(12, TimeUnit.SECONDS))
                    val stdout = output.get(2, TimeUnit.SECONDS)
                    val stderr = process.errorStream.bufferedReader().readText()
                    assertEquals(stderr, 0, process.exitValue())
                    val events = stdout.map(::JSONObject).filter { it.optString("type") == "live-record" }
                    assertTrue(stdout.map(::JSONObject).any {
                        it.optString("type") == "live-record-source" && it.optString("role") == "receiver" &&
                            it.optString("startCoverage") == "prearmed"
                    })
                    for (role in listOf("sender", "receiver")) {
                        val kinds = events.filter { it.getString("role") == role }
                            .map { it.getJSONObject("record").getString("kind") }
                        assertTrue("$role SESSION missing: $kinds", "SESSION" in kinds)
                        assertTrue("$role LIVE_SUMMARY missing: $kinds", "LIVE_SUMMARY" in kinds)
                    }
                    val senderEvents = events.filter { it.getString("role") == "sender" }
                    assertTrue(events.filter { it.getString("role") == "receiver" }.any {
                        it.getJSONObject("record").let { record -> record.getString("kind") == "SESSION" &&
                            record.getJSONObject("data").optString("stage") == "admitted" }
                    })
                    assertTrue(senderEvents.any { it.getJSONObject("record").let { record ->
                        record.getString("kind") == "SESSION" &&
                            record.getJSONObject("data").optString("stage") == "admitted"
                    } })
                    assertTrue(senderEvents.any { it.getJSONObject("record").let { record ->
                        record.getString("kind") == "LIVE_SUMMARY" &&
                            record.getJSONObject("data").optJSONObject("senderAudio")?.optString("frames") == "960"
                    } })
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                    reader.shutdownNow()
                }
            }
        } finally {
            active.set(false)
            receiver.close()
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun liveTelemetryEndpointServesBoundedSenderAndReceiverData() {
        val worker = object : java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            lateinit var tick: Runnable
            override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long,
                                                unit: TimeUnit): java.util.concurrent.ScheduledFuture<*> {
                tick = command
                return super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS)
            }
        }
        val sender = SenderTelemetrySession(true, {}, worker = worker,
            storageExecutor = java.util.concurrent.Executor { it.run() })
        TelemetryRegistry.beginSender(932, sender)
        try {
            worker.submit(worker.tick).get(2, TimeUnit.SECONDS)
            val peer = SessionTelemetryCollector { 1 }
            assertTrue(sender.acceptPeer(peer.publish()))
            assertTrue(sender.acceptPeer(peer.publish()))
            listener(DiagnosticRecorder()).use { server ->
                client(server).use { socket ->
                    assertEquals(1, command(socket, "HELLO").getJSONObject("result").getInt("liveTelemetry"))
                    val inspect = command(socket, "LIVE_INSPECT").getJSONObject("result")
                    assertEquals("932", inspect.getString("session"))
                    assertFalse(inspect.getJSONObject("coverage").getBoolean("liveSummaryV1"))
                    fun fetch(role: String, after: String) = command(socket, "LIVE_FETCH",
                        JSONObject().put("session", "932").put("role", role).put("afterSeq", after))
                        .getJSONObject("result")
                    assertEquals("1", fetch("sender", "0").getJSONObject("batch").getString("seq"))
                    val received = fetch("receiver", "1")
                    assertEquals("2", received.getJSONObject("batch").getString("seq"))
                    assertEquals("0", received.getString("sequenceGap"))
                    assertEquals("pending", fetch("receiver", "2").getString("status"))
                }
            }
        } finally {
            TelemetryRegistry.end("sender", sender)
            sender.finish()
            worker.shutdown()
        }
    }

    @Test fun liveTelemetryResponseIsFencedOnOwnerReplacementAndPermissionLoss() {
        val allowed = AtomicBoolean(true)
        val first = SenderTelemetrySession(true, {})
        val second = SenderTelemetrySession(false, {})
        TelemetryRegistry.beginSender(933, first)
        try {
            val protocol = DiagnosticProtocol(DiagnosticRecorder(), livePermitted = allowed::get)
            fun request(id: String, op: String) = protocol.handle(JSONObject().put("v", 2)
                .put("id", id).put("op", op).put("args", JSONObject()).toString().toByteArray())
            request("r1", "HELLO")
            val response = request("r2", "LIVE_INSPECT")
            assertTrue(protocol.beforeWrite(response))
            allowed.set(false)
            assertFalse(protocol.beforeWrite(response))
            allowed.set(true)
            TelemetryRegistry.beginSender(933, second)
            assertFalse(protocol.beforeWrite(response))
            val unsupported = request("r3", "LIVE_INSPECT").getJSONObject("result")
            assertEquals("unsupported", unsupported.getString("receiver"))
        } finally {
            TelemetryRegistry.end("sender", first)
            TelemetryRegistry.end("sender", second)
            first.finish()
            second.finish()
        }
    }

    @Test fun unexpectedConnectionIncludesShutdownDiagnostics() {
        val before = diagnosticAcceptThreads()
        listener(DiagnosticRecorder()).use { server ->
            val diagnostics = ShutdownDiagnostics(server, before)
            val port = checkNotNull(server.discovery).port
            Socket().use { probe ->
                val address = InetAddress.getLoopbackAddress()
                probe.reserveDistinctSource(address, port)
                val failure = assertThrows(AssertionError::class.java) {
                    probe.assertConnectionRefused(address, port, diagnostics)
                }
                val detail = failure.cause?.message.orEmpty()
                assertTrue(detail, detail.contains("listeners="))
                assertTrue(detail, detail.contains("closed=false"))
                assertTrue(detail, detail.contains("acceptCandidates="))
                assertTrue(detail, detail.contains("alive=true"))
                assertTrue(detail, detail.contains("linuxSockets="))
                assertTrue(detail, detail.contains("selfFdMatches="))
            }
        }
    }

    @Test fun linuxSocketDiagnosticFiltersAndRedactsProcRows() {
        val listen = "0: 0100007F:A0BD 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 42"
        val peer = "1: 0100007F:C0AD 0100007F:A0BD 01 00000000:00000000 00:00000000 00000000 1000 0 43"
        val unrelated = "2: 0100007F:FFFF 0100007F:EEEE 01 00000000:00000000 00:00000000 00000000 1000 0 44"
        assertEquals("tcp:destination:state=0A:inode=42" to "42",
            linuxSocketEntry(listen, "tcp", 41149, 49325))
        assertEquals("tcp:probe:state=01:inode=43" to "43",
            linuxSocketEntry(peer, "tcp", 41149, 49325))
        assertNull(linuxSocketEntry(unrelated, "tcp", 41149, 49325))
        assertNull(linuxSocketEntry("malformed", "tcp", 41149, 49325))
    }

    @Test fun duplicateAndRateLimitErrorsAreBudgetedOnWireAndReleaseCollector() {
        val closed = CountDownLatch(1)
        DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            collectorClosed = { closed.countDown() }, protocolClock = { 1_000_000_000L }).use { server ->
            client(server).use { first ->
                val request = JSONObject().put("v", 2).put("id", "same").put("op", "HELLO")
                    .put("args", JSONObject()).toString() + "\n"
                var bytes = 0
                var count = 0
                var duplicate = 0
                var limited = 0
                while (true) {
                    first.outputStream.write(request.toByteArray(Charsets.UTF_8))
                    first.outputStream.flush()
                    val line = DiagnosticProtocol.readLine(first.inputStream) ?: break
                    bytes += line.size + 1
                    count++
                    val response = JSONObject(String(line, Charsets.UTF_8))
                    if (!response.getBoolean("ok")) when (response.getJSONObject("error").getString("code")) {
                        "DUPLICATE_ID" -> duplicate++
                        "RATE_LIMITED" -> limited++
                        else -> fail("unexpected diagnostic error")
                    }
                }
                assertEquals(19, duplicate)
                assertTrue(limited > 0)
                assertTrue(count <= 256)
                assertTrue(bytes <= 128 * 1024)
            }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            client(server).use { next -> assertTrue(command(next, "HELLO").getBoolean("ok")) }
        }
    }

    @Test fun pythonCollectorPersistsBootstrapAndFinalStatusFromJvmListener() {
        val recorder = DiagnosticRecorder()
        val registry = DiagnosticArmRegistry(recorder)
        val python = System.getenv("DIAGNOSTIC_TEST_PYTHON") ?: "python"
        val output = File("build", "paired-python-${java.util.UUID.randomUUID()}")
        val collector = File("..", "tools${File.separator}collect-diagnostics.py").absoluteFile
        val reader = Executors.newSingleThreadExecutor()
        try {
            DiagnosticListener(recorder, DiagnosticIdentity(InetAddress.getLoopbackAddress()),
                armRegistry = registry).use { server ->
                val process = ProcessBuilder(python, "-B", collector.path, "--lan", "--sender", server.endpoint,
                    "--sender-flags", "session", "--receiver-flags", "session", "--duration", "10",
                    "--output", output.absolutePath).redirectErrorStream(true).start()
                try {
                    val lines = process.inputStream.bufferedReader()
                    val collectorOutput = StringBuilder()
                    val armed = reader.submit<Boolean> {
                        while (true) {
                            val line = lines.readLine() ?: return@submit false
                            if (collectorOutput.length < 16_384) collectorOutput.appendLine(line)
                            if (line.contains("Capture armed")) return@submit true
                        }
                        @Suppress("UNREACHABLE_CODE") false
                    }
                    val didArm = armed.get(8, TimeUnit.SECONDS)
                    assertTrue("Python collector did not arm: $collectorOutput", didArm)
                    val claim = checkNotNull(registry.claim(77))
                    val stages = JSONArray()
                    org.screencopy.receiver.protocol.DiagnosticProxyNegotiation.stages.forEachIndexed { index, stage ->
                        stages.put(JSONObject().put("stage", stage).put("monoNs", "$index"))
                    }
                    val bootstrap = JSONObject().put("session", "77").put("pairId", claim.pairId)
                        .put("captureId", "receiver").put("clockId", "receiver-clock").put("complete", true)
                        .put("loss", false).put("stages", stages)
                    val intake = DiagnosticProxyIntake("77", claim.pairId, "receiver", "receiver-clock",
                        false, bootstrap)
                    registry.covered(claim, intake, "receiver", "receiver-clock")
                    val record = JSONObject().put("captureId", "receiver").put("seq", "1").put("monoNs", "1")
                        .put("kind", "SESSION").put("role", "receiver").put("session", "77")
                        .put("data", JSONObject().put("stage", "relayed"))
                    assertTrue(intake.record(record, 256))
                    intake.consume()
                    val outcome = JSONObject().put("reason", "receiver_retired_stop").put("endedNs", "2")
                        .put("mediaRetirement", "succeeded").put("ownershipCleanup", "unknown")
                        .put("tailTruncated", false).put("captureEnd", JSONObject().put("atNs", "2")
                            .put("reason", "receiver_retired_stop").put("complete", true).put("truncated", false))
                    intake.terminal(JSONObject(outcome.toString()), true, outcome.toString())
                    intake.consume()
                    registry.receiverEnded(claim, true)
                    claim.senderFinished.set(true)
                    registry.senderEnded(claim)
                    assertTrue("Python collector did not finish", process.waitFor(10, TimeUnit.SECONDS))
                    assertEquals(lines.readText(), 0, process.exitValue())
                    val evidence = File(output, "paired.jsonl").readLines().map { JSONObject(it) }
                    assertTrue(evidence.any { it.getString("type") == "event" &&
                        it.getJSONObject("value").optString("role") == "receiver" })
                    val statuses = evidence.filter { it.getString("type") == "status" }
                    assertTrue(statuses.any { it.getJSONObject("value").getJSONObject("bootstrap")
                        .getJSONArray("stages").length() == 8 })
                    assertEquals("receiver_retired_stop", statuses.last().getJSONObject("value")
                        .getJSONObject("receiverRole").getJSONObject("outcome").getString("reason"))
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
        } finally {
            reader.shutdownNow()
            output.deleteRecursively()
        }
    }

    @Test fun plainTcpHelloExposesCapabilitiesButCollectsOnlyAfterStartAndEndFreezes() {
        val recorder = DiagnosticRecorder()
        listener(recorder).use { server ->
            client(server).use { client ->
                val hello = command(client, "HELLO").getJSONObject("result")
                assertEquals("lan", hello.getString("access"))
                assertEquals(recorder.clockId, hello.getString("clockId"))
                assertTrue(hello.has("senderFlags"))
                assertTrue(hello.has("receiverFlags"))
                assertFalse(hello.toString().contains("secret"))
                assertFalse(hello.toString().contains("fingerprint"))
                assertFalse(recorder.collecting)
                val connections = command(client, "CONNECTIONS").getJSONObject("result")
                assertEquals("idle", connections.getString("state"))
                assertFalse(connections.has("host"))
                assertFalse(recorder.collecting)
                val id = start(client)
                assertTrue(recorder.collecting)
                command(client, "END", JSONObject().put("pairId", id))
                assertFalse(recorder.collecting)
                assertEquals("frozen", command(client, "STATUS").getJSONObject("result").getString("state"))
                assertTrue(command(client, "END", JSONObject().put("pairId", id)).getBoolean("ok"))
            }
        }
    }

    @Test fun addressSpecificHintsAndHelloMatchTheActualBoundSocket() {
        val address = InetAddress.getByName("127.0.0.2")
        DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(address)).use { server ->
            assertNull(server.discoveryFor(InetAddress.getByName("127.0.0.1")))
            assertNull(server.discoveryFor(InetAddress.getByName("::1")))
            val port = checkNotNull(server.discoveryFor(address)).port
            Socket(address, port).use { client ->
                client.soTimeout = 3000
                val hello = command(client, "HELLO").getJSONObject("result")
                assertEquals(1, hello.getInt("pairedNextCast"))
                assertEquals(2, checkNotNull(server.discoveryFor(address)).version)
            }
        }
    }

    @Test fun stateBeforeHelloAndLegacyAuthAreRejectedWithoutStateDisclosure() {
        listener(DiagnosticRecorder()).use { server ->
            client(server).use { client ->
                val response = command(client, "STATUS")
                assertEquals("HELLO_REQUIRED", response.getJSONObject("error").getString("code"))
                assertFalse(response.has("result"))
                assertEquals(-1, client.inputStream.read())
            }
            client(server).use { client ->
                command(client, "HELLO")
                assertEquals("UNKNOWN_OPERATION", command(client, "AUTH").getJSONObject("error").getString("code"))
            }
        }
    }

    @Test fun onlyOneHelloClientCanOwnDiagnosticCommands() {
        listener(DiagnosticRecorder()).use { server ->
            client(server).use { first ->
                assertTrue(command(first, "HELLO").getBoolean("ok"))
                client(server).use { second ->
                    assertEquals("BUSY", command(second, "HELLO").getJSONObject("error").getString("code"))
                }
                assertTrue(command(first, "PING").getBoolean("ok"))
            }
        }
    }

    @Test fun helloDeadlineClosesIdlePlainTcpClient() {
        listener(DiagnosticRecorder()).use { server ->
            client(server).use { assertEquals(-1, it.inputStream.read()) }
        }
    }

    @Test fun onlyTwoPendingHelloConnectionsAreAdmitted() {
        listener(DiagnosticRecorder()).use { server ->
            client(server).use { first ->
                client(server).use { second ->
                    client(server).use { third ->
                        assertEquals(-1, third.inputStream.read())
                        assertTrue(command(first, "HELLO").getBoolean("ok"))
                        assertEquals("BUSY", command(second, "HELLO").getJSONObject("error").getString("code"))
                    }
                }
            }
        }
    }

    @Test fun discoverySnapshotsReflectPermissionRevokeCloseAndNeverStartRecording() {
        val allowed = AtomicBoolean(true)
        val recorder = DiagnosticRecorder()
        DiagnosticListener(recorder, DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            accessAllowed = allowed::get).use { server ->
            val hint = checkNotNull(server.discovery)
            assertEquals(server.endpoint.substringAfterLast(':').toInt(), hint.port)
            assertEquals(setOf("version", "port", "access"), hint.json().keys().asSequence().toSet())
            assertEquals("lan", hint.json().getString("access"))
            assertFalse(recorder.collecting)
            allowed.set(false)
            assertNull(server.discovery)
            server.revokeNetwork()
            assertNull(server.discovery)
        }
        assertNull(DiagnosticAccess.discovery)
        assertFalse(DiagnosticAccess.enabled)
        assertTrue(DiagnosticAccess.warning.contains("LAN or VPN"))
        assertTrue(DiagnosticAccess.warning.contains("unencrypted and unauthenticated"))
    }

    @Test fun concurrentDiscoveryAndCloseCannotThrowOrReturnInvalidPort() {
        val server = listener(DiagnosticRecorder())
        val start = CountDownLatch(1)
        val reader = Executors.newSingleThreadExecutor()
        try {
            val completed = reader.submit {
                start.await()
                repeat(10000) { server.discovery?.let { assertTrue(it.port in 1..65535) } }
            }
            start.countDown()
            server.close()
            completed.get(2, TimeUnit.SECONDS)
            assertNull(server.discovery)
        } finally { server.close(); reader.shutdownNow() }
    }

    @Test fun concurrentRevokeWaitsForAllNetworkResourcesToClose() {
        concurrentShutdownWaitsForNetworkCleanup(close = false)
    }

    @Test fun concurrentCloseWaitsForAllNetworkResourcesToClose() {
        concurrentShutdownWaitsForNetworkCleanup(close = true)
    }

    @Test fun concurrentRevokersWaitForAcceptOwnershipWithoutHoldingAdmissionLock() {
        val accepting = DeferredAcceptServer()
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 3000)
        val callers = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(2)
        try {
            assertTrue(accepting.entered.await(3, TimeUnit.SECONDS))
            val first = callers.submit { started.countDown(); server.revokeNetwork() }
            val second = callers.submit { started.countDown(); server.close() }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(accepting.closed.await(3, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { first.get(200, TimeUnit.MILLISECONDS) }
            assertThrows(java.util.concurrent.TimeoutException::class.java) { second.get(200, TimeUnit.MILLISECONDS) }
            Socket().use { socket ->
                server.admit(socket)
                assertTrue(socket.isClosed)
            }
            accepting.release.countDown()
            first.get(3, TimeUnit.SECONDS)
            second.get(3, TimeUnit.SECONDS)
        } finally {
            accepting.release.countDown()
            callers.shutdownNow()
            server.close()
        }
    }

    @Test fun revocationClosesSocketBetweenAcceptAndAdmission() {
        val transport = Socket()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val accepting = object : ServerSocket() {
            override fun accept(): Socket {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                return transport
            }
        }
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 3000)
        val lockField = DiagnosticListener::class.java.getDeclaredField("acceptLock").apply { isAccessible = true }
        val pendingField = DiagnosticListener::class.java.getDeclaredField("pendingAdmission").apply { isAccessible = true }
        val lock = checkNotNull(lockField.get(server))
        val pending = pendingField.get(server) as Set<*>
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            synchronized(server) {
                release.countDown()
                synchronized(lock) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (!pending.contains(transport)) {
                        val remaining = deadline - System.nanoTime()
                        check(remaining > 0) { "Accepted socket was not tracked" }
                        TimeUnit.NANOSECONDS.timedWait(lock, remaining)
                    }
                }
                server.initiateNetworkRevocation()
                assertTrue(transport.isClosed)
            }
            server.awaitNetworkRevocation()
        } finally {
            release.countDown()
            server.close()
        }
    }

    @Test fun acceptFailureReleasesOwnershipBeforeRevocationCallback() {
        val accepting = DeferredAcceptServer()
        val called = CountDownLatch(1)
        val owner = AtomicReference<DiagnosticListener>()
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            accessRevoked = { owner.get().revokeNetwork(); called.countDown() },
            listenerFactory = { accepting })
        owner.set(server)
        try {
            assertTrue(accepting.entered.await(3, TimeUnit.SECONDS))
            accepting.release.countDown()
            assertTrue(called.await(3, TimeUnit.SECONDS))
            assertNull(server.discovery)
        } finally {
            accepting.release.countDown()
            server.close()
        }
    }

    @Test fun acceptShutdownTimeoutIsReportedAndCanCompleteLater() {
        val accepting = DeferredAcceptServer()
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 500)
        try {
            assertTrue(accepting.entered.await(3, TimeUnit.SECONDS))
            val failure = assertThrows(IllegalStateException::class.java) { server.revokeNetwork() }
            assertTrue(failure.message.orEmpty().contains("timed out"))
            assertNull(server.discovery)
            accepting.release.countDown()
            server.revokeNetwork()
        } finally {
            accepting.release.countDown()
            server.close()
        }
    }

    @Test fun concurrentExecutorRevokersPreserveInterruptsUntilAcceptExits() {
        val accepting = DeferredAcceptServer()
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 3000)
        val workersField = DiagnosticListener::class.java.getDeclaredField("workers").apply { isAccessible = true }
        val timerField = DiagnosticListener::class.java.getDeclaredField("timer").apply { isAccessible = true }
        val workers = workersField.get(server) as ExecutorService
        val timer = timerField.get(server) as ExecutorService
        val calling = CountDownLatch(2)
        val timerThread = AtomicReference<Thread>()
        try {
            assertTrue(accepting.entered.await(3, TimeUnit.SECONDS))
            val workerResult = workers.submit<Boolean> {
                Thread.currentThread().interrupt()
                calling.countDown()
                server.revokeNetwork()
                Thread.currentThread().isInterrupted
            }
            val timerResult = timer.submit<Boolean> {
                timerThread.set(Thread.currentThread())
                calling.countDown()
                server.revokeNetwork()
                Thread.currentThread().isInterrupted
            }
            assertTrue(calling.await(3, TimeUnit.SECONDS))
            assertTrue(accepting.closed.await(3, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                workerResult.get(200, TimeUnit.MILLISECONDS)
            }
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                timerResult.get(200, TimeUnit.MILLISECONDS)
            }
            assertEquals(Thread.State.TIMED_WAITING, timerThread.get().state)
            timerThread.get().interrupt()
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                timerResult.get(200, TimeUnit.MILLISECONDS)
            }
            accepting.release.countDown()
            assertTrue(workerResult.get(3, TimeUnit.SECONDS))
            assertTrue(timerResult.get(3, TimeUnit.SECONDS))
        } finally {
            accepting.release.countDown()
            server.close()
        }
    }

    @Test fun interruptedRevocationStillTimesOutAndRestoresInterrupt() {
        val accepting = DeferredAcceptServer()
        val server = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 500)
        val caller = Executors.newSingleThreadExecutor()
        try {
            assertTrue(accepting.entered.await(3, TimeUnit.SECONDS))
            val result = caller.submit<Boolean> {
                Thread.currentThread().interrupt()
                val failure = assertThrows(IllegalStateException::class.java) { server.revokeNetwork() }
                failure.message.orEmpty().contains("timed out") && Thread.currentThread().isInterrupted
            }
            assertTrue(result.get(3, TimeUnit.SECONDS))
            accepting.release.countDown()
            server.revokeNetwork()
        } finally {
            accepting.release.countDown()
            caller.shutdownNow()
            server.close()
        }
    }

    @Test fun revocationWaitsForSocketAdmissionAndClosesIt() {
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calling = CountDownLatch(1)
        val socket = object : Socket() {
            override fun hashCode(): Int {
                registering.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Admission was not released" }
                return System.identityHashCode(this)
            }
        }
        val server = listener(DiagnosticRecorder())
        val callers = Executors.newFixedThreadPool(2)
        try {
            val admission = callers.submit { server.admit(socket) }
            assertTrue(registering.await(3, TimeUnit.SECONDS))
            val revocation = callers.submit {
                calling.countDown()
                server.revokeNetwork()
            }
            assertTrue(calling.await(3, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                revocation.get(200, TimeUnit.MILLISECONDS)
            }
            release.countDown()
            admission.get(3, TimeUnit.SECONDS)
            revocation.get(3, TimeUnit.SECONDS)
            assertTrue(socket.isClosed)
            Socket().use {
                server.admit(it)
                assertTrue(it.isClosed)
            }
        } finally {
            release.countDown()
            callers.shutdownNow()
            server.close()
        }
    }

    @Test fun revocationClosesSocketWhenQueuedWorkerIsDiscarded() {
        val running = CountDownLatch(3)
        val release = CountDownLatch(1)
        val server = listener(DiagnosticRecorder())
        val field = DiagnosticListener::class.java.getDeclaredField("workers").apply { isAccessible = true }
        val workers = field.get(server) as ExecutorService
        try {
            repeat(3) {
                workers.execute {
                    running.countDown()
                    try { release.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
            }
            assertTrue(running.await(3, TimeUnit.SECONDS))
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { accepting ->
                Socket(InetAddress.getLoopbackAddress(), accepting.localPort).use { client ->
                    client.soTimeout = 3000
                    accepting.accept().use { accepted ->
                        server.admit(accepted)
                        server.revokeNetwork()
                        assertTrue(accepted.isClosed)
                        assertEquals(-1, client.inputStream.read())
                    }
                }
            }
        } finally {
            release.countDown()
            server.close()
        }
    }

    private fun concurrentShutdownWaitsForNetworkCleanup(close: Boolean) {
        val revoking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val registry = Mockito.mock(DiagnosticArmRegistry::class.java)
        Mockito.doAnswer {
            revoking.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Revocation was not released" }
            null
        }.`when`(registry).revoke()
        val first = InetAddress.getByName("127.0.0.1")
        val second = InetAddress.getByName("127.0.0.2")
        val identity = DiagnosticIdentity(first, endpoints = listOf(
            DiagnosticIdentity.Endpoint(first, false), DiagnosticIdentity.Endpoint(second, true)))
        val before = diagnosticAcceptThreads()
        val server = DiagnosticListener(DiagnosticRecorder(), identity,
            discoveryPort = 0, armRegistry = registry)
        val diagnostics = ShutdownDiagnostics(server, before)
        val callers = Executors.newFixedThreadPool(2)
        try {
            val port = checkNotNull(server.discovery).port
            Socket().use { firstProbe -> Socket().use { secondProbe ->
                firstProbe.reserveDistinctSource(first, port)
                secondProbe.reserveDistinctSource(second, port)
                client(server).use { collector ->
                    command(collector, "HELLO")
                    val owner = callers.submit { server.revokeNetwork() }
                    assertTrue(revoking.await(3, TimeUnit.SECONDS))
                    assertNull(server.discovery)
                    val calling = CountDownLatch(1)
                    val concurrent = callers.submit {
                        calling.countDown()
                        if (close) server.close() else server.revokeNetwork()
                    }
                    assertTrue(calling.await(3, TimeUnit.SECONDS))
                    assertThrows(java.util.concurrent.TimeoutException::class.java) {
                        concurrent.get(200, TimeUnit.MILLISECONDS)
                    }
                    release.countDown()
                    concurrent.get(3, TimeUnit.SECONDS)
                    owner.get(3, TimeUnit.SECONDS)
                    assertEquals(-1, collector.inputStream.read())
                    firstProbe.assertConnectionRefused(first, port, diagnostics)
                    secondProbe.assertConnectionRefused(second, port, diagnostics)
                    assertNull(server.endpointDiscoveryPort)
                    Mockito.verify(registry, Mockito.times(1)).revoke()
                    server.revokeNetwork()
                    Mockito.verify(registry, Mockito.times(1)).revoke()
                }
            } }
        } finally {
            release.countDown()
            callers.shutdown()
            try {
                assertTrue(callers.awaitTermination(3, TimeUnit.SECONDS))
            } finally { server.close() }
        }
    }

    @Test fun disconnectFreezesAndReconnectFetchesWithoutResuming() {
        val recorder = DiagnosticRecorder()
        val disconnected = CountDownLatch(1)
        listener(recorder) { disconnected.countDown() }.use { server ->
            val id = client(server).use { command(it, "HELLO"); start(it) }
            assertTrue(disconnected.await(3, TimeUnit.SECONDS))
            assertFalse(recorder.collecting)
            client(server).use { client ->
                command(client, "HELLO")
                assertEquals("frozen", command(client, "STATUS").getJSONObject("result").getString("state"))
                assertTrue(command(client, "FETCH", JSONObject().put("pairId", id)
                    .put("afterSenderSeq", "0").put("afterReceiverSeq", "0").put("limit", 32))
                    .getJSONObject("result").getJSONArray("records").length() >= 2)
                assertFalse(recorder.collecting)
            }
        }
    }

    @Test fun nonreadingClientCannotHoldCapturePastWriteDeadline() {
        val recorder = DiagnosticRecorder()
        val disconnected = CountDownLatch(1)
        val protocolTime = java.util.concurrent.atomic.AtomicLong()
        DiagnosticListener(recorder, DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            collectorClosed = { disconnected.countDown() },
            protocolClock = { protocolTime.getAndAdd(1_000_000_000L) }).use { server ->
            client(server).use { client ->
                command(client, "HELLO")
                start(client)
                val writer = Thread {
                    try {
                        repeat(4096) { index ->
                            client.outputStream.write("""{"v":2,"id":"flood$index","op":"STATUS","args":{}}""".toByteArray() + byteArrayOf(10))
                        }
                        client.outputStream.flush()
                    } catch (_: java.io.IOException) {}
                }.apply { start() }
                try {
                    assertTrue(disconnected.await(8, TimeUnit.SECONDS))
                    assertFalse(recorder.collecting)
                    assertEquals("slow_client", recorder.status().getString("endReason"))
                } finally { client.close(); writer.join(2000); assertFalse(writer.isAlive) }
            }
        }
    }

    @Test fun permissionLossRevokesWithoutActivityOrAnotherCommand() {
        val recorder = DiagnosticRecorder()
        val allowed = AtomicBoolean(true)
        val revoked = CountDownLatch(1)
        val owner = AtomicReference<DiagnosticListener>()
        DiagnosticListener(recorder, DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            accessAllowed = allowed::get, accessRevoked = {
                owner.get()?.revokeNetwork()
                revoked.countDown()
            }).use { server ->
            owner.set(server)
            client(server).use { client ->
                command(client, "HELLO")
                start(client)
                allowed.set(false)
                assertTrue(revoked.await(2, TimeUnit.SECONDS))
                assertFalse(recorder.collecting)
                assertNull(server.discovery)
                assertEquals("local_disabled", recorder.lastEndReason)
            }
        }
    }

    @Test fun oldVersionDoesNotAcquireTheCollectorSlot() {
        val recorder = DiagnosticRecorder()
        listener(recorder).use { server ->
            client(server).use { old ->
                old.outputStream.write("""{"v":1,"id":"old","op":"HELLO","args":{}}""".toByteArray() + byteArrayOf(10))
                val response = JSONObject(String(checkNotNull(DiagnosticProtocol.readLine(old.inputStream))))
                assertEquals("UNSUPPORTED_VERSION", response.getJSONObject("error").getString("code"))
                assertEquals(-1, old.inputStream.read())
            }
            client(server).use { current ->
                assertTrue(command(current, "HELLO").getBoolean("ok"))
                assertFalse(recorder.collecting)
            }
        }
    }
}
