package dev.redrain.cast.diagnostics

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

internal object LiveSummarySettings {
    const val destination = "Live collectors reachable on the explicitly selected network; peers are not authenticated."
    const val retention = "In-memory capture may retire sooner and is limited to 120 seconds after finalization. " +
        "External collector files and their retention are outside this app's control and may be unknown."

    fun collection(
        activity: Activity,
        snapshot: LiveSummaryConsent.Snapshot?,
        choices: () -> List<LiveNetworkChoice>,
        grant: (Long, String, String, Boolean, Boolean) -> Unit,
        revoke: (Long) -> Unit,
        onError: (Exception) -> Unit
    ): AlertDialog {
        val form = Form(activity, choices)
        form.text(when {
            snapshot == null -> "Collection permission: inactive"
            snapshot.display.collecting -> "Collection: active (incomplete evidence)"
            else -> "Collection permission: enabled; collection inactive"
        })
        form.text(snapshot?.display?.destination ?: destination)
        form.text(snapshot?.display?.retention ?: retention)
        form.text(LiveSummaryRuntime.testIdentityDisplay())
        val delegation = form.check("I permit delegated receiver evidence and collection by a reachable live collector.")
        val risk = form.check("I acknowledge the plaintext, unauthenticated network and retention risks.")
        val prompt = form.dialog("Live-summary collection (incomplete)")
            .setPositiveButton("Enable live-only listeners", null)
            .setNegativeButton(if (snapshot == null) "Close" else "Revoke permission", null).create()
        show(prompt)
        run {
            val enable = prompt.getButton(AlertDialog.BUTTON_POSITIVE)
            fun update() {
                enable.isEnabled = LiveSummaryFeature.available && snapshot == null &&
                    form.selected() != null && delegation.isChecked && risk.isChecked
            }
            form.changed = ::update
            delegation.setOnCheckedChangeListener { _, _ -> update() }
            risk.setOnCheckedChangeListener { _, _ -> update() }
            enable.setOnClickListener {
                try {
                    val choice = form.selected() ?: throw DiagnosticError("PERMISSION_REQUIRED")
                    grant(choice.networkHandle, destination, retention, delegation.isChecked, risk.isChecked)
                    prompt.dismiss()
                } catch (error: Exception) { onError(error) }
            }
            prompt.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                try {
                    snapshot?.let { revoke(it.epoch) }
                    prompt.dismiss()
                } catch (error: Exception) { onError(error) }
            }
            update()
        }
        return prompt
    }

    fun cast(
        activity: Activity,
        choices: () -> List<LiveNetworkChoice>,
        chosen: (Long) -> Unit,
        onError: (Exception) -> Unit
    ): AlertDialog {
        val form = Form(activity, choices)
        val risk = form.check("I accept the probe, startup and control-routing risks for this cast only.")
        val prompt = form.dialog("Send with a live-summary probe")
            .setPositiveButton("Opt in for this cast", null)
            .setNegativeButton(android.R.string.cancel, null).create()
        show(prompt)
        run {
            val send = prompt.getButton(AlertDialog.BUTTON_POSITIVE)
            fun update() {
                send.isEnabled = LiveSummaryFeature.available && risk.isChecked && form.selected() != null
            }
            form.changed = ::update
            risk.setOnCheckedChangeListener { _, _ -> update() }
            send.setOnClickListener {
                try {
                    if (!LiveSummaryFeature.available) throw DiagnosticError("STATE_UNAVAILABLE")
                    if (!risk.isChecked) throw DiagnosticError("PERMISSION_REQUIRED")
                    val choice = form.selected() ?: throw DiagnosticError("PERMISSION_REQUIRED")
                    prompt.dismiss()
                    chosen(choice.networkHandle)
                }
                catch (error: Exception) { onError(error) }
            }
            update()
        }
        return prompt
    }

    private fun show(prompt: AlertDialog): AlertDialog {
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.show()
        return prompt
    }

    private class Form(activity: Activity, choices: () -> List<LiveNetworkChoice>) {
        private val available = if (LiveSummaryFeature.available) choices() else emptyList()
        private val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        private val scroll = ScrollView(activity).apply { addView(body) }
        private val network = Spinner(activity)
        var changed: () -> Unit = {}

        init {
            if (!LiveSummaryFeature.available) text(LiveSummaryFeature.unavailableReason)
            text(LiveSummaryFeature.disclosure)
            text("Explicitly select a verified permitted network; no default route is selected.")
            network.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Choose a network") + available.map { "${it.interfaceName} (interface ${it.interfaceIndex})" })
            network.isEnabled = LiveSummaryFeature.available && available.isNotEmpty()
            network.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?,
                                            position: Int, id: Long) { changed() }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { changed() }
            }
            body.addView(network)
            if (LiveSummaryFeature.available && available.isEmpty())
                text("No verified permitted network is available. Live operation remains unavailable.")
        }

        fun text(value: String) { body.addView(TextView(body.context).apply { text = value }) }
        fun check(value: String): CheckBox = CheckBox(body.context).apply {
            text = value
            isEnabled = LiveSummaryFeature.available
            body.addView(this)
        }
        fun selected(): LiveNetworkChoice? = available.getOrNull(network.selectedItemPosition - 1)
        fun dialog(title: String): AlertDialog.Builder =
            AlertDialog.Builder(body.context).setTitle(title).setView(scroll)
    }
}
