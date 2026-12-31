package dev.redrain.cast

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Looper
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.Surface
import android.view.SurfaceHolder
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.Settings
import org.screencopy.receiver.ui.VideoPresentation
import org.screencopy.receiver.protocol.Type
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.net.InetAddress
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class MainActivityTest {
    private fun manualViews(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { manualViews(view.getChildAt(it)) } else emptyList()

    private fun manualNetwork(activity: MainActivity, id: Int, name: String): android.net.Network {
        val manager = shadowOf(activity.getSystemService(android.net.ConnectivityManager::class.java))
        val network = org.robolectric.shadows.ShadowNetwork.newInstance(id)
        val address = org.mockito.Mockito.mock(android.net.LinkAddress::class.java)
        org.mockito.Mockito.`when`(address.address).thenReturn(InetAddress.getByName("fe80::$id"))
        val properties = org.mockito.Mockito.mock(android.net.LinkProperties::class.java)
        org.mockito.Mockito.`when`(properties.interfaceName).thenReturn(name)
        org.mockito.Mockito.`when`(properties.linkAddresses).thenReturn(listOf(address))
        val capabilities = org.mockito.Mockito.mock(android.net.NetworkCapabilities::class.java)
        org.mockito.Mockito.`when`(capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true)
        manager.addNetwork(network, org.mockito.Mockito.mock(android.net.NetworkInfo::class.java))
        manager.setLinkProperties(network, properties)
        manager.setNetworkCapabilities(network, capabilities)
        return network
    }

    @Test fun manualZoneFreeLinkLocalReservesScopedNetworkBeforeConsent() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val manager = shadowOf(activity.getSystemService(android.net.ConnectivityManager::class.java))
        manager.clearAllNetworks()
        val network = manualNetwork(activity, 7, "sender-wifi")
        val local = org.mockito.Mockito.mock(java.net.NetworkInterface::class.java)
        org.mockito.Mockito.`when`(local.index).thenReturn(7)
        org.mockito.Mockito.`when`(local.isUp).thenReturn(true)
        org.mockito.Mockito.`when`(local.inetAddresses).thenAnswer {
            java.util.Collections.enumeration(listOf(InetAddress.getByName("fe80::7")))
        }
        org.robolectric.util.ReflectionHelpers.setField(activity, "settings",
            Settings().apply { video = false; audioCodec = "raw" })
        try {
            org.mockito.Mockito.mockStatic(java.net.NetworkInterface::class.java).use { interfaces ->
                interfaces.`when`<java.net.NetworkInterface> { java.net.NetworkInterface.getByName("sender-wifi") }.thenReturn(local)
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "manualConnect")
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                val fields = manualViews(dialog.window!!.decorView).filterIsInstance<android.widget.EditText>()
                fields[0].setText("fe80::1234")
                fields[1].setText("35191")
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertFalse(dialog.isShowing)
                val request = checkNotNull(CastState.requests.snapshot())
                assertEquals(network, request.target.network)
                assertEquals(7, (request.target.socketAddress().address as java.net.Inet6Address).scopeId)
                assertEquals(listOf(request.target), request.connectionCandidates)
                assertNull(request.target.selection)
                assertFalse(request.adopted)
            }
        } finally {
            CastState.requests.snapshot()?.let { CastState.requests.finish(it.id) }
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun manualLinkLocalAmbiguityKeepsEditableDialogWithLocalZoneChoices() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(activity.getSystemService(android.net.ConnectivityManager::class.java)).clearAllNetworks()
        manualNetwork(activity, 7, "sender-wifi")
        manualNetwork(activity, 12, "sender-ethernet")
        org.robolectric.util.ReflectionHelpers.setField(activity, "settings",
            Settings().apply { video = false; audioCodec = "raw" })
        try {
            org.mockito.Mockito.mockStatic(java.net.NetworkInterface::class.java).use { interfaces ->
                for ((name, index) in listOf("sender-wifi" to 7, "sender-ethernet" to 12)) {
                    val local = org.mockito.Mockito.mock(java.net.NetworkInterface::class.java)
                    org.mockito.Mockito.`when`(local.index).thenReturn(index)
                    org.mockito.Mockito.`when`(local.isUp).thenReturn(true)
                    org.mockito.Mockito.`when`(local.inetAddresses).thenAnswer {
                        java.util.Collections.enumeration(listOf(InetAddress.getByName("fe80::$index")))
                    }
                    interfaces.`when`<java.net.NetworkInterface> { java.net.NetworkInterface.getByName(name) }.thenReturn(local)
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "manualConnect")
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                val views = manualViews(dialog.window!!.decorView)
                val fields = views.filterIsInstance<android.widget.EditText>()
                fields[0].setText("fe80::1234")
                fields[1].setText("35191")
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue(dialog.isShowing)
                val text = views.filterIsInstance<android.widget.TextView>()
                    .filter { it.visibility == View.VISIBLE }.joinToString { it.text }
                assertTrue(text.contains("%sender-wifi"))
                assertTrue(text.contains("%sender-ethernet"))
                assertNull(CastState.requests.snapshot())
                assertNull(CastState.roles.role())
                assertEquals("fe80::1234", fields[0].text.toString())
                fields[0].setText("fe80::1234%7")
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertFalse(dialog.isShowing)
                val selected = checkNotNull(CastState.requests.snapshot()).target
                assertEquals(7, (selected.socketAddress().address as java.net.Inet6Address).scopeId)
                assertNull(selected.network)
                assertNull(selected.manualScope)
            }
        } finally {
            CastState.requests.snapshot()?.let { CastState.requests.finish(it.id) }
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [34])
    fun manualLinkLocalPermissionDenialDoesNotResolveOrReserveBeforeGrant() {
        val previousSdk = Build.VERSION.SDK_INT
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            try {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "manualConnect")
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                val fields = manualViews(dialog.window!!.decorView).filterIsInstance<android.widget.EditText>()
                fields[0].setText("fe80::1234")
                fields[1].setText("35191")
                org.mockito.Mockito.mockStatic(java.net.NetworkInterface::class.java).use { interfaces ->
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                    assertTrue(dialog.isShowing)
                    assertOnlyLocalNetworkPrompt(activity)
                    assertNull(CastState.requests.snapshot())
                    interfaces.verifyNoInteractions()
                }
                shadowOf(activity.application).grantPermissions(LocalNetworkPermission.NAME)
                activity.onRequestPermissionsResult(LocalNetworkPermission.REQUEST,
                    arrayOf(LocalNetworkPermission.NAME), intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
                shadowOf(activity.getSystemService(android.net.ConnectivityManager::class.java)).clearAllNetworks()
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue(dialog.isShowing)
                assertNull(CastState.requests.snapshot())
                assertTrue(manualViews(dialog.window!!.decorView).filterIsInstance<android.widget.TextView>()
                    .any { it.visibility == View.VISIBLE && it.text.contains("No usable sender") })
            } finally { controller.pause().stop().destroy() }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", previousSdk)
        }
    }

    @Test fun manualConnectDoesNotOfferPerCastDiagnosticOptIn() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "manualConnect")
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE))
            assertNotEquals(View.VISIBLE, dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).visibility)
        } finally {
            controller.destroy()
        }
    }

    private fun enqueueExportBarrier(executor: java.util.concurrent.ThreadPoolExecutor): java.util.concurrent.CountDownLatch {
        val done = java.util.concurrent.CountDownLatch(1)
        assertFalse(executor.isShutdown)
        assertTrue(executor.queue.offer({ done.countDown() }, 5, java.util.concurrent.TimeUnit.SECONDS))
        return done
    }

    @Test fun exportBarrierWaitsForAFullExecutorQueue() {
        val executor = java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(1))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val queued = java.util.concurrent.CountDownLatch(1)
        val caller = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            executor.execute {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            executor.execute { queued.countDown() }
            val attempted = java.util.concurrent.CountDownLatch(1)
            val result = caller.submit<java.util.concurrent.CountDownLatch> {
                attempted.countDown()
                enqueueExportBarrier(executor)
            }
            assertTrue(attempted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            try {
                result.get(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                fail("Barrier must wait for queue capacity")
            } catch (_: java.util.concurrent.TimeoutException) {
                // The queue is deliberately full until the running task is released.
            }
            release.countDown()
            val done = result.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0L, queued.count)
        } finally {
            release.countDown()
            caller.shutdownNow()
            executor.shutdownNow()
        }
    }

    private fun legacySnapshot() = org.json.JSONObject()
        .put("role", "sender")
        .put("final", false)
        .put("frames", org.json.JSONArray())
        .put("configuration", org.json.JSONArray())
        .put("droppedEvents", "0")
        .put("omittedFrames", 0)
        .put("omittedRecords", 0)

    @Test fun incidentReadFailureShowsRetryableWarningWithoutWritingAndRetrySurvivesRecreation() {
        incidentReadFailureThenRetry(rejectQueue = false)
    }

    @Test fun rejectedIncidentReadShowsRetryableWarningWithoutWritingAndAllowsRetry() {
        incidentReadFailureThenRetry(rejectQueue = true)
    }

    private fun incidentReadFailureThenRetry(rejectQueue: Boolean) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = controller.get().applicationContext
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        val report = org.json.JSONObject().put("version", 1).put("incident", key)
            .put("local", legacySnapshot())
            .put("peer", org.json.JSONObject.NULL).put("peerState", "unsupported")
            .put("peerProvenance", org.json.JSONObject.NULL).put("coalesced", "0")
            .put("suppressedPressure", "0").put("inboundDropped", "0").put("sendDropped", "0")
            .put("clockCorrelation", "unsynchronized; monotonic times are local to each peer")
        val owned = java.io.File(app.filesDir, "pressure-incidents").apply { mkdirs() }
        val file = java.io.File(owned, "incident-$key.json").apply { writeText(report.toString()) }
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        val failure = if (rejectQueue) java.util.concurrent.RejectedExecutionException("Queue full")
            else java.io.IOException("Report read failed")
        val store = dev.redrain.cast.diagnostics.IncidentStore(app, readBytes = {
            if (fail.get() && !rejectQueue) throw failure else it.readBytes()
        }, executor = java.util.concurrent.Executor {
            if (fail.get() && rejectQueue) throw failure else it.run()
        })
        val previousFactory = MainActivity.incidentStoreFactory
        MainActivity.incidentStoreFactory = { store }
        val writing = java.util.concurrent.CountDownLatch(1)
        val output = object : java.io.ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writing.countDown()
                super.write(bytes, offset, length)
            }
        }
        val uri = android.net.Uri.parse("content://incident-test/read-retry-$key")
        shadowOf(app.contentResolver).registerOutputStream(uri, output)
        val message = "Could not read session telemetry report; the destination was not written. Reopen Reports and try again."
        fun launch() {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, file.name))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent().setData(uri)))
        }
        fun displayedMessage(): String {
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(controller.get(), "home")
            return org.robolectric.util.ReflectionHelpers.getField<android.widget.TextView>(home, "errorMessage")
                .text.toString()
        }
        try {
            launch()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(message, displayedMessage())
            assertEquals(0, output.size())
            assertEquals(report.toString(), file.readText())
            assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("PressureIncident").any {
                it.throwable === failure
            })
            controller.recreate()
            assertEquals(message, displayedMessage())
            fail.set(false)
            launch()
            assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val executorField = MainActivity::class.java.getDeclaredField("incidentExports").apply {
                isAccessible = true
            }
            val finished = enqueueExportBarrier(executorField.get(null) as java.util.concurrent.ThreadPoolExecutor)
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            assertNotEquals(message, displayedMessage())
            assertEquals(key, org.json.JSONObject(output.toString("UTF-8")).getString("incident"))
            assertTrue(file.exists())
            assertEquals("Session telemetry report exported", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        } finally {
            MainActivity.incidentStoreFactory = previousFactory
            file.delete()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test fun failedIncidentWriteAfterRecreationReportsIncompleteDestinationToCurrentActivity() {
        incidentWriteAcrossRecreation(fail = true)
    }

    @Test fun successfulIncidentWriteAfterRecreationNotifiesCurrentActivity() {
        incidentWriteAcrossRecreation(fail = false)
    }

    @Test fun successfulIncidentRetryClearsWarningAcrossRecreation() {
        incidentRetryAfterFailure(unrelatedError = false)
    }

    @Test fun successfulIncidentRetryPreservesNewerUnrelatedErrorWithSameMessage() {
        incidentRetryAfterFailure(unrelatedError = true)
    }

    @Test fun successfulIncidentRetryWhileStoppedClearsWarningOnReattach() {
        incidentRetryAfterFailure(unrelatedError = false, detached = true)
    }

    @Test fun rejectedOverlappingIncidentExportsSurviveOlderSuccessAndAllowRetry() {
        overlappingIncidentExports(failOlder = false)
    }

    @Test fun rejectedOverlappingIncidentExportsSurviveOlderFailureAndLogIt() {
        overlappingIncidentExports(failOlder = true)
    }

    private fun overlappingIncidentExports(failOlder: Boolean) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        val name = "incident-$key.json"
        val report = org.json.JSONObject().put("version", 1).put("incident", key)
            .put("local", legacySnapshot())
            .put("peer", org.json.JSONObject.NULL).put("peerState", "unsupported")
            .put("peerProvenance", org.json.JSONObject.NULL).put("coalesced", "0")
            .put("suppressedPressure", "0").put("inboundDropped", "0").put("sendDropped", "0")
            .put("clockCorrelation", "unsynchronized; monotonic times are local to each peer")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val older = object : java.io.ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                if (failOlder) throw java.io.IOException("provider write failed")
                super.write(bytes, offset, length)
            }
        }
        val rejected = java.io.ByteArrayOutputStream()
        val retry = java.io.ByteArrayOutputStream()
        val resolver = controller.get().applicationContext.contentResolver
        val firstUri = android.net.Uri.parse("content://incident-test/first-$key")
        val secondUri = android.net.Uri.parse("content://incident-test/second-$key")
        val thirdUri = android.net.Uri.parse("content://incident-test/third-$key")
        val retryUri = android.net.Uri.parse("content://incident-test/retry-overlap-$key")
        shadowOf(resolver).registerOutputStream(firstUri, older)
        shadowOf(resolver).registerOutputStream(secondUri, rejected)
        shadowOf(resolver).registerOutputStream(thirdUri, rejected)
        shadowOf(resolver).registerOutputStream(retryUri, retry)
        val store = dev.redrain.cast.diagnostics.IncidentStore(controller.get().applicationContext)
        val executorField = MainActivity::class.java.getDeclaredField("incidentExports")
        executorField.isAccessible = true
        val executor = executorField.get(null) as java.util.concurrent.ThreadPoolExecutor
        val warning = "Telemetry export already in progress; this destination was not written. Wait for it to finish and try again."
        fun launch(uri: android.net.Uri) {
            val activity = controller.get()
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, name))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent().setData(uri)))
        }
        fun storageBarrier() {
            val done = java.util.concurrent.CountDownLatch(1)
            store.list { done.countDown() }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        fun exportBarrier() {
            val done = enqueueExportBarrier(executor)
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            store.write(key, report)
            storageBarrier()
            launch(firstUri)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            launch(secondUri)
            launch(thirdUri)
            assertEquals(warning, org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            controller.recreate()
            assertEquals(warning, org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            val toastBefore = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            release.countDown()
            exportBarrier()
            assertEquals(warning, org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            assertEquals(toastBefore, org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertEquals(0, rejected.size())
            if (failOlder) assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("RedrainCast").any {
                it.msg == "Telemetry export failed: Could not export session telemetry report; the destination may contain an incomplete file."
            })
            launch(retryUri)
            storageBarrier()
            exportBarrier()
            assertNull(org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            assertEquals(key, org.json.JSONObject(retry.toString("UTF-8")).getString("incident"))
            assertEquals("Session telemetry report exported", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        } finally {
            release.countDown()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    private fun incidentRetryAfterFailure(unrelatedError: Boolean, detached: Boolean = false) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        val name = "incident-$key.json"
        val report = org.json.JSONObject().put("version", 1).put("incident", key)
            .put("local", legacySnapshot())
            .put("peer", org.json.JSONObject.NULL).put("peerState", "unsupported")
            .put("peerProvenance", org.json.JSONObject.NULL).put("coalesced", "0")
            .put("suppressedPressure", "0").put("inboundDropped", "0").put("sendDropped", "0")
            .put("clockCorrelation", "unsynchronized; monotonic times are local to each peer")
        val stored = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        val output = object : java.io.ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (fail.get()) throw java.io.IOException("provider write failed")
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                super.write(bytes, offset, length)
            }
        }
        val uri = android.net.Uri.parse("content://incident-test/retry-$key")
        val message = "Could not export session telemetry report; the destination may contain an incomplete file."
        val executorField = MainActivity::class.java.getDeclaredField("incidentExports")
        executorField.isAccessible = true
        val executor = executorField.get(null) as java.util.concurrent.ThreadPoolExecutor
        fun launch(activity: MainActivity) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, name))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent().setData(uri)))
        }
        fun displayedMessage(activity: MainActivity): String {
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
            return org.robolectric.util.ReflectionHelpers.getField<android.widget.TextView>(home, "errorMessage")
                .text.toString()
        }
        try {
            val activity = controller.get()
            val store = dev.redrain.cast.diagnostics.IncidentStore(activity.applicationContext)
            store.write(key, report)
            store.list { stored.countDown() }
            assertTrue(stored.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(activity.applicationContext.contentResolver).registerOutputStream(uri, output)
            launch(activity)
            val readFinished = java.util.concurrent.CountDownLatch(1)
            store.list { readFinished.countDown() }
            assertTrue(readFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val firstFinished = enqueueExportBarrier(executor)
            assertTrue(firstFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(message, org.robolectric.util.ReflectionHelpers.getField<String?>(activity, "problem"))
            assertEquals(message, displayedMessage(activity))

            fail.set(false)
            launch(activity)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val finished = enqueueExportBarrier(executor)
            if (unrelatedError) {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showError",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Exception::class.java,
                        IllegalStateException(message)))
            } else if (detached) {
                controller.pause().stop()
            } else {
                controller.recreate()
                assertEquals(message,
                    org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            }
            release.countDown()
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            if (detached) controller.start().resume().visible()
            assertEquals(if (unrelatedError) message else null,
                org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            if (unrelatedError) assertEquals(message, displayedMessage(controller.get()))
            else assertNotEquals(message, displayedMessage(controller.get()))
            assertEquals(key, org.json.JSONObject(output.toString("UTF-8")).getString("incident"))
            controller.recreate()
            assertNull(org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            assertNotEquals(message, displayedMessage(controller.get()))
        } finally {
            release.countDown()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test fun evictedIncidentExportReportsThatTheReportIsNoLongerRetained() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val store = dev.redrain.cast.diagnostics.IncidentStore(activity.applicationContext)
        val finished = java.util.concurrent.CountDownLatch(1)
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java,
                    "incident-${java.util.UUID.randomUUID().toString().replace("-", "")}.json"))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java,
                    Intent().setData(android.net.Uri.parse("content://incident-test/evicted"))))
            store.list { finished.countDown() }
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Session telemetry report is no longer retained; reopen Reports and try again.",
                org.robolectric.util.ReflectionHelpers.getField<String?>(activity, "problem"))
        } finally { controller.pause().stop().destroy() }
    }

    private fun incidentWriteAcrossRecreation(fail: Boolean) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val old = controller.get()
        val key = if (fail) "b".repeat(32) else "c".repeat(32)
        val name = "incident-$key.json"
        val report = org.json.JSONObject().put("version", 1).put("incident", key)
            .put("local", legacySnapshot())
            .put("peer", org.json.JSONObject.NULL).put("peerState", "unsupported")
            .put("peerProvenance", org.json.JSONObject.NULL).put("coalesced", "0")
            .put("suppressedPressure", "0").put("inboundDropped", "0").put("sendDropped", "0")
            .put("clockCorrelation", "unsynchronized; monotonic times are local to each peer")
        val stored = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val output = object : java.io.ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                if (fail) throw java.io.IOException("provider write failed")
                super.write(bytes, offset, length)
            }
        }
        try {
            val store = dev.redrain.cast.diagnostics.IncidentStore(old.applicationContext)
            store.write(key, report)
            store.list { stored.countDown() }
            assertTrue(stored.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(old, "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, name))
            val uri = android.net.Uri.parse("content://incident-test/in-flight-$key")
            shadowOf(old.applicationContext.contentResolver).registerOutputStream(uri, output)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(old, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent().setData(uri)))
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val executorField = MainActivity::class.java.getDeclaredField("incidentExports")
            executorField.isAccessible = true
            val executor = executorField.get(null) as java.util.concurrent.ThreadPoolExecutor
            val finished = enqueueExportBarrier(executor)
            controller.recreate()
            val current = controller.get()
            assertNotSame(old, current)
            release.countDown()
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            if (fail) {
                val message = "Could not export session telemetry report; the destination may contain an incomplete file."
                assertEquals(message, org.robolectric.util.ReflectionHelpers.getField<String?>(current, "problem"))
                assertNotEquals(message, org.robolectric.util.ReflectionHelpers.getField<String?>(old, "problem"))
                controller.recreate()
                assertEquals(message, org.robolectric.util.ReflectionHelpers.getField<String?>(controller.get(), "problem"))
            } else {
                assertEquals(key, org.json.JSONObject(output.toString("UTF-8")).getString("incident"))
                assertEquals("Session telemetry report exported", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            }
        } finally {
            release.countDown()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test fun incidentDocumentPickerSurvivesRecreationAndSavedStateRestorationWithoutReportInBundle() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val key = "a".repeat(32)
        val name = "incident-$key.json"
        val store = dev.redrain.cast.diagnostics.IncidentStore(controller.get())
        val report = org.json.JSONObject().put("version", 1).put("incident", key)
            .put("local", legacySnapshot())
            .put("peer", org.json.JSONObject.NULL).put("peerState", "unsupported")
            .put("peerProvenance", org.json.JSONObject.NULL).put("coalesced", "0")
            .put("suppressedPressure", "0").put("inboundDropped", "0").put("sendDropped", "0")
            .put("clockCorrelation", "unsynchronized; monotonic times are local to each peer")
        val stored = java.util.concurrent.CountDownLatch(1)
        store.write(key, report)
        store.list { stored.countDown() }
        assertTrue(stored.await(5, java.util.concurrent.TimeUnit.SECONDS))
        fun launch(activity: MainActivity) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "exportIncident",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, name))
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).nextStartedActivityForResult.intent.action)
        }
        fun complete(activity: MainActivity) {
            val closed = java.util.concurrent.CountDownLatch(1)
            val output = object : java.io.ByteArrayOutputStream() {
                override fun close() { super.close(); closed.countDown() }
            }
            val uri = android.net.Uri.parse("content://incident-test/export")
            shadowOf(activity.contentResolver).registerOutputStream(uri, output)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 12),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent().setData(uri)))
            assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val executorField = MainActivity::class.java.getDeclaredField("incidentExports")
            executorField.isAccessible = true
            val finished = enqueueExportBarrier(executorField.get(null) as java.util.concurrent.ThreadPoolExecutor)
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(key, org.json.JSONObject(output.toString("UTF-8")).getString("incident"))
            assertTrue(org.json.JSONObject(output.toString("UTF-8")).has("vocabulary"))
        }
        try {
            launch(controller.get())
            controller.recreate()
            complete(controller.get())
            launch(controller.get())
            val saved = android.os.Bundle()
            controller.saveInstanceState(saved)
            assertEquals(name, saved.getString("pendingIncidentExport"))
            assertFalse(saved.keySet().any { saved.get(it) == report.toString() })
            controller.pause().stop().destroy()
            val restored = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume().visible()
            try { complete(restored.get()) }
            finally { restored.pause().stop().destroy() }
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    private val holderSurfaces = mutableListOf<Pair<Surface, SurfaceTexture>>()
    private fun surfaceReady(activity: MainActivity): SurfaceHolder {
        // Legacy Robolectric's default holder does not create a valid native surface.
        if (org.robolectric.util.ReflectionHelpers.getField<Surface?>(activity, "decoderSurface") == null) {
            val texture = SurfaceTexture(0)
            holderSurfaces.add(Surface(texture) to texture)
            activity.onSurfaceTextureAvailable(texture, 1080, 1920)
        }
        val image = SurfaceTexture(0)
        val surface = Surface(image)
        holderSurfaces.add(surface to image)
        val holder = org.mockito.Mockito.mock(SurfaceHolder::class.java)
        org.mockito.Mockito.`when`(holder.surface).thenReturn(surface)
        activity.surfaceCreated(holder)
        return holder
    }

    private val previousUpdateFactory = MainActivity.updateFactory
    @Before fun disableRealUpdateRequests() {
        MainActivity.updateFactory = ::noUpdateCheck
    }
    @After fun restoreUpdateFactory() {
        MainActivity.updateFactory = previousUpdateFactory
        holderSurfaces.forEach { (surface, image) -> surface.release(); image.release() }
    }

    @Test fun explicitReceiverPortChangeBeforeSendRequiresAnotherChoice() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val network = org.mockito.Mockito.mock(android.net.Network::class.java)
        val oldEndpoint = dev.screencopy.sender.Discovery.Endpoint(
            "192.0.2.1", 41000, network, "wlan0",
            dev.screencopy.sender.Discovery.AddressFamily.IPV4, 1)
        val newEndpoint = dev.screencopy.sender.Discovery.Endpoint(
            oldEndpoint.host, 42000, network, oldEndpoint.interfaceName, oldEndpoint.family, 2)
        val group = dev.screencopy.sender.Discovery.ReceiverGroup(
            "0123456789abcdef0123456789abcdef", "Receiver", "available", null, null, listOf(oldEndpoint))
        val staleTarget = group.target(oldEndpoint)
        try {
            assertNull(CastState.roles.role())
            org.robolectric.util.ReflectionHelpers.setField(
                activity, "receivers", listOf(group.copy(endpoints = listOf(newEndpoint))))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                activity, "prepareSend",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(ReceiverTarget::class.java, staleTarget))

            assertEquals("Selected receiver endpoint changed; choose it again.",
                org.robolectric.util.ReflectionHelpers.getField<String?>(activity, "problem"))
            assertNull(CastState.requests.snapshot())
            assertNull(CastState.roles.role())
        } finally {
            CastState.requests.snapshot()?.let { CastState.requests.finish(it.id) }
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun sendingKeepsAStatisticsWindowSecureAndExplainsTheCaptureRestriction() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val protection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
            assertNotNull(protection.retainForStatistics(activity.window.decorView))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "clearSecureWindowForSending")
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals(activity.getString(R.string.rc_statistics_window_stays_secure),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "clearSecureWindowForSending")
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun receiverRegistersProtectionBeforeItsFirstWindowAttachment() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val decor = activity.window.decorView
        val protection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
        val attachedProtection = mutableListOf<Boolean>()
        decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                attachedProtection.add(protection.canHostStatistics(view))
            }
            override fun onViewDetachedFromWindow(view: View) {}
        })
        try {
            assertFalse(decor.isAttachedToWindow)
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            controller.start().resume().visible()
            assertEquals(listOf(true), attachedProtection)
            assertTrue(protection.canHostStatistics(decor))
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [33])
    fun cancelledProjectionCancelsDeferredClearBeforeReceiverListenerRestarts() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val protection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
        val acknowledgeDetach = checkNotNull(protection.retainForStatistics(activity.window.decorView))
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        org.robolectric.util.ReflectionHelpers.setField(activity, "pendingRequestId", request.id)
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "clearSecureWindowForSending")
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "requestProjection")
            assertTrue(checkNotNull(CastState.requests.snapshot()).consentStarted)
            assertFalse(protection.canHostStatistics(activity.window.decorView))
            surfaceReady(activity)
            assertNull(org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "listenerRun"))

            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 11),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_CANCELED),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, null))
            assertNull(CastState.requests.snapshot())
            assertNull(CastState.roles.role())
            assertNotNull(org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "listenerRun"))
            assertTrue(protection.canHostStatistics(activity.window.decorView))
            acknowledgeDetach()
            acknowledgeDetach()
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertTrue(protection.canHostStatistics(activity.window.decorView))

            val nextDetach = checkNotNull(protection.retainForStatistics(activity.window.decorView))
            assertFalse(protection.clearSecureFlag())
            nextDetach()
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            protection.secureForReceiving()
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertFalse("Actual declassification remains irreversible",
                protection.canHostStatistics(activity.window.decorView))
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [33])
    fun cancelledProjectionRestoresProtectionWithoutWaitingForDecoderSurfaces() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val protection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
        val acknowledgeDetach = checkNotNull(protection.retainForStatistics(activity.window.decorView))
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        org.robolectric.util.ReflectionHelpers.setField(activity, "pendingRequestId", request.id)
        try {
            assertFalse(protection.clearSecureFlag())
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "requestProjection")
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 11),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_CANCELED),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, null))
            assertNull(CastState.roles.role())
            assertNull(org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "listenerRun"))
            assertTrue(protection.canHostStatistics(activity.window.decorView))
            acknowledgeDetach()
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertTrue(protection.clearSecureFlag())
            assertFalse(protection.canHostStatistics(activity.window.decorView))
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [33])
    fun foregroundReceiverCancelsDeferredClearEvenBeforeDecoderSurfacesReturn() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val protection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
        val acknowledgeDetach = checkNotNull(protection.retainForStatistics(activity.window.decorView))
        try {
            assertFalse(protection.clearSecureFlag())
            controller.pause().stop().start().resume().visible()
            assertTrue(protection.canHostStatistics(activity.window.decorView))
            acknowledgeDetach()
            assertEquals(WindowManager.LayoutParams.FLAG_SECURE,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertTrue(protection.canHostStatistics(activity.window.decorView))
            assertTrue(protection.clearSecureFlag())
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [31])
    fun recreationCannotRequalifyAPreservedDeclassifiedWindow() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val original = controller.get()
        val oldWindow = original.window
        val oldProtection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(oldWindow)
        var current = original
        try {
            assertTrue(oldProtection.canHostStatistics(oldWindow.decorView))
            assertTrue(oldProtection.clearSecureFlag())
            controller.recreate()
            current = controller.get()
            val newProtection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(current.window)
            if (current.window === oldWindow) {
                assertSame(oldProtection, newProtection)
                assertFalse(newProtection.canHostStatistics(current.window.decorView))
            } else {
                assertNotSame(oldProtection, newProtection)
                assertTrue(newProtection.canHostStatistics(current.window.decorView))
            }
            assertFalse(oldProtection.canHostStatistics(oldWindow.decorView))
            val host = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.ui.InlineStatisticsHost>(
                current, "inlineStatisticsHost")
            val inline = current.findViewById<ViewGroup>(android.R.id.content)
                .findViewWithTag<org.screencopy.receiver.ui.PlaybackStatisticsSurface>("playbackStatistics")
            (inline.parent as View).layout(23, 41, 623, 441)
            host.start(600, 400, org.screencopy.receiver.media.PlaybackDisplayMeasurements(), { true }) { null }
            if (newProtection.canHostStatistics(inline)) {
                assertNull(host.dialog)
            } else {
                assertTrue(checkNotNull(host.dialog).isShowing)
                assertTrue(org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(host.dialog!!.window!!)
                    .canHostStatistics(checkNotNull(host.panel)))
            }
        } finally { controller.pause().stop().destroy() }
        await { original.resourcesRetired && current.resourcesRetired }
    }

    @Test fun rasterUpdateCannotEraseANewerCoalescedRotation() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val server = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.net.ReceiverServer>(
                run, "server")
            val rotate = org.robolectric.util.ReflectionHelpers.getField<(Int, () -> Boolean) -> Unit>(
                server, "onVideoRotation")
            val resize = org.robolectric.util.ReflectionHelpers.getField<(Int, Int) -> Unit>(server, "onVideoSize")
            val acquire = org.robolectric.util.ReflectionHelpers.getField<() -> AutoCloseable?>(
                server, "acquireSession")
            val lease = checkNotNull(acquire())
            try {
                var generation = 1
                rotate(0) { generation == 1 }
                resize(1920, 1080)
                generation = 2
                rotate(90) { generation == 2 }

                shadowOf(Looper.getMainLooper()).idle()

                assertEquals(90, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "rotation"))
                assertTrue(org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "hasPresentation"))
                assertEquals(1920.0 / 1080, org.robolectric.util.ReflectionHelpers.getField<Double>(activity, "aspect"), 0.0)
                val texture = org.robolectric.util.ReflectionHelpers.getField<TextureView>(activity, "texture")
                assertEquals(90f, texture.rotation, 0f)
            } finally { lease.close() }
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun newSessionResetsRotationAndRetiredCallbacksCannotReplaceNewGeometry() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val server = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.net.ReceiverServer>(
                run, "server")
            val rotate = org.robolectric.util.ReflectionHelpers.getField<(Int, () -> Boolean) -> Unit>(
                server, "onVideoRotation")
            val acquire = org.robolectric.util.ReflectionHelpers.getField<() -> AutoCloseable?>(
                server, "acquireSession")
            var oldCurrent = true
            val old = checkNotNull(acquire())
            var oldClosed = false
            try {
                rotate(90) { oldCurrent }
                shadowOf(Looper.getMainLooper()).idle()
                rotate(180) { oldCurrent }
                assertEquals(90, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "rotation"))
                oldCurrent = false
                old.close()
                oldClosed = true
                val next = checkNotNull(acquire())
                try {
                    var transientGeneration = true
                    rotate(180) { transientGeneration }
                    transientGeneration = false
                    rotate(270) { oldCurrent }
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(0, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "rotation"))
                    rotate(90) { true }
                    rotate(180) { oldCurrent }
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(90, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "rotation"))
                } finally { next.close() }
            } finally { if (!oldClosed) old.close() }
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun activeDisplayModeIsCachedSeparatelyAndObserverRetiresOnBackground() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val manager = activity.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val originalMode = display.mode
        try {
            val mode4k = org.robolectric.util.ReflectionHelpers.callConstructor(android.view.Display.Mode::class.java,
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, originalMode.modeId),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 3840),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2160),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 60f))
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(display.displayId, mode4k)
            shadowOf(Looper.getMainLooper()).idle()
            activity.onWindowFocusChanged(true)
            val observed = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.media.PixelDimensions?>(
                activity, "displayOutput")
            assertEquals(org.screencopy.receiver.media.PixelDimensions(3840, 2160), observed)
            assertTrue(org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "observingDisplay"))
            controller.pause().stop()
            assertNull(org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.media.PixelDimensions?>(
                activity, "displayOutput"))
            assertFalse(org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "observingDisplay"))
            val listener = org.robolectric.util.ReflectionHelpers.getField<android.hardware.display.DisplayManager.DisplayListener>(
                activity, "displayChanges")
            listener.onDisplayChanged(display.displayId)
            assertNull("A queued callback must not republish mode metadata after Stop",
                org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.media.PixelDimensions?>(activity, "displayOutput"))
        } finally {
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(display.displayId, originalMode)
            controller.destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun visibleMeasurementsFollowModeAndAttachedDisplayWithoutDisplayEvents() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val manager = activity.getSystemService(android.hardware.display.DisplayManager::class.java)
        val first = manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val original = first.mode
        val secondId = org.robolectric.shadows.ShadowDisplayManager.addDisplay("800x600")
        val second = manager.getDisplay(secondId)
        var attached: android.view.Display? = first
        org.robolectric.util.ReflectionHelpers.setField(activity, "attachedDisplay", { attached })
        fun mode(display: android.view.Display, rate: Float) =
            org.robolectric.util.ReflectionHelpers.callConstructor(android.view.Display.Mode::class.java,
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, display.mode.modeId),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1920),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1080),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, rate))
        fun refresh() = org.robolectric.util.ReflectionHelpers.callInstanceMethod<
            org.screencopy.receiver.media.PlaybackDisplayMeasurements>(activity, "refreshDisplayMeasurements")
        try {
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(first.displayId, mode(first, 60f))
            assertEquals(60f, refresh().displayRefreshHz!!, 0f)
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(first.displayId, mode(first, 59.94f))
            assertEquals(59.94f, refresh().displayRefreshHz!!, 0f)
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(first.displayId, mode(first, 0f))
            assertNull(refresh().displayRefreshHz)
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(secondId, mode(second, 120f))
            attached = second
            assertEquals(120f, refresh().displayRefreshHz!!, 0f)
            assertEquals(secondId, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "displayId"))
            attached = null
            assertNull(refresh().displayRefreshHz)
            assertNull(refresh().displayOutput)
            controller.pause().stop()
            attached = first
            assertNull(refresh().displayRefreshHz)
        } finally {
            org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(first.displayId, original)
            org.robolectric.shadows.ShadowDisplayManager.removeDisplay(secondId)
            controller.destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [30])
    fun hdrDiscoveryFollowsAttachmentAndDisplayMovementWithoutStatisticsOrRepeatedNotifications() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val manager = activity.getSystemService(android.hardware.display.DisplayManager::class.java)
        val first = manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val secondId = org.robolectric.shadows.ShadowDisplayManager.addDisplay("800x600")
        val second = manager.getDisplay(secondId)
        shadowOf(first).setDisplayHdrCapabilities(first.displayId, 1000f, 500f, 0.01f,
            android.view.Display.HdrCapabilities.HDR_TYPE_HDR10)
        shadowOf(second).setDisplayHdrCapabilities(secondId, 1000f, 500f, 0.01f)
        var attached: android.view.Display? = null
        org.robolectric.util.ReflectionHelpers.setField(activity, "attachedDisplay", { attached })
        val native = org.robolectric.util.ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicReference<Boolean?>>(
            activity, "nativeHdrDisplay")
        val caps = org.robolectric.util.ReflectionHelpers.getField<
            java.util.concurrent.atomic.AtomicReference<org.screencopy.receiver.protocol.ReceiveCapabilities>>(
            activity, "receiveCapabilities")
        val originalWorker = org.robolectric.util.ReflectionHelpers.getField<java.util.concurrent.ExecutorService>(activity, "worker")
        val worker = org.mockito.Mockito.mock(java.util.concurrent.ExecutorService::class.java)
        val runClass = Class.forName("dev.redrain.cast.MainActivity\$ListenerRun")
        val constructor = runClass.getDeclaredConstructor(Surface::class.java, Surface::class.java).apply { isAccessible = true }
        val run = constructor.newInstance(org.mockito.Mockito.mock(Surface::class.java),
            org.mockito.Mockito.mock(Surface::class.java))
        val server = org.mockito.Mockito.mock(org.screencopy.receiver.net.ReceiverServer::class.java)
        org.robolectric.util.ReflectionHelpers.setField(run, "server", server)
        org.mockito.Mockito.doAnswer {
            (it.arguments[0] as Runnable).run()
            null
        }.`when`(worker).execute(org.mockito.Mockito.any(Runnable::class.java))
        try {
            controller.start().resume()
            assertNull(native.get())
            assertNull(caps.get().nativeHdrAvailable)
            attached = first
            activity.onAttachedToWindow()
            assertEquals(true, native.get())
            assertEquals(true, caps.get().nativeHdrAvailable)
            assertNull(org.robolectric.util.ReflectionHelpers.getField<Any?>(activity, "listenerRun"))
            org.robolectric.util.ReflectionHelpers.setField(activity, "listenerRun", run)
            org.robolectric.util.ReflectionHelpers.setField(activity, "worker", worker)
            val periodic = org.robolectric.util.ReflectionHelpers.getField<Runnable>(activity, "refresh")
            attached = second
            periodic.run()
            assertEquals(false, native.get())
            assertEquals(false, caps.get().nativeHdrAvailable)
            assertEquals(1, org.mockito.Mockito.mockingDetails(worker).invocations.count { it.method.name == "execute" })
            assertEquals(1, org.mockito.Mockito.mockingDetails(server).invocations.count { it.method.name == "displayCapabilitiesChanged" })
            periodic.run()
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<org.screencopy.receiver.media.PlaybackDisplayMeasurements>(
                activity, "refreshDisplayMeasurements")
            assertEquals("Identical periodic measurements must not notify the server again", 1,
                org.mockito.Mockito.mockingDetails(worker).invocations.count { it.method.name == "execute" })
            assertEquals(1, org.mockito.Mockito.mockingDetails(server).invocations.count { it.method.name == "displayCapabilitiesChanged" })
            shadowOf(second).setDisplayHdrCapabilities(secondId, 1000f, 500f, 0.01f,
                android.view.Display.HdrCapabilities.HDR_TYPE_HDR10)
            val listener = org.robolectric.util.ReflectionHelpers.getField<android.hardware.display.DisplayManager.DisplayListener>(
                activity, "displayChanges")
            listener.onDisplayChanged(secondId)
            assertEquals(true, caps.get().nativeHdrAvailable)
            assertEquals(2, org.mockito.Mockito.mockingDetails(server).invocations.count { it.method.name == "displayCapabilitiesChanged" })
        } finally {
            org.robolectric.util.ReflectionHelpers.setField(activity, "listenerRun", null)
            org.robolectric.util.ReflectionHelpers.setField(activity, "worker", originalWorker)
            controller.pause().stop()
            attached = first
            val listener = org.robolectric.util.ReflectionHelpers.getField<android.hardware.display.DisplayManager.DisplayListener>(
                activity, "displayChanges")
            listener.onDisplayChanged(first.displayId)
            assertEquals(true, native.get())
            org.robolectric.shadows.ShadowDisplayManager.removeDisplay(secondId)
            controller.destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun acceptedSdrAndHdrUseSeparateStableSurfacesWithoutNativeChildOrHdrTextureFallback() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val holder = surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val port = activity.currentListeningPort
            val texture = org.robolectric.util.ReflectionHelpers.getField<TextureView>(activity, "texture")
            val sdrBox = org.robolectric.util.ReflectionHelpers.getField<FrameLayout>(activity, "sdrBox")
            val backgroundColor = {
                val background = sdrBox.background
                check(background is android.graphics.drawable.ColorDrawable)
                background.color
            }
            val hdrView = org.robolectric.util.ReflectionHelpers.getField<SurfaceView>(activity, "hdrView")
            val sdr = org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface")
            val format = org.screencopy.receiver.media.VideoFormat("video/hevc", 1080, 1920, emptyList(), 60)
            assertSame(sdr, activity.selectVideoSurface(format))
            assertEquals(1f, texture.alpha, 0f)
            assertTrue(texture.isOpaque)
            assertEquals(android.graphics.Color.BLACK, backgroundColor())
            val hdr = format.copy(videoColor = org.screencopy.receiver.protocol.HdrVideoColor())
            assertSame(holder.surface, activity.selectVideoSurface(hdr))
            assertEquals(0f, texture.alpha, 0f)
            assertFalse(texture.isOpaque)
            assertEquals(android.graphics.Color.TRANSPARENT, backgroundColor())
            assertEquals(View.VISIBLE, hdrView.visibility)
            assertEquals(0f, hdrView.rotation, 0f)
            assertSame(sdr, activity.selectVideoSurface(format))
            assertEquals(1f, texture.alpha, 0f)
            assertTrue(texture.isOpaque)
            assertEquals(port, activity.currentListeningPort)
            assertSame(sdrBox, org.robolectric.util.ReflectionHelpers
                .getField<FrameLayout>(activity, "videoBox").getChildAt(1))
            assertThrows(org.screencopy.receiver.media.PlaybackException::class.java) {
                activity.selectVideoSurface(hdr.copy(rotation = 270))
            }
            assertEquals(1f, texture.alpha, 0f)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun decoderRecoveryPreservesQuarterTurnWithoutRequestingATemporaryPortraitAxis() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            val format = org.screencopy.receiver.media.VideoFormat("video/hevc", 1080, 1920, emptyList(), 60)
            activity.selectVideoSurface(format)
            val policy = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.ui.SessionOrientation>(
                activity, "sessionOrientation")
            policy.begin(Any(), org.screencopy.receiver.protocol.ReceiverOrientation.AUTO)
            for (degrees in listOf(90, 270)) {
                org.robolectric.util.ReflectionHelpers.setField(activity, "rotation", degrees)
                org.robolectric.util.ReflectionHelpers.setField(activity, "hasPresentation", true)
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(activity, "fitVideo")
                assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
                repeat(3) {
                    activity.selectVideoSurface(format)
                    assertEquals("Decoder setup must not request an unrotated portrait axis",
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
                    assertEquals(degrees, org.robolectric.util.ReflectionHelpers.getField<Int>(activity, "rotation"))
                    assertFalse(org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "hasPresentation"))
                    org.robolectric.util.ReflectionHelpers.setField(activity, "hasPresentation", true)
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(activity, "fitVideo")
                    assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
                }
            }
            activity.selectVideoSurface(format.copy(width = 1920, height = 1080))
            assertEquals("A new raster must wait for its own presentation metadata",
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
            org.robolectric.util.ReflectionHelpers.setField(activity, "rotation", 90)
            org.robolectric.util.ReflectionHelpers.setField(activity, "hasPresentation", true)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Void>(activity, "fitVideo")
            assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun retiredTextureCallbacksCannotRetireOrReplaceCurrentSurfaceEpoch() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val old = org.robolectric.util.ReflectionHelpers.getField<SurfaceTexture>(activity, "decoderTexture")
            val replacement = SurfaceTexture(0)
            holderSurfaces.add(Surface(replacement) to replacement)
            activity.onSurfaceTextureAvailable(replacement, 1080, 1920)
            await { activity.currentListeningPort != null }
            val current = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val surface = org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface")
            activity.onSurfaceTextureDestroyed(old)
            activity.onSurfaceTextureSizeChanged(old, 1920, 1080)
            activity.onSurfaceTextureAvailable(old, 1920, 1080)
            assertSame(current, org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun"))
            assertSame(surface, org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface"))
            assertTrue(surface.isValid)
            assertSame(replacement, org.robolectric.util.ReflectionHelpers.getField<SurfaceTexture>(activity, "decoderTexture"))
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun retiredHolderCallbacksCannotRetireCurrentSurfaceEpoch() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val old = surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val replacement = surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val current = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            activity.surfaceDestroyed(old)
            activity.surfaceChanged(old, 0, 1, 1)
            activity.surfaceCreated(old)
            assertSame(current, org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun"))
            assertSame(replacement.surface, org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "hdrDecoderSurface"))
            assertTrue(replacement.surface.isValid)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun connectingRetiresIdleDiagnosticsBeforeAnySessionSelectionOrPlayback() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlaybackDiagnostics")
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    org.screencopy.receiver.ui.ReceiverScreenEvent::class.java,
                    org.screencopy.receiver.ui.ReceiverScreenEvent.Connecting))
            assertFalse(dialog.isShowing)
            assertNull(org.robolectric.util.ReflectionHelpers.getField<android.app.AlertDialog?>(activity, "statisticsDialog"))
            assertNull(org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.ui.PlaybackStatisticsDetails?>(
                activity, "statisticsDetails"))
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertNull(shadowOf(activity).nextStartedService)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun fullPlaybackDiagnosticsWithoutAnActiveCastIsInformationalAndClosesOnBackground() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlaybackDiagnostics")
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            val details = dialog.window!!.decorView.findViewWithTag<org.screencopy.receiver.ui.PlaybackStatisticsDetails>(
                "playbackStatisticsDetails")
            val independent = org.robolectric.util.ReflectionHelpers.getField<
                org.screencopy.receiver.ui.PlaybackStatisticsSurface>(details, "independentPanel")
            val dialogProtection = org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(dialog.window!!)
            assertTrue(dialog.window!!.decorView.isAttachedToWindow)
            assertTrue("The actual dialog caller must register before show, not after attachment",
                dialogProtection.canHostStatistics(independent))
            assertFalse(dialogProtection.canHostStatistics(activity.window.decorView))
            assertEquals(View.GONE, details.panel.visibility)
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertNull(shadowOf(activity).nextStartedService)
            assertNull(shadowOf(activity).lastRequestedPermission)
            controller.pause()
            assertFalse(dialog.isShowing)
        } finally { controller.stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun defaultOffStatisticsHasNoRecurringUiTimerAndBackgroundClearsOverlay() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val handler = org.robolectric.util.ReflectionHelpers.getField<android.os.Handler>(activity, "main")
        val refresh = org.robolectric.util.ReflectionHelpers.getField<Runnable>(activity, "statisticsRefresh")
        val overlay = activity.findViewById<ViewGroup>(android.R.id.content)
            .findViewWithTag<org.screencopy.receiver.ui.PlaybackStatisticsSurface>("playbackStatistics")
        try {
            assertFalse(handler.hasCallbacks(refresh))
            refresh.run()
            assertFalse(handler.hasCallbacks(refresh))
            assertEquals(View.GONE, overlay.visibility)
            controller.pause()
            assertFalse(handler.hasCallbacks(refresh))
            assertFalse(overlay.refreshing)
        } finally { controller.stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun foregroundPauseDoesNotHideIndependentStatisticsButStopRetiresIt() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val overlay = activity.findViewById<ViewGroup>(android.R.id.content)
            .findViewWithTag<org.screencopy.receiver.ui.PlaybackStatisticsSurface>("playbackStatistics")
        try {
            overlay.start { null }
            controller.pause()
            assertEquals(View.VISIBLE, overlay.visibility)
            controller.stop()
            assertEquals(View.GONE, overlay.visibility)
            assertFalse(overlay.refreshing)
        } finally { controller.destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun recreationBeforeConsentCancelsReservationWithoutLaunchingCapture() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val original = controller.get()
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        org.robolectric.util.ReflectionHelpers.setField(original, "pendingRequestId", request.id)
        try {
            controller.recreate()
            val replacement = controller.get()
            assertNotSame(original, replacement)
            assertNull("An unlaunched consent request must not strand the outgoing role", CastState.requests.snapshot())
            assertNull(CastState.roles.role())
            assertNull(shadowOf(replacement).nextStartedActivityForResult)
            assertNull(shadowOf(replacement).lastRequestedPermission)
            assertNull(shadowOf(replacement).nextStartedService)
            surfaceReady(replacement)
            await { replacement.currentListeningPort != null }
            assertTrue(replacement.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { original.resourcesRetired && controller.get().resourcesRetired }
    }

    @Test fun restoredUnlaunchedReservationIsCancelledWithoutRestartingConsent() {
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        val state = android.os.Bundle().apply { putLong("pendingRequest", request.id) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
        val activity = controller.get()
        try {
            assertNull(CastState.requests.snapshot())
            assertNull(CastState.roles.role())
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertNull(shadowOf(activity).nextStartedService)
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun recreationPreservesLaunchedPermissionAndProjectionResultsWithoutRelaunching() {
        for ((method, code) in listOf("requestAudioOrProjection" to 10, "requestProjection" to 11)) {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val original = controller.get()
            val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
            org.robolectric.util.ReflectionHelpers.setField(original, "pendingRequestId", request.id)
            try {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(original, method)
                assertEquals(code, checkNotNull(shadowOf(original).nextStartedActivityForResult).requestCode)
                assertTrue(checkNotNull(CastState.requests.snapshot()).consentStarted)
                controller.recreate()
                val replacement = controller.get()
                assertEquals(request.id, checkNotNull(CastState.requests.snapshot()).id)
                assertEquals(RoleOwner.Role.SEND, CastState.roles.role())
                assertNull("Recreation must not launch duplicate consent", shadowOf(replacement).nextStartedActivityForResult)
                if (code == 10) replacement.onRequestPermissionsResult(code, arrayOf(Manifest.permission.RECORD_AUDIO),
                    intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
                else org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(replacement, "onActivityResult",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, code),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_CANCELED),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, null))
                assertNull(CastState.requests.snapshot())
                assertNull(CastState.roles.role())
                assertNull(shadowOf(replacement).nextStartedService)
            } finally {
                CastState.requests.finish(request.id)
                controller.pause().stop().destroy()
            }
            await { original.resourcesRetired && controller.get().resourcesRetired }
        }
    }

    @Test fun nonFinishingDestructionPreservesLaunchedConsentUntilSuccessfulResult() {
        for ((method, code) in listOf("requestAudioOrProjection" to 10, "requestProjection" to 11)) {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val original = controller.get()
            val replacementController = Robolectric.buildActivity(MainActivity::class.java)
            val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
            org.robolectric.util.ReflectionHelpers.setField(original, "pendingRequestId", request.id)
            var destroyed = false
            var restored = false
            try {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(original, method)
                assertEquals(code, checkNotNull(shadowOf(original).nextStartedActivityForResult).requestCode)
                val state = android.os.Bundle()
                controller.pause().stop().saveInstanceState(state)
                assertFalse(original.isFinishing)
                assertFalse(original.isChangingConfigurations)
                controller.destroy()
                destroyed = true
                assertEquals("Non-finishing destruction must retain launched consent",
                    true, CastState.requests.snapshot()?.consentStarted)
                assertEquals(RoleOwner.Role.SEND, CastState.roles.role())

                replacementController.create(state).start().resume().visible()
                restored = true
                val replacement = replacementController.get()
                assertNull("Restoration must not launch duplicate consent", shadowOf(replacement).nextStartedActivityForResult)
                assertNull(shadowOf(replacement).lastRequestedPermission)
                if (code == 10) {
                    replacement.onRequestPermissionsResult(code, arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
                    assertEquals(11, checkNotNull(shadowOf(replacement).nextStartedActivityForResult).requestCode)
                }
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(replacement, "onActivityResult",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 11),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_OK),
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, Intent("test-projection")))
                val service = checkNotNull(shadowOf(replacement).nextStartedService)
                assertEquals(CastService::class.java.name, service.component?.className)
                assertEquals(request.id, service.getLongExtra("request", -1))
                assertNull(shadowOf(replacement).nextStartedService)
            } finally {
                CastState.requests.finish(request.id)
                if (!destroyed) controller.pause().stop().destroy()
                if (restored) replacementController.pause().stop().destroy()
            }
            await { original.resourcesRetired && replacementController.get().resourcesRetired }
        }
    }

    @Test fun finishingActivityCancelsLaunchedConsent() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        org.robolectric.util.ReflectionHelpers.setField(activity, "pendingRequestId", request.id)
        var destroyed = false
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "requestProjection")
            assertTrue(checkNotNull(CastState.requests.snapshot()).consentStarted)
            activity.finish()
            assertTrue(activity.isFinishing)
            controller.pause().stop().destroy()
            destroyed = true
            assertNull(CastState.requests.snapshot())
            assertNull(CastState.roles.role())
            assertNull(shadowOf(activity).nextStartedService)
        } finally {
            CastState.requests.finish(request.id)
            if (!destroyed) controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun staleActivityCancellationDoesNotOverwriteAnAdoptedServiceStatus() {
        val previousMessage = CastState.message
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        org.robolectric.util.ReflectionHelpers.setField(activity, "pendingRequestId", request.id)
        try {
            CastState.requests.beginConsent(request.id)
            CastState.requests.adopt(request.id)
            CastState.message = "Streaming"
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "cancelPending",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, "Cancelled"))
            assertEquals("Streaming", CastState.message)
            assertTrue(checkNotNull(CastState.requests.snapshot()).adopted)
            assertEquals(RoleOwner.Role.SEND, CastState.roles.role())
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
            CastState.message = previousMessage
        }
        await { activity.resourcesRetired }
    }

    @Test fun newReceiveSessionClearsPreviousErrorButRetainsNewFailures() {
        val previousFailure = CastState.failure
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val errorCard = activity.window.decorView.findViewWithTag<View>("home_error")
        fun event(value: org.screencopy.receiver.ui.ReceiverScreenEvent) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    org.screencopy.receiver.ui.ReceiverScreenEvent::class.java, value))
        }
        try {
            CastState.failure = "Previous send failure"
            event(org.screencopy.receiver.ui.ReceiverScreenEvent.Problem("PROTOCOL"))
            assertEquals(View.VISIBLE, errorCard.visibility)
            event(org.screencopy.receiver.ui.ReceiverScreenEvent.CleanupFinished)
            assertEquals("Cleanup must retain a genuine failure", View.VISIBLE, errorCard.visibility)
            event(org.screencopy.receiver.ui.ReceiverScreenEvent.Connecting)
            assertEquals("A new receive session must not inherit the previous error", View.GONE, errorCard.visibility)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlayer")
            event(org.screencopy.receiver.ui.ReceiverScreenEvent.CleanupFinished)
            assertEquals("Normal Stop must not reveal the old failure again", View.GONE, errorCard.visibility)
            event(org.screencopy.receiver.ui.ReceiverScreenEvent.Problem("DECODER_FAILED"))
            assertEquals(View.VISIBLE, errorCard.visibility)
        } finally {
            controller.pause().stop().destroy()
            CastState.failure = previousFailure
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [34])
    fun simulatedAndroid17DenialBlocksSocketsWithoutRequestingCaptureOrMic() {
        val previousSdk = Build.VERSION.SDK_INT
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            try {
                surfaceReady(activity)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(activity.currentListeningPort)
                assertNull(CastState.roles.role())
                assertNotNull(shadowOf(activity).lastRequestedPermission)
                assertOnlyLocalNetworkPrompt(activity)
                activity.onRequestPermissionsResult(LocalNetworkPermission.REQUEST,
                    arrayOf(LocalNetworkPermission.NAME), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800))
                assertNull(activity.currentListeningPort)
                assertNull(shadowOf(activity).nextStartedActivityForResult)
                assertTrue(buttons(activity.window.decorView).any {
                    it.tag == "local_network_permission" && it.visibility == View.VISIBLE && it.isFocusable })
                assertNotEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
                    activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", previousSdk)
        }
    }

    @Test @Config(sdk = [34])
    fun simulatedAndroid17LanGrantResumesListeningWithoutCaptureConsent() {
        val previousSdk = Build.VERSION.SDK_INT
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            try {
                surfaceReady(activity)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(activity.currentListeningPort)
                assertOnlyLocalNetworkPrompt(activity)
                shadowOf(activity.application).grantPermissions(LocalNetworkPermission.NAME)
                activity.onRequestPermissionsResult(LocalNetworkPermission.REQUEST,
                    arrayOf(LocalNetworkPermission.NAME), intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
                await { activity.currentListeningPort != null }
                assertNull(shadowOf(activity).nextStartedActivityForResult)
                assertNull(CastState.roles.role())
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", previousSdk)
        }
    }

    private fun assertOnlyLocalNetworkPrompt(activity: MainActivity) {
        val request = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
        assertEquals(LocalNetworkPermission.REQUEST, request.requestCode)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", request.intent.action)
        assertArrayEquals(arrayOf(LocalNetworkPermission.NAME),
            request.intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"))
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    private fun buttons(view: View): List<Button> = buildList {
        if (view is Button) add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(buttons(view.getChildAt(index)))
    }

    private fun await(condition: () -> Boolean) {
        val start = System.nanoTime()
        while (!condition() && System.nanoTime() - start < 5_000_000_000L) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Activity lifecycle did not reach expected state: " +
            org.robolectric.shadows.ShadowLog.getLogs().takeLast(8).joinToString { "${it.tag}: ${it.msg} ${it.throwable}" },
            condition())
    }

    @Test fun automaticListenerNeedsNoCaptureConsentAndDoesNotReserveAnIncomingSession() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertNotEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
                activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
            assertFalse(buttons(activity.window.decorView).any { it.text == "Receive" })
            assertFalse(buttons(activity.window.decorView).any { it.text.contains("Find receivers") })
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            Socket(InetAddress.getLoopbackAddress(), checkNotNull(activity.currentListeningPort)).use {
                assertTrue(it.isConnected)
            }

            assertNull(CastState.roles.role())
        } finally { controller.pause().stop().destroy() }
        await { CastState.roles.role() == null && activity.resourcesRetired }
    }

    @Test fun holderSurfaceRemainsFrameworkOwnedAcrossListenerRetirementAndRecreation() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val first = surfaceReady(activity)
            val sdr = org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface")
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val slot = org.robolectric.util.ReflectionHelpers
                .getField<org.screencopy.receiver.lifecycle.ResourceSlot<org.screencopy.receiver.media.VideoPlayer>>(run, "output")
            await { activity.currentListeningPort != null }
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    org.screencopy.receiver.ui.ReceiverScreenEvent::class.java,
                    org.screencopy.receiver.ui.ReceiverScreenEvent.Listener(listOf("receiver.example:1234"))))
            assertEquals("READY", org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness"))
            activity.surfaceDestroyed(first)
            await { activity.currentListeningPort == null }
            assertNotEquals("READY", org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness"))
            assertNotEquals("READY", org.robolectric.util.ReflectionHelpers.getField<HomeView.State>(
                org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home"), "state").readiness)
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
            assertEquals(activity.getString(R.string.rc_starting),
                org.robolectric.util.ReflectionHelpers.getField<android.widget.TextView>(home, "readiness").text.toString())
            assertEquals(activity.getString(R.string.flow_surface_waiting),
                org.robolectric.util.ReflectionHelpers.getField<android.widget.TextView>(home, "detail").text.toString())
            assertTrue("The Activity must not release the holder's Surface", first.surface.isValid)
            assertTrue(slot.isClosed)
            assertTrue("SDR TextureView surface survives an HDR holder recreation", sdr.isValid)
            val second = surfaceReady(activity)
            await { activity.currentListeningPort != null }
            assertNotSame(first.surface, second.surface)
            assertSame(sdr, org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface"))
            assertNull(CastState.roles.role())
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    org.screencopy.receiver.ui.ReceiverScreenEvent::class.java,
                    org.screencopy.receiver.ui.ReceiverScreenEvent.Listener(listOf("receiver.example:1234"))))
            val texture = org.robolectric.util.ReflectionHelpers.getField<SurfaceTexture>(activity, "decoderTexture")
            activity.onSurfaceTextureDestroyed(texture)
            assertNull(activity.currentListeningPort)
            assertNotEquals("READY", org.robolectric.util.ReflectionHelpers.getField<HomeView.State>(
                org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home"), "state").readiness)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun replacementListenerShowsBusyUntilRetiredNativeAttemptFinishes() {
        val lease = checkNotNull(CastState.roles.tryAcquire(RoleOwner.Role.RECEIVE))
        val attempt = checkNotNull(org.screencopy.receiver.net.ReceiverV4NativeAttempts.process.tryAcquire(1,
            AutoCloseable { CastState.roles.release(lease) }))
        attempt.retire()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        var finished = false
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            fun listenerRefresh() {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                        org.screencopy.receiver.ui.ReceiverScreenEvent::class.java,
                        org.screencopy.receiver.ui.ReceiverScreenEvent.Listener(listOf("receiver.example:1234"))))
            }
            listenerRefresh()
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
            assertEquals("BUSY", org.robolectric.util.ReflectionHelpers.getField<HomeView.State>(home, "state").readiness)
            assertEquals(activity.getString(R.string.rc_busy),
                org.robolectric.util.ReflectionHelpers.getField<android.widget.TextView>(home, "readiness").text.toString())
            assertEquals(RoleOwner.Role.RECEIVE, CastState.roles.role())
            attempt.finish {}
            finished = true
            await { org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness") == "READY" }
        } finally {
            if (!finished) attempt.finish {}
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun activeCastIgnoresStaleAdmissionAndListenerRefresh() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            Socket(InetAddress.getLoopbackAddress(), checkNotNull(activity.currentListeningPort)).use { peer ->
                peer.soTimeout = 5000
                val wire = org.screencopy.receiver.protocol.WireV4
                wire.write(peer.outputStream, org.screencopy.receiver.protocol.Message.json(Type.HELLO,
                    org.screencopy.receiver.protocol.V4Fixtures.hello("sender", "Test").put("audioOnlyVersion", 1)))
                assertEquals(Type.HELLO, wire.read(peer.inputStream).type)
                val request = Settings().apply { video = false; audioCodec = "raw" }.request()
                org.screencopy.receiver.protocol.ReceiverOptionProtocol.apply(request,
                    org.screencopy.receiver.protocol.ReceiverOptions(audioQueueLimitMs = 250),
                    videoEnabled = false, audioEnabled = true)
                wire.write(peer.outputStream, org.screencopy.receiver.protocol.Message.json(Type.SESSION_REQUEST,
                    request, 777))
                val response = wire.read(peer.inputStream)
                assertEquals(response.json().toString(), Type.SESSION_ACCEPT, response.type)
                await { org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness") == "CONNECTING" }
                fun event(value: org.screencopy.receiver.ui.ReceiverScreenEvent) {
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "screenEvent",
                        org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                            org.screencopy.receiver.ui.ReceiverScreenEvent::class.java, value))
                }
                event(org.screencopy.receiver.ui.ReceiverScreenEvent.AdmissionBlocked)
                event(org.screencopy.receiver.ui.ReceiverScreenEvent.Listener(listOf("receiver.example:1234")))
                assertEquals("CONNECTING", org.robolectric.util.ReflectionHelpers.getField<HomeView.State>(
                    org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home"), "state").readiness)
            }
        } finally {
            controller.pause().stop().destroy()
            await { activity.resourcesRetired }
        }
    }

    @Test fun discoveryUnavailableStatusIsVisibleWhileManualListenerRemainsOpen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val server = org.robolectric.util.ReflectionHelpers
                .getField<org.screencopy.receiver.net.ReceiverServer>(run, "server")
            val status = org.robolectric.util.ReflectionHelpers
                .getField<(String, String) -> Unit>(server, "onStatus")
            val message = "Discovery address list exceeds 16 entries; automatic offers disabled."

            status("Discovery unavailable", message)
            shadowOf(Looper.getMainLooper()).idle()

            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
            assertEquals("Discovery unavailable: $message", org.robolectric.util.ReflectionHelpers
                .getField<android.widget.TextView>(home, "errorMessage").text.toString())
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use {
                assertTrue(it.isConnected)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun queuedCleanupCannotHideActiveVideoOrAudioPresentation() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val server = org.robolectric.util.ReflectionHelpers
                .getField<org.screencopy.receiver.net.ReceiverServer>(run, "server")
            val screenCallback = org.robolectric.util.ReflectionHelpers
                .getField<(org.screencopy.receiver.ui.ReceiverScreenEvent) -> Unit>(server, "onScreenEvent")
            val presented = org.robolectric.util.ReflectionHelpers
                .getField<(() -> Boolean) -> Unit>(server, "onFramePresented")
            val audioPanel = org.robolectric.util.ReflectionHelpers.getField<View>(activity, "audioOnlyPanel")
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
            Socket(InetAddress.getLoopbackAddress(), checkNotNull(activity.currentListeningPort)).use { peer ->
                peer.soTimeout = 5000
                val wire = org.screencopy.receiver.protocol.WireV4
                wire.write(peer.outputStream, org.screencopy.receiver.protocol.Message.json(Type.HELLO,
                    org.screencopy.receiver.protocol.V4Fixtures.hello("sender", "Test").put("audioOnlyVersion", 1)))
                assertEquals(Type.HELLO, wire.read(peer.inputStream).type)
                val request = Settings().apply { video = false; audioCodec = "raw" }.request()
                org.screencopy.receiver.protocol.ReceiverOptionProtocol.apply(request,
                    org.screencopy.receiver.protocol.ReceiverOptions(audioQueueLimitMs = 250),
                    videoEnabled = false, audioEnabled = true)
                wire.write(peer.outputStream, org.screencopy.receiver.protocol.Message.json(Type.SESSION_REQUEST,
                    request, 778))
                assertEquals(Type.SESSION_ACCEPT, wire.read(peer.inputStream).type)
                await { org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness") == "CONNECTING" }
                for (audioOnly in listOf(false, true)) {
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "hidePlayer")
                    if (audioOnly) {
                        audioPanel.visibility = View.VISIBLE
                        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlayer")
                    } else {
                        presented { server.busyForUpdate }
                        shadowOf(Looper.getMainLooper()).idle()
                    }
                    assertEquals(View.GONE, home.visibility)
                    assertTrue(server.busyForUpdate)
                    screenCallback(org.screencopy.receiver.ui.ReceiverScreenEvent.CleanupFinished)
                    assertEquals("Cleanup must be queued, not delivered inline", View.GONE, home.visibility)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals("Late cleanup must not cover an active presentation", View.GONE, home.visibility)
                    assertEquals("CONNECTING", org.robolectric.util.ReflectionHelpers.getField<HomeView.State>(home, "state").readiness)
                    assertEquals(if (audioOnly) View.VISIBLE else View.GONE, audioPanel.visibility)
                    assertEquals(!audioOnly, org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "hasPresentation"))
                }
                wire.write(peer.outputStream, org.screencopy.receiver.protocol.Message.json(Type.STOP,
                    org.json.JSONObject().put("reason", "done"), 778))
                assertEquals(Type.SESSION_END, wire.read(peer.inputStream).type)
                await { !server.busyForUpdate &&
                    org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness") != "CONNECTING" }
                assertEquals(View.VISIBLE, home.visibility)
                assertEquals(View.GONE, audioPanel.visibility)
                assertFalse(org.robolectric.util.ReflectionHelpers.getField<Boolean>(activity, "hasPresentation"))
                val readiness = org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness")
                assertEquals(if (server.addresses().isEmpty()) "NO NETWORK" else "READY", readiness)
                screenCallback(org.screencopy.receiver.ui.ReceiverScreenEvent.CleanupFinished)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("A late cleanup is harmless once the newer session has ended",
                    readiness, org.robolectric.util.ReflectionHelpers.getField<String>(activity, "readiness"))
            }
        } finally {
            controller.pause().stop().destroy()
            await { activity.resourcesRetired }
        }
    }

    @Test fun destructionClosesDetachedDecoderSlotBeforeReleasingTextureEvenWhenRetirementIsQueued() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val releaseWorker = java.util.concurrent.CountDownLatch(1)
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val run = org.robolectric.util.ReflectionHelpers.getField<Any>(activity, "listenerRun")
            val slot = org.robolectric.util.ReflectionHelpers
                .getField<org.screencopy.receiver.lifecycle.ResourceSlot<org.screencopy.receiver.media.VideoPlayer>>(run, "output")
            val worker = org.robolectric.util.ReflectionHelpers
                .getField<java.util.concurrent.ExecutorService>(activity, "worker")
            val workerBlocked = java.util.concurrent.CountDownLatch(1)
            worker.execute { workerBlocked.countDown(); releaseWorker.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue(workerBlocked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val surface = org.robolectric.util.ReflectionHelpers.getField<Surface>(activity, "decoderSurface")
            val player = org.mockito.Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
            org.mockito.Mockito.doAnswer {
                assertTrue("Codec must close before its TextureView surface", surface.isValid)
                null
            }.`when`(player).close()
            slot.replace { player }
            controller.pause().stop().destroy()
            org.mockito.Mockito.verify(player).close()
            assertTrue(slot.isClosed)
            assertFalse(surface.isValid)
        } finally {
            releaseWorker.countDown()
            if (!activity.isDestroyed) controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun foregroundListeningStopsWhenBackgroundedAndRestartsWithoutManualControls() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            await { activity.currentListeningPort != null }
            val port = checkNotNull(activity.currentListeningPort)
            controller.pause().stop()
            assertNull(activity.currentListeningPort)
            await {
                try { Socket(InetAddress.getLoopbackAddress(), port).use { false } }
                catch (_: java.io.IOException) { true }
            }
            controller.start().resume()
            await { activity.currentListeningPort != null }
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun declinedConsentRestoresReadinessAndDoesNotStartForegroundService() {
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        CastState.requests.beginConsent(request.id)
        val state = android.os.Bundle().apply { putLong("pendingRequest", request.id) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            assertNull(activity.currentListeningPort)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "onActivityResult",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 11),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Activity.RESULT_CANCELED),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Intent::class.java, null))
            await { activity.currentListeningPort != null }
            assertNull(CastState.requests.snapshot())
            assertNull(CastState.roles.role())
            assertNull(shadowOf(activity).nextStartedService)
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun confirmedEndpointSnapshotSurvivesActivityRecreationWithoutChangingAutoMode() {
        val first = ReceiverTarget("192.0.2.1", 41000,
            selection = dev.screencopy.sender.ReceiverSelection.Auto("0123456789abcdef0123456789abcdef"))
        val winner = ReceiverTarget("192.0.2.2", 42000)
        val request = CastState.requests.reserve(Settings().request().toString(), first, listOf(first, winner))
        CastState.requests.adopt(request.id)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun outgoingAddress(): String {
                val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(controller.get(), "home")
                val stop = buttons(home).single { it.text == "Stop" }
                assertTrue(stop.isEnabled)
                val row = stop.parent as ViewGroup
                assertEquals(View.GONE, row.getChildAt(1).visibility)
                return (row.getChildAt(0) as android.widget.TextView).text.toString()
            }
            assertEquals(controller.get().getString(R.string.rc_connection_connecting), outgoingAddress())
            assertTrue(CastState.requests.connected(request.id, winner))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "render")
            assertEquals("192.0.2.2:42000", outgoingAddress())
            controller.recreate()
            assertEquals("192.0.2.2:42000", outgoingAddress())
            assertEquals(first, CastState.requests.snapshot()?.target)
            assertEquals(listOf(first, winner), CastState.requests.snapshot()?.connectionCandidates)
            val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(controller.get(), "home")
            buttons(home).single { it.text == "Stop" }.performClick()
            val stopIntent = shadowOf(controller.get()).nextStartedService
            assertEquals("stop", stopIntent.action)
            assertEquals(request.id, stopIntent.getLongExtra("request", -1))
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { controller.get().resourcesRetired }
    }

    @Test fun serviceConnectedPublicationChecksSessionAndRequestWhenMainCallbackRuns() {
        val serviceController = Robolectric.buildService(CastService::class.java).create()
        val service = serviceController.get()
        val target = ReceiverTarget("192.0.2.1", 41000)
        val winner = target.copy(host = "192.0.2.2")
        val owner = org.mockito.Mockito.mock(dev.screencopy.sender.SenderSession::class.java)
        val replacement = org.mockito.Mockito.mock(dev.screencopy.sender.SenderSession::class.java)
        val request = CastState.requests.reserve("settings", target)
        CastState.requests.adopt(request.id)
        fun publish(id: Long) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(service, "connected",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    dev.screencopy.sender.SenderSession::class.java, owner),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, id),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(ReceiverTarget::class.java, winner))
        }
        try {
            org.robolectric.util.ReflectionHelpers.setField(service, "session", owner)
            org.robolectric.util.ReflectionHelpers.setField(service, "requestId", request.id)
            publish(request.id)
            org.robolectric.util.ReflectionHelpers.setField(service, "session", replacement)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("A queued old-session callback must be rejected", CastState.requests.snapshot()?.connectedTarget)
            org.robolectric.util.ReflectionHelpers.setField(service, "session", owner)
            org.robolectric.util.ReflectionHelpers.setField(service, "requestId", request.id + 1)
            publish(request.id)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(CastState.requests.snapshot()?.connectedTarget)
            org.robolectric.util.ReflectionHelpers.setField(service, "requestId", request.id)
            publish(request.id)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(winner, CastState.requests.snapshot()?.connectedTarget)
            CastState.requests.finish(request.id)
            publish(request.id)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(CastState.requests.snapshot())
        } finally {
            CastState.requests.finish(request.id)
            org.robolectric.util.ReflectionHelpers.setField(service, "session", null)
            org.robolectric.util.ReflectionHelpers.setField(service, "requestId", null)
            serviceController.destroy()
        }
    }

    @Test fun outgoingServiceOwnsPausedReceiverUntilCleanupThenForegroundAutomaticallyResumes() {
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        CastState.requests.adopt(request.id)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            surfaceReady(activity)
            assertNull(activity.currentListeningPort)
            assertEquals(RoleOwner.Role.SEND, CastState.roles.role())
            assertEquals("Outgoing app UI must be capturable, not a secure black window", 0,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            CastState.requests.finish(request.id)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            await { activity.currentListeningPort != null }
            assertNull(CastState.roles.role())
            assertTrue("Receiver security must be restored before it becomes ready",
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            controller.pause().stop().start().resume()
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        } finally {
            CastState.requests.finish(request.id)
            controller.pause().stop().destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test @Config(sdk = [31])
    fun sendToReceiverUsesProductionInlineHostWithoutRestartOrInputCapture() {
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        CastState.requests.adopt(request.id)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val host = org.robolectric.util.ReflectionHelpers.getField<org.screencopy.receiver.ui.InlineStatisticsHost>(
            activity, "inlineStatisticsHost")
        try {
            surfaceReady(activity)
            assertEquals(RoleOwner.Role.SEND, CastState.roles.role())
            CastState.requests.finish(request.id)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            await { activity.currentListeningPort != null }
            val inline = activity.findViewById<ViewGroup>(android.R.id.content)
                .findViewWithTag<org.screencopy.receiver.ui.PlaybackStatisticsSurface>("playbackStatistics")
            (inline.parent as View).layout(19, 31, 619, 431)
            host.start(600, 400, org.screencopy.receiver.media.PlaybackDisplayMeasurements(), { true }) { null }
            val panelWindow = checkNotNull(host.dialog?.window)
            assertTrue(org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(panelWindow)
                .canHostStatistics(checkNotNull(host.panel)))
            assertFalse(org.screencopy.receiver.ui.StatisticsWindowProtection.forWindow(activity.window)
                .canHostStatistics(inline))
            assertTrue(host.dialog!!.isShowing)
            assertEquals(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                panelWindow.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlaybackDiagnostics")
            val details = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(details.isShowing)
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION, details.window!!.attributes.type)
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_PANEL, panelWindow.attributes.type)
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            controller.pause()
            assertTrue(host.dialog!!.isShowing)
            controller.stop()
            assertNull(host.dialog)
            assertEquals(View.GONE, inline.visibility)
        } finally {
            CastState.requests.finish(request.id)
            controller.destroy()
        }
        await { activity.resourcesRetired }
    }

    @Test fun serviceStartupFailureReleasesReservationAndKeepsErrorVisible() {
        val request = CastState.requests.reserve(Settings().request().toString(), ReceiverTarget("192.0.2.1", 50000))
        val service = Robolectric.buildService(CastService::class.java).create()
        try {
            service.get().onStartCommand(Intent().setAction("start").putExtra("request", request.id), 0, 1)
            assertNull(CastState.roles.role())
            assertNull(CastState.requests.snapshot())
            assertTrue(CastState.failure?.contains("consent") == true)
        } finally {
            service.destroy()
            CastState.requests.finish(request.id)
            CastState.failure = null
        }
    }

    @Test fun receivingVideoHasNoInitialOrInteractiveLocalSessionControls() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val video = org.robolectric.util.ReflectionHelpers.getField<FrameLayout>(activity, "videoBox")
        val home = org.robolectric.util.ReflectionHelpers.getField<HomeView>(activity, "home")
        try {
            assertEquals(2, video.childCount)
            val surface = video.getChildAt(0)
            assertTrue(surface is SurfaceView)
            val sdr = org.robolectric.util.ReflectionHelpers.getField<FrameLayout>(activity, "sdrBox")
            assertSame(sdr, video.getChildAt(1))
            val texture = sdr.getChildAt(0)
            assertTrue(texture is TextureView)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "showPlayer")
            assertEquals(View.GONE, home.visibility)
            assertEquals(2, video.childCount)
            assertFalse(video.hasOnClickListeners())
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            val up = MotionEvent.obtain(0, 1, MotionEvent.ACTION_UP, 10f, 10f, 0)
            try { video.dispatchTouchEvent(down); video.dispatchTouchEvent(up) }
            finally { down.recycle(); up.recycle() }
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, video.childCount)
            assertSame(surface, video.getChildAt(0))
            assertSame(sdr, video.getChildAt(1))
            assertTrue(buttons(video).isEmpty())
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "hidePlayer")
            assertEquals(View.VISIBLE, home.visibility)
        } finally { controller.pause().stop().destroy() }
        await { activity.resourcesRetired }
    }

    @Test fun appIdentityMatchesVariantWithoutChangingComponentNamespace() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val packageName = if (BuildConfig.DEBUG) "dev.redrain.cast.debug" else "dev.redrain.cast"
        assertEquals(packageName, BuildConfig.APPLICATION_ID)
        assertEquals(packageName, context.packageName)
        assertEquals(if (BuildConfig.DEBUG) "RedrainCast Debug" else "RedrainCast",
            context.applicationInfo.loadLabel(context.packageManager).toString())
        val info = context.packageManager.getPackageInfo(packageName, 0)
        assertEquals(BuildConfig.VERSION_NAME, info.versionName)
        assertTrue(BuildConfig.VERSION_CODE > 0)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), info.longVersionCode)
        val activity = context.packageManager.getActivityInfo(
            android.content.ComponentName(context, MainActivity::class.java), 0)
        assertEquals("dev.redrain.cast.MainActivity", activity.name)
        val service = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, CastService::class.java), 0)
        assertEquals("dev.redrain.cast.CastService", service.name)
        assertEquals(30, context.applicationInfo.minSdkVersion)
    }
}
