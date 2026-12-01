package dev.redrain.cast.diagnostics

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.Spinner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.nio.channels.DatagramChannel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LiveSummarySettingsTest {
    @Test fun api30GlobalUdpBindingReportsUnavailableBeforeOpeningSocket() {
        Mockito.mockStatic(DatagramChannel::class.java).use { channels ->
            val result = LiveGlobalUdpBinding.open(27185, Long.MAX_VALUE)
            assertTrue(result is LiveBindingResult.Unavailable)
            assertEquals(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE,
                (result as LiveBindingResult.Unavailable).reason)
            channels.verifyNoInteractions()
        }
    }

    private val choice = LiveNetworkChoice(networkHandle = 1, interfaceName = "test", interfaceIndex = 1,
        localAddress = 0x0a000002L, networkGeneration = 1)

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()

    @Test fun enabledProbeRequiresExplicitNetworkAndFreshRiskAcknowledgement() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        var selected: Long? = null
        val dialog = LiveSummarySettings.cast(controller.get(), { listOf(choice) },
            { selected = it }, { throw AssertionError(it) })
        try {
            val views = descendants(dialog.window!!.decorView)
            val network = views.filterIsInstance<Spinner>().single()
            val risk = views.filterIsInstance<CheckBox>().single()
            val send = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            assertFalse(send.isEnabled)
            risk.isChecked = true
            assertFalse(send.isEnabled)
            network.setSelection(1)
            network.onItemSelectedListener!!.onItemSelected(network, null, 1, 1)
            assertTrue(send.isEnabled)
            send.performClick()
            assertEquals(1L, selected)
        } finally {
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun collectionRequiresBothAcknowledgementsAndDoesNotSelectDefaultNetwork() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        var grants = 0
        val dialog = LiveSummarySettings.collection(controller.get(), null, { listOf(choice) },
            { handle, destination, retention, delegation, risk ->
                assertEquals(1L, handle)
                assertEquals(LiveSummarySettings.destination, destination)
                assertEquals(LiveSummarySettings.retention, retention)
                assertTrue(delegation && risk)
                grants++
            }, { throw AssertionError("No permission to revoke") }, { throw AssertionError(it) })
        try {
            val views = descendants(dialog.window!!.decorView)
            val network = views.filterIsInstance<Spinner>().single()
            val checks = views.filterIsInstance<CheckBox>()
            val enable = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            checks.forEach { it.isChecked = true }
            assertFalse(enable.isEnabled)
            network.setSelection(1)
            network.onItemSelectedListener!!.onItemSelected(network, null, 1, 1)
            checks.first().isChecked = false
            assertFalse(enable.isEnabled)
            checks.first().isChecked = true
            assertTrue(enable.isEnabled)
            enable.performClick()
            assertEquals(1, grants)
        } finally {
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun absentPermittedNetworkCannotBeOverriddenByRiskAcknowledgement() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val dialog = LiveSummarySettings.cast(controller.get(), { emptyList() },
            { throw AssertionError("No permitted network") }, { throw AssertionError(it) })
        try {
            val views = descendants(dialog.window!!.decorView)
            views.filterIsInstance<CheckBox>().single().isChecked = true
            assertFalse(views.filterIsInstance<Spinner>().single().isEnabled)
            assertFalse(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        } finally {
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }
}
