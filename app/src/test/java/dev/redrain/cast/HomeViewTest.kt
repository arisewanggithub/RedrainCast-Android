package dev.redrain.cast

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.screencopy.sender.Discovery
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.ReceiverSelection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowListPopupWindow
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class HomeViewTest {
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun button(home: HomeView, description: String) =
        descendants(home).filterIsInstance<Button>().single { it.contentDescription == description }

    private fun text(home: HomeView, value: String) =
        descendants(home).filterIsInstance<TextView>().single { it.text.toString() == value }

    private fun endpoint(host: String, port: Int = 12345, network: Int = 1, seen: Long = 1) =
        Discovery.Endpoint(host, port, ShadowNetwork.newInstance(network), "wlan$network",
            if (':' in host) Discovery.AddressFamily.IPV6 else Discovery.AddressFamily.IPV4, seen)

    private fun receiver(name: String, vararg endpoints: Discovery.Endpoint,
        id: String = "0123456789abcdef0123456789abcdef", state: String = "available") =
        Discovery.ReceiverGroup(id, name, state, null, null, endpoints.toList())

    private fun choose(home: HomeView, position: Int) {
        descendants(home).filterIsInstance<Button>().single {
            it.visibility == View.VISIBLE && it.text.startsWith("Address:")
        }.performClick()
        val popup = ShadowListPopupWindow.getLatestListPopupWindow()
        val list = checkNotNull(popup.listView)
        list.performItemClick(list.getChildAt(position), position, position.toLong())
    }

    private fun tap(activity: Activity, target: View) {
        shadowOf(Looper.getMainLooper()).idle()
        target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
        val bounds = Rect()
        assertTrue("Tap target must be visible", target.getGlobalVisibleRect(bounds))
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            bounds.exactCenterX(), bounds.exactCenterY(), 0)
        val up = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_UP,
            bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try {
            assertTrue(activity.dispatchTouchEvent(down))
            assertTrue(activity.dispatchTouchEvent(up))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w480dp-h1200dp-mdpi")
    fun unfocusedAddressOpensOnFirstTouchAfterSelectionRestoresFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val group = receiver("TV", endpoint("192.168.1.8"), endpoint("2001:db8::8"))
            home.setReceivers(listOf(group))
            val connection = home.findViewWithTag<Button>("receiver_connection")
            tap(activity, connection)
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            assertTrue("An untouched Address control opens on its first tap", popup.isShowing)
            val list = checkNotNull(popup.listView)
            list.performItemClick(list.getChildAt(1), 1, 1)
            assertFalse(popup.isShowing)
            assertTrue(connection.hasFocus())
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            assertTrue(send.requestFocusFromTouch())
            assertFalse(connection.hasFocus())
            tap(activity, connection)
            assertTrue("Address must open, not merely regain focus", popup.isShowing)
            popup.dismiss()
        } finally { controller.pause().stop().destroy() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w480dp-h1200dp-mdpi")
    fun focusedAddressToSendActsOnceOnFirstTouchAfterFocusTransfer() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val sent = mutableListOf<ReceiverTarget>()
        val home = HomeView(activity, {}, {}, { sent.add(it) }, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val second = endpoint("2001:db8::8")
            val group = receiver("TV", first, second)
            home.setReceivers(listOf(group))
            val connection = home.findViewWithTag<Button>("receiver_connection")
            tap(activity, connection)
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            home.setReceivers(listOf(group.copy(endpoints = listOf(first))))
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            assertFalse(popup.isShowing)
            assertTrue("Collapsing the chooser transfers focus to Send", send.hasFocus())
            home.setReceivers(listOf(group))
            assertTrue(connection.requestFocusFromTouch())
            assertFalse(send.hasFocus())
            tap(activity, send)
            assertEquals("One tap must send exactly once", listOf(group.autoTarget()), sent)
        } finally { controller.pause().stop().destroy() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w480dp-h1200dp-mdpi")
    fun restoredAddressFocusSupportsDpadChooserAndKeyboardSend() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val sent = mutableListOf<ReceiverTarget>()
        val home = HomeView(activity, {}, {}, { sent.add(it) }, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val group = receiver("TV", first, endpoint("2001:db8::8"))
            home.setReceivers(listOf(group))
            val connection = home.findViewWithTag<Button>("receiver_connection")
            tap(activity, connection)
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val list = checkNotNull(popup.listView)
            list.performItemClick(list.getChildAt(1), 1, 1)
            assertTrue(connection.hasFocus())
            fun key(code: Int) {
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                shadowOf(Looper.getMainLooper()).idle()
            }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue("D-pad activation must reopen the restored chooser", popup.isShowing)
            popup.dismiss()
            assertTrue(connection.requestFocusFromTouch())
            val next = connection.focusSearch(View.FOCUS_RIGHT)
            assertSame("Rightward focus navigation must reach Send",
                button(home, activity.getString(R.string.rc_send_to, group.name)), next)
            assertTrue(next.requestFocus())
            key(KeyEvent.KEYCODE_ENTER)
            assertEquals(listOf(group.target(first)), sent)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun nearbyRowsAreStableBusyIsDisabledAndSelectedExpiredReceiverCanStop() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_RedrainCast)
        controller.setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        var stopped = 0
        val home = HomeView(activity, {}, {}, { sent = it }, { stopped++ }, {}, {})
        activity.setContentView(home)
        try {
            assertEquals(View.VISIBLE, text(home, activity.getString(R.string.rc_no_receivers)).visibility)
            val available = receiver("Living room", endpoint("192.168.1.10"))
            val busy = receiver("Office", endpoint("192.168.1.11"), id = "1123456789abcdef0123456789abcdef", state = "busy")
            home.setReceivers(listOf(available, busy))
            val sendDescription = activity.getString(R.string.rc_send_to, available.name)
            val send = button(home, sendDescription)
            assertTrue(send.isEnabled)
            assertFalse(button(home, activity.getString(R.string.rc_send_to, busy.name)).isEnabled)
            send.performClick()
            assertEquals(available.autoTarget(), sent)
            send.isFocusableInTouchMode = true
            send.requestFocus()
            home.setReceivers(listOf(busy, available.copy(endpoints = listOf(endpoint("192.168.1.10", seen = 2)))))
            assertSame(send, button(home, sendDescription))
            assertTrue(send.hasFocus())

            home.render(HomeView.State(readiness = "PAUSED", sending = true, outgoing = available.autoTarget()))
            home.setReceivers(emptyList())
            val stop = button(home, activity.getString(R.string.rc_stop_to, available.name))
            assertSame(send, stop)
            assertEquals("Stop", stop.text.toString())
            assertTrue(stop.isEnabled)
            val activeRow = stop.parent as ViewGroup
            assertEquals(activity.getString(R.string.rc_connection_connecting),
                (activeRow.getChildAt(0) as TextView).text.toString())
            assertEquals(View.VISIBLE, activeRow.getChildAt(0).visibility)
            assertEquals(View.GONE, activeRow.getChildAt(1).visibility)
            home.setReceivers(listOf(available))
            assertSame(stop, button(home, activity.getString(R.string.rc_stop_to, available.name)))
            assertEquals(1, descendants(home).count { it.tag == "receiver:${available.instanceId}" })
            home.setReceivers(emptyList())
            stop.performClick()
            assertEquals(1, stopped)
            home.render(HomeView.State())
            assertEquals(View.VISIBLE, text(home, activity.getString(R.string.rc_no_receivers)).visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun suppliedDirectoryIsRenderedWithoutAdditionalFilteringAndReceivingDisablesSend() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val receiver = receiver("Receiver", endpoint("10.0.0.8", 44123))
            home.setReceivers(listOf(receiver, receiver))
            val send = button(home, activity.getString(R.string.rc_send_to, receiver.name))
            assertTrue(send.isEnabled)
            home.render(HomeView.State(receiving = true, readiness = "CONNECTING"))
            assertFalse(send.isEnabled)
            assertFalse((text(home, activity.getString(R.string.rc_manual_connect)) as Button).isEnabled)
            assertEquals(View.VISIBLE, text(home, activity.getString(R.string.rc_connecting)).visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun groupedCardAndDropdownUseStableIpv4FirstOrderAndSingleLayoutHasNoChooser() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val ipv4 = endpoint("192.168.1.8")
            val ipv6 = endpoint("2001:db8::8")
            val group = receiver("Living room", ipv6, ipv4)
            home.setReceivers(listOf(group))
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            assertNull(card.findViewWithTag<View>("receiver_addresses"))
            assertFalse(descendants(card).filterIsInstance<TextView>().any {
                it.isShown && it.text.toString() in listOf("192.168.1.8:12345", "[2001:db8::8]:12345")
            })
            val connection = card.findViewWithTag<Button>("receiver_connection")
            assertEquals("Address: Auto", connection.text.toString())
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val list = checkNotNull(popup.listView)
            assertEquals(listOf("Auto", "192.168.1.8:12345", "[2001:db8::8]:12345"),
                (0 until list.adapter.count).map { list.adapter.getItem(it) })
            popup.dismiss()
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(ReceiverSelection.Auto(group.instanceId), sent!!.selection)

            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4))))
            assertEquals(View.GONE, connection.visibility)
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            val actionRow = send.parent as ViewGroup
            assertEquals("192.168.1.8:12345", (actionRow.getChildAt(0) as TextView).text.toString())
            assertEquals(View.VISIBLE, actionRow.getChildAt(0).visibility)
            assertEquals(1, descendants(card).filterIsInstance<TextView>().count {
                it.isShown && it.text.toString() == "192.168.1.8:12345"
            })
            assertEquals(View.GONE, actionRow.getChildAt(1).visibility)
            assertSame(card, home.findViewWithTag<View>("receiver:${group.instanceId}"))
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4, ipv6))))
            assertEquals(View.VISIBLE, connection.visibility)
            assertEquals("Address: Auto", connection.text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun normalizedGuidRefreshKeepsTheFocusedCardAndActiveStop() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var stopped = 0
        val home = HomeView(activity, {}, {}, {}, { stopped++ }, {}, {})
        activity.setContentView(home)
        try {
            val group = receiver("TV", endpoint("192.168.1.8"))
            home.setReceivers(listOf(group))
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            send.isFocusableInTouchMode = true
            send.requestFocus()
            val upper = group.copy(instanceId = group.instanceId.uppercase(java.util.Locale.ROOT))
            home.setReceivers(listOf(upper))
            assertSame(card, home.findViewWithTag<View>("receiver:${group.instanceId}"))
            assertTrue(send.hasFocus())
            home.render(HomeView.State(sending = true, outgoing = upper.autoTarget()))
            home.setReceivers(emptyList())
            home.setReceivers(listOf(group))
            assertSame(send, button(home, activity.getString(R.string.rc_stop_to, group.name)))
            send.performClick()
            assertEquals(1, stopped)
            assertEquals(1, descendants(home).count { it.tag == "receiver:${group.instanceId}" })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun recreatedActiveExplicitRowRetainsSelectionAfterRediscoveryAndStop() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val second = endpoint("192.168.1.9")
            val group = receiver("TV", first, second)
            val active = HomeView.State(sending = true, outgoing = group.target(second),
                connectedTarget = group.target(second), connectionCandidates = listOf(group.target(second)))
            home.render(active)
            assertEquals("192.168.1.9:12345", text(home, "192.168.1.9:12345").text.toString())
            home.setReceivers(listOf(group))
            assertTrue(button(home, activity.getString(R.string.rc_stop_to, group.name)).isEnabled)
            assertEquals(View.GONE, home.findViewWithTag<View>("receiver_connection").visibility)
            home.setReceivers(listOf(group.copy(endpoints = listOf(first))))
            home.render(HomeView.State())
            val connection = home.findViewWithTag<Button>("receiver_connection")
            assertEquals(View.VISIBLE, connection.visibility)
            assertTrue(connection.text.contains("192.168.1.9:12345 (unavailable)"))
            assertFalse(button(home, activity.getString(R.string.rc_send_to, group.name)).isEnabled)
            home.setReceivers(listOf(group))
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(ReceiverSelection.Explicit(group.instanceId, second), sent!!.selection)
            home.setReceivers(emptyList())
            home.setReceivers(listOf(group))
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(ReceiverSelection.Auto(group.instanceId), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun activeAutoStartsAutoAndExistingRowChoiceIsNotOverwritten() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val second = endpoint("192.168.1.9")
            val group = receiver("TV", first, second)
            home.render(HomeView.State(sending = true, outgoing = group.autoTarget(),
                connectedTarget = group.target(second)))
            home.setReceivers(listOf(group))
            assertEquals(View.GONE, home.findViewWithTag<View>("receiver_connection").visibility)
            home.render(HomeView.State())
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            send.performClick()
            assertEquals(ReceiverSelection.Auto(group.instanceId), sent!!.selection)

            choose(home, 2)
            val active = HomeView.State(sending = true, outgoing = group.target(first))
            home.render(active)
            home.setReceivers(emptyList())
            home.render(active)
            home.setReceivers(listOf(group))
            home.render(HomeView.State())
            send.performClick()
            assertEquals(ReceiverSelection.Explicit(group.instanceId, second), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun portRefreshPreservesPopupOrderWithoutRetargetingExplicitChoice() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val second = endpoint("192.168.1.9")
            val ipv6 = endpoint("2001:db8::8")
            val group = receiver("TV", first, second, ipv6)
            home.setReceivers(listOf(group))
            choose(home, 1)
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            val connection = card.findViewWithTag<Button>("receiver_connection")
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            popup.setSelection(1)

            val refreshed = endpoint(first.host, 54321, seen = 2)
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv6, second, refreshed))))
            val list = checkNotNull(popup.listView)
            assertEquals(listOf("Auto", "192.168.1.8:54321", "192.168.1.9:12345", "[2001:db8::8]:12345"),
                (0 until list.adapter.count).map { list.adapter.getItem(it) })
            assertEquals(1, popup.selectedItemPosition)
            assertTrue(connection.text.contains("12345 (unavailable)"))
            assertFalse(send.isEnabled)
            assertNull(sent)
            assertSame(card, home.findViewWithTag<View>("receiver:${group.instanceId}"))

            list.performItemClick(list.getChildAt(1), 1, 1)
            assertTrue(send.isEnabled)
            send.performClick()
            assertEquals(54321, sent!!.port)
            assertEquals(ReceiverSelection.Explicit(group.instanceId, refreshed), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun pendingAndConfirmedAutoUseReadOnlyTextAndRetainFallbackAcrossDiscoveryLoss() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        var stopped = 0
        val home = HomeView(activity, {}, {}, { sent = it }, { stopped++ }, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("192.168.1.8")
            val second = endpoint("2001:db8::8")
            val group = receiver("TV", first, second)
            val pending = HomeView.State(sending = true, outgoing = group.autoTarget(),
                connectionCandidates = listOf(group.target(first), group.target(second)))
            home.setReceivers(listOf(group))
            val connection = home.findViewWithTag<Button>("receiver_connection")
            connection.isFocusableInTouchMode = true
            connection.requestFocus()
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val oldList = checkNotNull(popup.listView)
            home.render(pending)
            val stop = button(home, activity.getString(R.string.rc_stop_to, group.name))
            val address = (stop.parent as ViewGroup).getChildAt(0) as TextView
            assertFalse(popup.isShowing)
            assertEquals(View.GONE, connection.visibility)
            assertTrue(stop.hasFocus())
            assertEquals(View.VISIBLE, address.visibility)
            assertEquals(activity.getString(R.string.rc_connection_connecting), address.text.toString())
            assertFalse(address.isClickable)
            assertFalse(address.isFocusable)
            oldList.performItemClick(oldList.getChildAt(2), 2, 2)
            connection.performClick()
            assertFalse("An outgoing row cannot reopen its hidden chooser", popup.isShowing)

            val active = pending.copy(connectedTarget = group.target(second))
            home.render(active)
            assertEquals("[2001:db8::8]:12345", address.text.toString())
            home.setReceivers(listOf(group.copy(endpoints = listOf(first))))
            assertEquals("[2001:db8::8]:12345", address.text.toString())
            home.setReceivers(emptyList())
            assertEquals("[2001:db8::8]:12345", address.text.toString())
            assertTrue(stop.isEnabled)
            stop.performClick()
            assertEquals(1, stopped)
            home.setReceivers(listOf(group.copy(endpoints = listOf(first))))
            home.render(HomeView.State())
            assertEquals(View.GONE, connection.visibility)
            assertEquals("192.168.1.8:12345", address.text.toString())
            home.setReceivers(listOf(group))
            assertEquals(View.VISIBLE, connection.visibility)
            assertEquals("Address: Auto", connection.text.toString())
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(ReceiverSelection.Auto(group.instanceId), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun recreatedActiveEndpointUsesCapturedNetworkIdentityWithoutDiscovery() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = endpoint("2001:db8::8", network = 1)
            val second = endpoint("2001:db8::8", network = 2)
            val group = receiver("TV", first, second)
            home.render(HomeView.State(sending = true, outgoing = group.autoTarget(),
                connectedTarget = group.target(second),
                connectionCandidates = listOf(group.target(first), group.target(second))))
            val stop = button(home, activity.getString(R.string.rc_stop_to, group.name))
            val address = (stop.parent as ViewGroup).getChildAt(0) as TextView
            assertEquals(activity.getString(R.string.rc_connection_network,
                "[2001:db8::8]:12345", "${second.interfaceName} / ${second.network}"), address.text.toString())
            home.setReceivers(listOf(group.copy(endpoints = listOf(first))))
            assertEquals(View.GONE, home.findViewWithTag<View>("receiver_connection").visibility)
            assertTrue(address.text.contains("wlan2"))
            assertTrue(stop.isEnabled)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun explicitChoiceSurvivesCollapseAndRestoreButExpiryAndPortChangeRequireUserChoice() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val ipv4 = endpoint("192.168.1.8")
            val ipv6 = endpoint("2001:db8::8")
            val group = receiver("Living room", ipv6, ipv4)
            home.setReceivers(listOf(group))
            choose(home, 2)
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            val connection = card.findViewWithTag<Button>("receiver_connection")
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv6))))
            assertEquals(View.GONE, connection.visibility)
            send.performClick()
            assertEquals(ReceiverSelection.Explicit(group.instanceId, ipv6), sent!!.selection)
            assertEquals(ipv6.port, sent!!.port)
            assertEquals(ipv6.network, sent!!.network)
            home.setReceivers(listOf(group))
            assertEquals("Address: [2001:db8::8]:12345", connection.text.toString())
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4))))
            assertEquals(View.VISIBLE, connection.visibility)
            assertTrue(connection.text.contains("unavailable"))
            assertNull(card.findViewWithTag<View>("receiver_addresses"))
            assertFalse(descendants(card).filterIsInstance<TextView>().any {
                it.isShown && it.text.toString() == "192.168.1.8:12345"
            })
            assertFalse(send.isEnabled)
            assertEquals(View.GONE, (send.parent as ViewGroup).getChildAt(0).visibility)
            connection.performClick()
            val unavailablePopup = ShadowListPopupWindow.getLatestListPopupWindow()
            val unavailableList = checkNotNull(unavailablePopup.listView)
            assertEquals(listOf("Auto", "192.168.1.8:12345"),
                (0 until unavailableList.adapter.count).map { unavailableList.adapter.getItem(it) })
            unavailablePopup.dismiss()
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4, endpoint("2001:db8::8", 54321)))))
            assertTrue(connection.text.contains("12345 (unavailable)"))
            assertFalse(send.isEnabled)
            sent = null
            send.performClick()
            assertNull(sent)
            choose(home, 0)
            assertTrue(send.isEnabled)
            send.performClick()
            assertEquals(ReceiverSelection.Auto(group.instanceId), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun openChooserUpdatesWithoutRetargetingAndTransfersFocusWhenItCollapses() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val ipv4 = endpoint("192.168.1.8")
            val ipv6 = endpoint("2001:db8::8")
            val group = receiver("Living room", ipv4, ipv6)
            home.setReceivers(listOf(group))
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            val connection = card.findViewWithTag<Button>("receiver_connection")
            connection.isFocusableInTouchMode = true
            connection.requestFocus()
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            popup.setSelection(2)
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4, endpoint("2001:db8::8", 54321)))))
            assertTrue(popup.isShowing)
            assertEquals("[2001:db8::8]:54321", checkNotNull(popup.listView).adapter.getItem(2))
            assertEquals("Port refresh preserves the highlighted directory endpoint", 2, popup.selectedItemPosition)
            home.setReceivers(listOf(group.copy(endpoints = listOf(ipv4))))
            assertFalse(popup.isShowing)
            assertEquals(View.GONE, connection.visibility)
            assertTrue(button(home, activity.getString(R.string.rc_send_to, group.name)).hasFocus())
            home.setReceivers(listOf(group))
            connection.performClick()
            assertTrue(popup.isShowing)
            home.setReceivers(emptyList())
            assertFalse(popup.isShowing)
            assertTrue((text(home, activity.getString(R.string.rc_manual_connect)) as Button).hasFocus())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun sameIpOnDifferentNetworksOffersDistinctExactChoices() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val wifi = endpoint("192.168.1.8", network = 1)
            val ethernet = endpoint("192.168.1.8", network = 2)
            val group = receiver("TV", wifi, ethernet)
            home.setReceivers(listOf(group))
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            card.findViewWithTag<Button>("receiver_connection").performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val list = checkNotNull(popup.listView)
            assertNotEquals(list.adapter.getItem(1), list.adapter.getItem(2))
            list.performItemClick(list.getChildAt(1), 1, 1)
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(wifi.network, sent!!.network)
            assertEquals(ReceiverSelection.Explicit(group.instanceId, wifi), sent!!.selection)

            home.setReceivers(listOf(group.copy(endpoints = listOf(ethernet))))
            val connection = card.findViewWithTag<Button>("receiver_connection")
            assertTrue(connection.text.toString().contains("${wifi.interfaceName} / ${wifi.network}"))
            assertFalse(button(home, activity.getString(R.string.rc_send_to, group.name)).isEnabled)
            connection.performClick()
            val unavailablePopup = ShadowListPopupWindow.getLatestListPopupWindow()
            val unavailableList = checkNotNull(unavailablePopup.listView)
            assertEquals(2, unavailableList.adapter.count)
            assertTrue(unavailableList.adapter.getItem(1).toString()
                .contains("${ethernet.interfaceName} / ${ethernet.network}"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun linkLocalChoicesRetainExactInterfaceAndNetworkThroughSelectionAndExpiry() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val wifi = endpoint("fe80::8", network = 1)
            val ethernet = endpoint("fe80::8", network = 2)
            val ipv4 = endpoint("192.168.1.8")
            val global = endpoint("2001:db8::8")
            val group = receiver("TV", wifi, ethernet, global, ipv4)
            home.setReceivers(listOf(group))
            val connection = home.findViewWithTag<Button>("receiver_connection")
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val list = checkNotNull(popup.listView)
            fun label(candidate: Discovery.Endpoint) = activity.getString(R.string.rc_connection_network,
                "[fe80::8]:12345", "${candidate.interfaceName} / ${candidate.network}")
            assertEquals(listOf("Auto", "192.168.1.8:12345", label(wifi), label(ethernet),
                "[2001:db8::8]:12345"), (0 until list.adapter.count).map { list.adapter.getItem(it) })
            list.performItemClick(list.getChildAt(3), 3, 3)
            assertEquals("Address: ${label(ethernet)}", connection.text.toString())
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            send.performClick()
            assertEquals(group.target(ethernet), sent)
            assertSame(ethernet.network, sent!!.network)
            assertSame(ethernet, (sent!!.selection as ReceiverSelection.Explicit).endpoint)
            val connected = sent!!.copy(host = "fe80::8%42")
            home.render(HomeView.State(sending = true, outgoing = sent,
                connectedTarget = connected,
                connectionCandidates = listOf(group.target(wifi), group.target(ethernet))))
            val address = (send.parent as ViewGroup).getChildAt(0) as TextView
            assertEquals(label(ethernet), address.text.toString())
            assertEquals("fe80::8%42", connected.host)
            home.setReceivers(emptyList())
            assertEquals(label(ethernet), address.text.toString())
            home.setReceivers(listOf(group.copy(endpoints = listOf(wifi))))
            home.render(HomeView.State())
            assertTrue(connection.text.contains("${label(ethernet)} (unavailable)"))
            assertFalse(send.isEnabled)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun confirmedLinkLocalDisplayHidesScopeWithoutChangingTargetOrOtherAddresses() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            for ((host, displayed) in listOf(
                "fe80::8%42" to "[fe80::8]:12345",
                "[fe80::8%42]" to "[fe80::8]:12345",
                "febf::8%7" to "[febf::8]:12345",
                "fe80::8%wlan0" to "[fe80::8]:12345",
                "2001:db8::8%42" to "[2001:db8::8%42]:12345",
                "fec0::8%42" to "[fec0::8%42]:12345",
                "192.168.1.8" to "192.168.1.8:12345",
                "tv.example" to "tv.example:12345"
            )) {
                val target = ReceiverTarget(host, 12345, "Manual TV")
                val state = HomeView.State(sending = true, outgoing = target, connectedTarget = target)
                home.render(state)
                val stop = button(home, activity.getString(R.string.rc_stop_to, target.name))
                val address = (stop.parent as ViewGroup).getChildAt(0) as TextView
                assertEquals(host, displayed, address.text.toString())
                assertEquals(host, state.connectedTarget!!.host)
                assertTrue(stop.isEnabled)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun manyAddressesStayInPopupAndKeepWithinFamilyOrderAcrossRefreshes() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val endpoints = (1..5).map { endpoint("192.168.1.$it") } + endpoint("2001:db8::8")
            val group = receiver("TV", *endpoints.toTypedArray())
            home.setReceivers(listOf(group))
            val card = home.findViewWithTag<ViewGroup>("receiver:${group.instanceId}")
            assertNull(card.findViewWithTag<View>("receiver_addresses"))
            assertFalse(descendants(card).filterIsInstance<Button>().any { it.isShown && it.text.startsWith("Show ") })
            val connection = card.findViewWithTag<Button>("receiver_connection")
            connection.performClick()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val expected = listOf("Auto") + endpoints.map {
                if (':' in it.host) "[${it.host}]:${it.port}" else "${it.host}:${it.port}"
            }
            assertEquals(expected, (0 until checkNotNull(popup.listView).adapter.count).map {
                checkNotNull(popup.listView).adapter.getItem(it)
            })
            home.setReceivers(listOf(group.copy(endpoints = endpoints.reversed())))
            assertEquals(expected, (0 until checkNotNull(popup.listView).adapter.count).map {
                checkNotNull(popup.listView).adapter.getItem(it)
            })
            assertTrue(popup.isShowing)
            popup.dismiss()
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun activeManualReceiverKeepsSingleAddressAndStopWithoutDiscovery() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var stopped = 0
        val home = HomeView(activity, {}, {}, {}, { stopped++ }, {}, {})
        activity.setContentView(home)
        try {
            val target = ReceiverTarget("tv.example", 54321, "Manual TV")
            home.render(HomeView.State(sending = true, outgoing = target))
            home.setReceivers(emptyList())
            val stop = button(home, activity.getString(R.string.rc_stop_to, target.name))
            val row = stop.parent as ViewGroup
            assertEquals(activity.getString(R.string.rc_connection_connecting),
                (row.getChildAt(0) as TextView).text.toString())
            home.render(HomeView.State(sending = true, outgoing = target,
                connectedTarget = target.copy(host = "2001:db8::8")))
            assertEquals("[2001:db8::8]:54321", (row.getChildAt(0) as TextView).text.toString())
            assertEquals(View.VISIBLE, row.getChildAt(0).visibility)
            assertEquals(View.GONE, row.getChildAt(1).visibility)
            assertTrue(stop.isEnabled)
            stop.performClick()
            assertEquals(1, stopped)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun equalNamesAreDistinctAndCardRemovalTransfersFocusToNeighborThenManual() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val first = receiver("TV", endpoint("192.168.1.8"))
            val second = receiver("TV", endpoint("192.168.1.9"), id = "1123456789abcdef0123456789abcdef")
            home.setReceivers(listOf(first, second))
            val firstCard = home.findViewWithTag<ViewGroup>("receiver:${first.instanceId}")
            val secondCard = home.findViewWithTag<ViewGroup>("receiver:${second.instanceId}")
            val firstSend = descendants(firstCard).filterIsInstance<Button>().single { it.text == "Send" }
            val secondSend = descendants(secondCard).filterIsInstance<Button>().single { it.text == "Send" }
            assertNotEquals(firstSend.contentDescription, secondSend.contentDescription)
            assertTrue(descendants(firstCard).filterIsInstance<TextView>().any {
                it.visibility == View.VISIBLE && it.text.contains(first.instanceId)
            })
            assertEquals("TV", descendants(firstCard).filterIsInstance<TextView>().first().text.toString())
            firstSend.isFocusableInTouchMode = true
            firstSend.requestFocus()
            home.setReceivers(listOf(second, first))
            assertTrue(firstSend.hasFocus())
            assertTrue((firstCard.parent as ViewGroup).indexOfChild(firstCard) <
                (secondCard.parent as ViewGroup).indexOfChild(secondCard))
            home.setReceivers(listOf(second))
            assertTrue(secondSend.hasFocus())
            home.setReceivers(emptyList())
            assertTrue((text(home, activity.getString(R.string.rc_manual_connect)) as Button).hasFocus())
        } finally { controller.pause().stop().destroy() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longIpv6WrapsWithoutPushingSendOutsideNarrowCardAndPermissionStillGatesSend() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val group = receiver("TV", endpoint("2001:db8:1234:5678:1234:5678:1234:5678"))
            home.setReceivers(listOf(group))
            home.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            home.layout(0, 0, 320, 800)
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            val row = send.parent as ViewGroup
            assertTrue("Send must stay inside the narrow row", send.left >= 0 && send.right <= row.width)
            val address = row.getChildAt(0) as TextView
            assertTrue("Long IPv6 must wrap at ${address.width}px using actual font metrics", address.lineCount > 1)
            home.render(HomeView.State(localNetworkPermissionRequired = true))
            assertFalse(send.isEnabled)
        } finally { controller.pause().stop().destroy() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun connectionFieldShowsChevronAndKeyboardOpensTheExistingChooser() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_RedrainCast)
        controller.setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val group = receiver("TV", endpoint("192.168.1.8"), endpoint("2001:db8::8"))
            home.setReceivers(listOf(group))
            shadowOf(Looper.getMainLooper()).idle()
            val connection = home.findViewWithTag<Button>("receiver_connection")
            val send = button(home, activity.getString(R.string.rc_send_to, group.name))
            assertEquals("Address: Auto", connection.text.toString())
            assertEquals("TV, Address: Auto", connection.contentDescription.toString())
            assertEquals(activity.getColor(R.color.rc_text), connection.currentTextColor)
            assertNotEquals(send.currentTextColor, connection.currentTextColor)
            assertNull(connection.backgroundTintList)
            assertNotNull(connection.foreground)
            val chevron = checkNotNull(connection.compoundDrawablesRelative[2])
            assertTrue(chevron.bounds.width() > 0 && chevron.bounds.height() > 0)
            assertTrue(connection.compoundPaddingEnd >= connection.paddingEnd + chevron.bounds.width())
            assertTrue(connection.width >= connection.compoundPaddingStart + connection.compoundPaddingEnd)
            val image = Bitmap.createBitmap(chevron.bounds.width(), chevron.bounds.height(), Bitmap.Config.ARGB_8888)
            chevron.draw(Canvas(image))
            assertTrue("The selector's chevron must actually draw visible pixels",
                (0 until image.height).any { y -> (0 until image.width).any { x -> image.getPixel(x, y) ushr 24 != 0 } })
            connection.isFocusableInTouchMode = true
            assertTrue(connection.requestFocus())
            connection.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            connection.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            shadowOf(Looper.getMainLooper()).idle()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            assertTrue(popup.isShowing)
            assertSame(connection, popup.anchorView)
            popup.dismiss()
        } finally { controller.pause().stop().destroy() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w280dp-h480dp-mdpi")
    fun popupWrapsCompleteIpv6IdentityInsideNarrowWindow() = assertPopupWraps(1f)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w280dp-h480dp-mdpi")
    fun popupWrapsCompleteIpv6IdentityWithEnlargedFontAndLiveKeyboardSelection() = assertPopupWraps(1.8f)

    private fun assertPopupWraps(fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_RedrainCast)
        controller.setup()
        val activity = controller.get()
        assertEquals(fontScale, activity.resources.configuration.fontScale, 0.01f)
        var sent: ReceiverTarget? = null
        val home = HomeView(activity, {}, {}, { sent = it }, {}, {}, {})
        activity.setContentView(home)
        try {
            val host = "2001:0db8:1234:5678:90ab:cdef:1234:5678"
            val endpoints = (1..12).map {
                Discovery.Endpoint(host, 65535, ShadowNetwork.newInstance(123456780 + it),
                    "ethernet-test$it", Discovery.AddressFamily.IPV6, 1)
            }
            val group = receiver("TV", *endpoints.toTypedArray())
            home.setReceivers(listOf(group))
            shadowOf(Looper.getMainLooper()).idle()
            val connection = home.findViewWithTag<Button>("receiver_connection")
            connection.requestRectangleOnScreen(Rect(0, 0, connection.width, connection.height), true)
            connection.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val popup = ShadowListPopupWindow.getLatestListPopupWindow()
            val list = checkNotNull(popup.listView)
            assertTrue(popup.isShowing)
            val frame = Rect()
            connection.getWindowVisibleDisplayFrame(frame)
            val location = IntArray(2)
            connection.getLocationOnScreen(location)
            val left = location[0] + popup.horizontalOffset
            assertTrue("Popup must fit the narrow window: left=$left width=${popup.width} frame=$frame",
                left >= frame.left && left + popup.width <= frame.right && popup.width <= connection.rootView.width)
            assertTrue("The actual popup list must be laid out", list.width > 0 && list.height > 0)
            assertTrue(list.width <= popup.width)
            assertTrue("The popup height must be bounded by the visible window", list.height <= frame.height())
            list.getLocationOnScreen(location)
            assertTrue("The actual list must fit the visible window",
                location[0] >= frame.left && location[0] + list.width <= frame.right &&
                    location[1] >= frame.top && location[1] + list.height <= frame.bottom)
            assertTrue("Keyboard navigation must leave touch mode and focus the list", list.requestFocusFromTouch())
            popup.setSelection(1)
            list.setSelectionFromTop(1, list.paddingTop)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("The fixture must establish a real keyboard highlight", 1, popup.selectedItemPosition)
            val expected = activity.getString(R.string.rc_connection_network,
                "[$host]:65535", "${endpoints.first().interfaceName} / ${endpoints.first().network}")
            assertEquals(expected, list.adapter.getItem(1))
            val rowContainer = (0 until list.childCount).map { list.getChildAt(it) }.single {
                descendants(it).filterIsInstance<TextView>().any { label -> label.text.toString() == expected }
            }
            val row = descendants(rowContainer).filterIsInstance<TextView>().single { it.text.toString() == expected }
            assertTrue("Endpoint text must wrap: row=${row.width}x${row.height}, " +
                "layout=${row.layout?.width}x${row.layout?.height}, textSize=${row.textSize}, " +
                "textWidth=${row.paint.measureText(expected)}, lines=${row.lineCount}, " +
                "scrolling=${row.isHorizontallyScrollable}, maxLines=${row.maxLines}, " +
                "fontScale=${activity.resources.configuration.fontScale}", row.lineCount > 1)
            val layout = checkNotNull(row.layout)
            assertTrue("Text layout must fit the row's actual content width",
                layout.width <= row.width - row.compoundPaddingLeft - row.compoundPaddingRight)
            assertEquals("The final identity character must be laid out", expected.length,
                layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertEquals("No line may be ellipsized", 0, layout.getEllipsisCount(line))
                assertTrue("No line may overflow horizontally",
                    layout.getLineLeft(line) >= 0f && layout.getLineRight(line) <= layout.width + 0.5f)
            }
            assertTrue("Row height must include every line plus padding",
                row.height >= layout.height + row.compoundPaddingTop + row.compoundPaddingBottom)
            assertTrue("The full row must fit horizontally", row.left >= 0 && row.right <= list.width)
            assertTrue("The full endpoint row must fit vertically",
                rowContainer.top >= 0 && rowContainer.bottom <= list.height)
            assertTrue("Many wrapped rows must remain scrollable", list.canScrollVertically(1))
            println("Popup geometry: fontScale=$fontScale, window=${popup.width}, " +
                "list=${list.width}x${list.height}, row=${row.width}x${row.height}, " +
                "layout=${layout.width}x${layout.height}, lines=${layout.lineCount}, " +
                "lastCharacter=${layout.getLineEnd(layout.lineCount - 1)}/${expected.length}")

            val first = endpoints.first()
            val refreshed = Discovery.Endpoint(first.host, 54321, first.network, first.interfaceName, first.family, 2)
            home.setReceivers(listOf(group.copy(endpoints = listOf(refreshed) + endpoints.drop(1))))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(popup.isShowing)
            assertEquals("Live refresh must preserve the highlighted endpoint", 1, popup.selectedItemPosition)
            assertTrue(checkNotNull(popup.listView).adapter.getItem(1).toString().contains(":54321"))
            popup.onKeyDown(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            popup.onKeyUp(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Keyboard selection must dismiss the popup", popup.isShowing)
            assertTrue(connection.hasFocus())
            button(home, activity.getString(R.string.rc_send_to, group.name)).performClick()
            assertEquals(ReceiverSelection.Explicit(group.instanceId, refreshed), sent!!.selection)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun endpointCopyUsesExactCanonicalAddressAndErrorDismissInvokesOwner() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var dismisses = 0
        val home = HomeView(activity, {}, {}, {}, {}, {}, { dismisses++ })
        activity.setContentView(home)
        try {
            val endpoint = "[fe80::1234%wlan0]:45678"
            val snapshot = HomeView.State(readiness = "READY", endpoints = listOf(endpoint), error = "An actionable error")
            home.render(snapshot)
            val copy = button(home, activity.getString(R.string.rc_copy_endpoint, endpoint))
            home.render(snapshot.copy(detail = "Ready on this network"))
            assertSame(copy, button(home, activity.getString(R.string.rc_copy_endpoint, endpoint)))
            copy.performClick()
            assertEquals(endpoint, activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString())
            (text(home, activity.getString(R.string.rc_dismiss)) as Button).performClick()
            assertEquals(1, dismisses)
            home.render(snapshot.copy(error = null))
            assertEquals(View.GONE, text(home, activity.getString(R.string.rc_error_heading)).parent.let { (it as View).visibility })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun endpointRowsFollowRefreshedAddressOrder() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val ipv6 = "[fe80::1%wlan0]:45678"
            val ipv4 = "192.168.1.3:45678"
            home.render(HomeView.State(endpoints = listOf(ipv6)))
            val ipv6Row = text(home, ipv6).parent as View
            home.render(HomeView.State(endpoints = listOf(ipv4, ipv6)))
            val rows = ipv6Row.parent as ViewGroup
            assertEquals(0, rows.indexOfChild(text(home, ipv4).parent as View))
            assertEquals(1, rows.indexOfChild(ipv6Row))
            home.render(HomeView.State(endpoints = listOf(ipv6, ipv4)))
            assertEquals(0, rows.indexOfChild(ipv6Row))
            assertEquals(1, rows.indexOfChild(text(home, ipv4).parent as View))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun cardsUseLandscapePhoneAndWideTabletColumnsWithoutSqueezingNarrowWindows() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            val density = activity.resources.displayMetrics.density
            fun resize(width: Int, height: Int) {
                repeat(2) {
                    home.measure(
                        View.MeasureSpec.makeMeasureSpec((width * density).toInt(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec((height * density).toInt(), View.MeasureSpec.EXACTLY)
                    )
                    home.layout(0, 0, home.measuredWidth, home.measuredHeight)
                }
            }
            val cards = home.findViewWithTag<LinearLayout>("home_cards")
            val send = home.findViewWithTag<View>("send_card")
            val receive = home.findViewWithTag<View>("receive_card")
            fun assertColumns() {
                assertEquals(LinearLayout.HORIZONTAL, cards.orientation)
                assertEquals(send.width.toDouble(), receive.width.toDouble(), 1.0)
                assertTrue("Card width ${send.width} must be below half the viewport ${home.width}",
                    send.width < home.width / 2)
                assertTrue(receive.left >= send.right)
                assertEquals(send.top, receive.top)
                assertEquals(1f, (send.layoutParams as LinearLayout.LayoutParams).weight, 0f)
            }
            resize(400, 800)
            assertEquals(LinearLayout.VERTICAL, cards.orientation)
            assertTrue(receive.top >= send.bottom)
            resize(760, 360)
            assertColumns()
            resize(600, 340)
            assertColumns()
            resize(600, 800)
            assertEquals(LinearLayout.VERTICAL, cards.orientation)
            resize(900, 1200)
            assertColumns()
            resize(500, 320)
            assertEquals(LinearLayout.VERTICAL, cards.orientation)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun primaryPageWordingMatchesWindowsWhileAndroidPermissionHelpStaysPlatformSpecific() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            for (label in listOf("Send and receive screens.", "Send screen", "Receive screen",
                "Nearby receivers", "Connect by IP : Port", "Connection help")) {
                assertNotNull(text(home, label))
            }
            assertTrue(descendants(home).any { it.contentDescription?.toString() == "Settings" })
            assertTrue(activity.getString(R.string.flow_help).contains("Use Stop on the sender"))
            assertFalse(activity.getString(R.string.flow_help).contains("reveal Stop receiving"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun newErrorsAppearAboveCardsAndReturnToTopOnlyOnce() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val home = HomeView(activity, {}, {}, {}, {}, {}, {})
        activity.setContentView(home)
        try {
            home.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
            home.layout(0, 0, 400, 500)
            home.scrollTo(0, 100)
            assertTrue(home.scrollY > 0)
            val snapshot = HomeView.State(error = "Action failed")
            home.render(snapshot)
            shadowOf(Looper.getMainLooper()).idle()
            val error = home.findViewWithTag<View>("home_error")
            val cards = home.findViewWithTag<View>("home_cards")
            val body = error.parent as ViewGroup
            assertTrue(body.indexOfChild(error) < body.indexOfChild(cards))
            assertEquals(View.VISIBLE, error.visibility)
            assertEquals(0, home.scrollY)
            home.scrollTo(0, 100)
            home.render(snapshot.copy(status = "Idle"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Polling must not keep pulling users back to the same error", 100, home.scrollY)
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(qualifiers = "night") fun nightThemeUsesReadableDarkSurfaces() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_RedrainCast)
        controller.setup()
        try {
            val activity = controller.get()
            assertNotEquals(activity.getColor(R.color.rc_background), activity.getColor(R.color.rc_text))
            val home = HomeView(activity, {}, {}, {}, {}, {}, {})
            activity.setContentView(home)
            home.render(HomeView.State(readiness = "READY"))
            assertEquals(activity.getColor(R.color.rc_ready), text(home, activity.getString(R.string.rc_ready)).currentTextColor)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
