package dev.redrain.cast

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.net.InetAddresses
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListPopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.screencopy.sender.Discovery
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.ReceiverSelection

class HomeView(
    private val activity: Activity,
    onSettings: () -> Unit,
    private val onManualConnect: () -> Unit,
    private val onSend: (ReceiverTarget) -> Unit,
    private val onStopSending: () -> Unit,
    onHelp: () -> Unit,
    onDismissError: () -> Unit
) : ScrollView(activity) {
    data class State(
        val readiness: String = "STARTING",
        val detail: String = "",
        val endpoints: List<String> = emptyList(),
        val sending: Boolean = false,
        val receiving: Boolean = false,
        val outgoing: ReceiverTarget? = null,
        val status: String = "",
        val error: String? = null,
        val settingsSummary: String = "",
        val localNetworkPermissionRequired: Boolean = false,
        val connectedTarget: ReceiverTarget? = null,
        val connectionCandidates: List<ReceiverTarget> = emptyList()
    )

    private var state = State()
    var onLocalNetworkPermission: () -> Unit = {}
    private var receivers = emptyList<Discovery.ReceiverGroup>()
    private val body = column()
    private val cards = LinearLayout(activity)
    private val sendCard = card()
    private val receiveCard = card()
    private val nearby = column()
    private val empty = column()
    private val summary = text("", secondary = true)
    private val status = text("", secondary = true)
    private val manual = button(R.string.rc_manual_connect) {
        if (state.localNetworkPermissionRequired) onLocalNetworkPermission() else onManualConnect()
    }
    private val networkPermission = button(R.string.flow_network_permission_action) { onLocalNetworkPermission() }
    private val readiness = text("", 15f, bold = true)
    private val detail = text("", secondary = true)
    private val banner = column()
    private val addresses = column()
    private val noAddresses = text(activity.getString(R.string.rc_no_endpoints), secondary = true)
    private val errorCard = card()
    private val errorMessage = text("")
    private val receiverRows = linkedMapOf<String, ReceiverRow>()
    private val endpointRows = linkedMapOf<String, View>()
    private var wide: Boolean? = null

    init {
        isFillViewport = true
        clipToPadding = false
        setBackgroundColor(activity.getColor(R.color.rc_background))
        body.setPadding(dp(20), dp(24), dp(20), dp(24))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val identity = column().apply {
            addView(text(activity.getString(R.string.rc_app_name), 30f, bold = true))
            addView(text(activity.getString(R.string.rc_subtitle), secondary = true))
        }
        header.addView(identity, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(ImageButton(activity).apply {
            setImageResource(R.drawable.rc_gear)
            contentDescription = activity.getString(R.string.rc_settings_button)
            val ripple = android.util.TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { onSettings() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        body.addView(header)
        body.addView(cards, spaced(top = 24))
        cards.tag = "home_cards"
        sendCard.tag = "send_card"
        receiveCard.tag = "receive_card"
        cards.addView(sendCard)
        cards.addView(receiveCard)
        arrangeCards(false)

        sendCard.addView(text(activity.getString(R.string.rc_send_heading), 24f, bold = true))
        sendCard.addView(text(activity.getString(R.string.rc_send_description), secondary = true), spaced(top = 8))
        sendCard.addView(text(activity.getString(R.string.rc_nearby), 17f, bold = true), spaced(top = 24))
        sendCard.addView(text(activity.getString(R.string.rc_discovery_hint), 14f, secondary = true), spaced(top = 4))
        empty.setBackgroundResource(R.drawable.rc_row)
        empty.setPadding(dp(16), dp(16), dp(16), dp(16))
        empty.addView(text(activity.getString(R.string.rc_no_receivers), bold = true))
        empty.addView(text(activity.getString(R.string.rc_no_receivers_detail), secondary = true), spaced(top = 6))
        sendCard.addView(empty, spaced(top = 12))
        sendCard.addView(nearby, spaced(top = 4))
        sendCard.addView(manual, spaced(top = 12))
        sendCard.addView(summary, spaced(top = 8))
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        sendCard.addView(status, spaced(top = 8))

        receiveCard.addView(text(activity.getString(R.string.rc_receive_heading), 24f, bold = true))
        receiveCard.addView(text(activity.getString(R.string.rc_receive_description), secondary = true), spaced(top = 8))
        banner.setPadding(dp(16), dp(16), dp(16), dp(16))
        banner.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        banner.addView(readiness)
        banner.addView(detail, spaced(top = 6))
        receiveCard.addView(banner, spaced(top = 20))
        networkPermission.tag = "local_network_permission"
        networkPermission.visibility = View.GONE
        receiveCard.addView(networkPermission, spaced(top = 12))
        receiveCard.addView(text(activity.getString(R.string.rc_device_name), 14f, secondary = true), spaced(top = 20))
        receiveCard.addView(text(Build.MODEL, 18f, bold = true), spaced(top = 4))
        receiveCard.addView(text(activity.getString(R.string.rc_endpoints), 14f, secondary = true), spaced(top = 20))
        receiveCard.addView(noAddresses, spaced(top = 8))
        receiveCard.addView(addresses, spaced(top = 4))

        errorCard.setBackgroundResource(R.drawable.rc_error)
        errorCard.tag = "home_error"
        errorCard.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        errorCard.addView(text(activity.getString(R.string.rc_error_heading), 18f, bold = true).apply {
            setTextColor(activity.getColor(R.color.rc_error))
        })
        errorMessage.setTextIsSelectable(true)
        errorMessage.minHeight = dp(48)
        errorCard.addView(errorMessage, spaced(top = 8))
        errorCard.addView(button(R.string.rc_dismiss, onDismissError), spaced(top = 8))
        body.addView(errorCard, 1, spaced(top = 16))

        val footer = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        footer.addView(text(activity.getString(R.string.rc_version, BuildConfig.VERSION_NAME), 13f, secondary = true))
        footer.addView(button(R.string.rc_help, onHelp))
        body.addView(footer, spaced(top = 24))
        render(state)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val widthDp = width / resources.displayMetrics.density
        arrangeCards(widthDp >= 840f || widthDp >= 600f && height > 0 && width > height)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrangeCards(isWide: Boolean) {
        if (wide == isWide) return
        wide = isWide
        cards.orientation = if (isWide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        sendCard.layoutParams = LinearLayout.LayoutParams(if (isWide) 0 else -1, -2, if (isWide) 1f else 0f)
        receiveCard.layoutParams = LinearLayout.LayoutParams(if (isWide) 0 else -1, -2, if (isWide) 1f else 0f).apply {
            if (isWide) marginStart = dp(16) else topMargin = dp(16)
        }
    }

    fun render(state: State) {
        val revealError = !state.error.isNullOrBlank() && state.error != this.state.error
        this.state = state
        val label = when (state.readiness) {
            "READY" -> R.string.rc_ready
            "PAUSED" -> R.string.rc_paused
            "CONNECTING" -> R.string.rc_connecting
            "BUSY" -> R.string.rc_busy
            "UNAVAILABLE" -> R.string.rc_unavailable
            "NO NETWORK" -> R.string.rc_no_network
            "PERMISSION REQUIRED" -> R.string.flow_network_permission_title
            "RECEIVING", "PLAYING" -> R.string.rc_receiving
            else -> R.string.rc_starting
        }
        readiness.setText(label)
        val ready = state.readiness == "READY"
        banner.setBackgroundResource(if (ready) R.drawable.rc_ready else R.drawable.rc_row)
        readiness.setTextColor(activity.getColor(if (ready) R.color.rc_ready else R.color.rc_text))
        detail.text = state.detail
        detail.visibility = if (state.detail.isBlank()) GONE else VISIBLE
        networkPermission.visibility = if (state.localNetworkPermissionRequired) VISIBLE else GONE
        manual.setText(if (state.localNetworkPermissionRequired) R.string.flow_network_permission_action else R.string.rc_manual_connect)
        summary.text = state.settingsSummary
        summary.visibility = if (state.settingsSummary.isBlank()) GONE else VISIBLE
        status.text = state.status
        status.visibility = if (state.status.isBlank()) GONE else VISIBLE
        if (errorMessage.text.toString() != state.error.orEmpty()) errorMessage.text = state.error
        errorCard.visibility = if (state.error.isNullOrBlank()) GONE else VISIBLE
        if (revealError) post {
            if (this.state.error == state.error && errorCard.visibility == VISIBLE) scrollTo(0, 0)
        }
        manual.isEnabled = !state.sending && !state.receiving && state.outgoing == null
        renderEndpoints(state.endpoints.distinct())
        renderReceivers()
    }

    fun setReceivers(receivers: List<Discovery.ReceiverGroup>) {
        this.receivers = receivers.distinctBy { it.instanceId.lowercase(java.util.Locale.ROOT) }
        renderReceivers()
    }

    private fun receiverKey(target: ReceiverTarget): String = when (val selection = target.selection) {
        is ReceiverSelection.Auto -> selection.instanceId.lowercase(java.util.Locale.ROOT)
        is ReceiverSelection.Explicit -> selection.instanceId.lowercase(java.util.Locale.ROOT)
        null -> "manual:${target.host}:${target.port}"
    }

    private fun renderReceivers() {
        val current = receivers.associateByTo(linkedMapOf()) { it.instanceId.lowercase(java.util.Locale.ROOT) }
        val activeKey = state.outgoing?.let(::receiverKey)
        val obsolete = receiverRows.keys.filter { it !in current && it != activeKey }
        val oldOrder = receiverRows.keys.toList()
        val focusedIndex = oldOrder.indexOfFirst { it in obsolete && receiverRows.getValue(it).ownsFocus() }
        for (key in obsolete) {
            val row = receiverRows.remove(key)!!
            row.dismissChooser()
            nearby.removeView(row.view)
        }
        for ((key, receiver) in current) {
            val row = receiverRows.getOrPut(key) {
                ReceiverRow(key).also { nearby.addView(it.view, spaced(top = 8)) }
            }
            val nameCount = current.values.count { it.name == receiver.name } +
                if (activeKey !in current && state.outgoing?.name == receiver.name) 1 else 0
            row.render(receiver, nameCount > 1)
        }
        state.outgoing?.let { target ->
            if (activeKey !in current) {
                val row = receiverRows.getOrPut(receiverKey(target)) {
                    ReceiverRow(receiverKey(target)).also { nearby.addView(it.view, spaced(top = 8)) }
                }
                row.renderActive(target, current.values.any { it.name == target.name })
            }
        }
        if (focusedIndex >= 0) {
            val surviving = receiverRows.values.toList()
            val neighbor = surviving.getOrNull(focusedIndex.coerceAtMost(surviving.lastIndex))
            if (neighbor == null || !neighbor.focusAction()) focusControl(manual)
        }
        empty.visibility = if (receiverRows.isEmpty()) VISIBLE else GONE
    }

    private fun focusControl(view: View): Boolean = view.requestFocusFromTouch()

    private inner class ReceiverRow(private val key: String) {
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(8), dp(12))
            setBackgroundResource(R.drawable.rc_row)
            tag = "receiver:$key"
        }
        private val name = text("", 17f, bold = true)
        private val availability = text("", 13f, secondary = true)
        private val description = text("", 13f, secondary = true)
        private val identity = text("", 13f, secondary = true)
        private val chooser = ListPopupWindow(activity)
        private val adapter = object : ArrayAdapter<String>(activity, 0) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                // API 30 DropDownListView forces horizontal scrolling on direct TextView rows.
                val row = convertView as? FrameLayout ?: FrameLayout(activity).apply {
                    addView(TextView(activity), FrameLayout.LayoutParams(-1, -2))
                    layoutParams = android.widget.AbsListView.LayoutParams(-1, -2)
                }
                (row.getChildAt(0) as TextView).apply {
                    setSingleLine(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    setHorizontallyScrolling(false)
                    textSize = 16f
                    setTextColor(activity.getColor(R.color.rc_text))
                    gravity = Gravity.CENTER_VERTICAL
                    textDirection = if (position == 0) View.TEXT_DIRECTION_INHERIT else View.TEXT_DIRECTION_LTR
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    minHeight = dp(48)
                    text = getItem(position)
                }
                return row
            }
        }
        private var options = emptyList<Discovery.Endpoint?>()
        private var group: Discovery.ReceiverGroup? = null
        private var explicit: Discovery.Endpoint? =
            (state.outgoing?.takeIf { receiverKey(it) == key }?.selection as? ReceiverSelection.Explicit)?.endpoint
        private var selected = false
        private val connection = Button(activity).apply {
            setText(R.string.rc_connection_auto)
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            minimumHeight = dp(48)
            minimumWidth = dp(48)
            backgroundTintList = null
            setBackgroundResource(R.drawable.rc_card)
            val ripple = android.util.TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            foreground = activity.getDrawable(ripple.resourceId)
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(activity.getColor(R.color.rc_text_secondary), activity.getColor(R.color.rc_text))
            ))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.rc_chevron_down, 0)
            compoundDrawablePadding = dp(8)
            setOnClickListener { openChooser() }
        }
        private val action: Button = button(R.string.rc_send) {
            if (selected) onStopSending() else {
                val current = group
                if (current != null && action.isEnabled && validChoice(current.endpoints)) {
                    onSend(explicit?.let(current::target) ?: current.autoTarget())
                }
            }
        }

        init {
            val header = LinearLayout(activity).apply { gravity = Gravity.TOP }
            header.addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            header.addView(availability, LinearLayout.LayoutParams(-2, -2))
            view.addView(header, spaced())
            view.addView(identity, spaced(top = 4))
            val addressAction = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            description.textDirection = View.TEXT_DIRECTION_LTR
            addressAction.addView(description, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addressAction.addView(connection, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addressAction.addView(action, LinearLayout.LayoutParams(-2, -2))
            view.addView(addressAction, spaced(top = 4))
            chooser.anchorView = connection
            connection.tag = "receiver_connection"
            chooser.isModal = true
            chooser.inputMethodMode = ListPopupWindow.INPUT_METHOD_NOT_NEEDED
            chooser.setAdapter(adapter)
            chooser.setOnItemClickListener { _, _, position, _ ->
                if (selected) return@setOnItemClickListener
                explicit = options[position]
                chooser.dismiss()
                group?.let { render(it, identity.visibility == VISIBLE) }
                if (connection.visibility == VISIBLE) focusControl(connection) else focusAction()
            }
        }

        private fun validChoice(endpoints: List<Discovery.Endpoint>) =
            explicit?.let { choice -> endpoints.any { it == choice && it.port == choice.port } } ?: endpoints.isNotEmpty()

        private fun sameDirectoryEndpoint(first: Discovery.Endpoint, second: Discovery.Endpoint) =
            first.addressBytes == second.addressBytes && first.network == second.network &&
                first.interfaceName == second.interfaceName

        private fun ordered(endpoints: List<Discovery.Endpoint>): List<Discovery.Endpoint> {
            val previous = options.filterNotNull()
            val stable = previous.mapNotNull { old ->
                endpoints.firstOrNull { sameDirectoryEndpoint(it, old) }
            } + endpoints.filter { candidate -> previous.none { sameDirectoryEndpoint(it, candidate) } }
            return stable.sortedBy { if (it.family == Discovery.AddressFamily.IPV4) 0 else 1 }
        }

        private fun endpointLabel(candidate: Discovery.Endpoint, endpoints: List<Discovery.Endpoint>,
            address: String = endpoint(candidate.host, candidate.port)): String {
            return if (endpoints.count { it.addressBytes == candidate.addressBytes && it.port == candidate.port } > 1)
                activity.getString(R.string.rc_connection_network, address, "${candidate.interfaceName} / ${candidate.network}")
            else address
        }

        private fun activeAddress(endpoints: List<Discovery.Endpoint>): String {
            val connected = state.connectedTarget ?: return activity.getString(R.string.rc_connection_connecting)
            val address = endpoint(connected.host, connected.port)
            val chosen = (connected.selection as? ReceiverSelection.Explicit)?.endpoint ?: return address
            val captured = state.connectionCandidates.mapNotNull {
                (it.selection as? ReceiverSelection.Explicit)?.endpoint
            }
            return endpointLabel(chosen, (captured + endpoints + chosen).distinct(), address)
        }

        fun render(receiver: Discovery.ReceiverGroup, duplicateName: Boolean) {
            group = receiver
            selected = state.outgoing?.let(::receiverKey) == key
            name.text = receiver.name
            identity.text = activity.getString(R.string.rc_receiver_identity, key)
            identity.visibility = if (duplicateName) VISIBLE else GONE
            availability.setText(
                if (selected) R.string.rc_selected else if (receiver.state == "available") R.string.rc_available else R.string.rc_busy
            )
            val endpoints = ordered(receiver.endpoints)
            val valid = validChoice(endpoints)
            val labelEndpoints = (endpoints + listOfNotNull(explicit)).distinct()
            val showChooser = !selected && (endpoints.size > 1 || explicit != null && !valid)
            val popupWasShowing = chooser.isShowing
            val highlighted = options.getOrNull(chooser.selectedItemPosition)
            val chooserFocused = connection.hasFocus() || popupWasShowing
            if (!showChooser || selected) dismissChooser()
            connection.visibility = if (showChooser) VISIBLE else GONE
            description.visibility = if (showChooser) GONE else VISIBLE
            description.text = when {
                selected -> activeAddress(endpoints)
                showChooser -> ""
                else -> endpoints.firstOrNull()?.let { endpoint(it.host, it.port) }.orEmpty()
            }
            val choiceLabel = explicit?.let { endpointLabel(it, labelEndpoints) }
                ?: activity.getString(R.string.rc_connection_auto)
            val displayedChoice = if (valid || explicit == null) choiceLabel
                else activity.getString(R.string.rc_connection_unavailable, choiceLabel)
            connection.text = activity.getString(R.string.rc_connection, displayedChoice)
            val accessibleName = if (duplicateName) "${receiver.name}, ${identity.text}" else receiver.name
            connection.contentDescription = "$accessibleName, ${connection.text}"
            connection.isEnabled = !selected
            options = listOf(null) + endpoints
            adapter.clear()
            adapter.addAll(listOf(activity.getString(R.string.rc_connection_auto)) +
                endpoints.map { endpointLabel(it, labelEndpoints) })
            adapter.notifyDataSetChanged()
            if (popupWasShowing && showChooser && !selected) {
                openChooser()
                val position = if (highlighted == null) 0 else options.indexOfFirst {
                    it != null && sameDirectoryEndpoint(it, highlighted)
                }.coerceAtLeast(0)
                chooser.setSelection(position)
            }
            action.setText(if (selected) R.string.rc_stop else R.string.rc_send)
            action.contentDescription = activity.getString(
                if (selected) R.string.rc_stop_to else R.string.rc_send_to, accessibleName
            )
            action.isEnabled = selected || (!state.sending && !state.receiving && state.outgoing == null &&
                !state.localNetworkPermissionRequired && receiver.state == "available" && valid)
            if (chooserFocused && (!showChooser || selected)) {
                if (!focusAction()) focusControl(manual)
            }
        }

        private fun openChooser() {
            if (selected) return
            val frame = Rect()
            connection.getWindowVisibleDisplayFrame(frame)
            val location = IntArray(2)
            val root = connection.rootView
            root.getLocationOnScreen(location)
            if (root.width > 0) {
                frame.left = maxOf(frame.left, location[0])
                frame.right = minOf(frame.right, location[0] + root.width)
            }
            val inset = minOf(dp(8), (frame.width() / 4).coerceAtLeast(0))
            frame.inset(inset, 0)
            chooser.width = connection.width.coerceAtLeast(dp(320)).coerceAtMost(frame.width().coerceAtLeast(1))
            connection.getLocationOnScreen(location)
            val left = location[0].coerceIn(frame.left, maxOf(frame.left, frame.right - chooser.width))
            chooser.horizontalOffset = left - location[0]
            chooser.show()
        }

        fun dismissChooser() = chooser.dismiss()

        fun ownsFocus() = view.hasFocus() || chooser.isShowing

        fun focusAction(): Boolean = if (action.isEnabled) focusControl(action)
            else connection.visibility == VISIBLE && connection.isEnabled && focusControl(connection)

        fun renderActive(target: ReceiverTarget, duplicateName: Boolean) {
            val transferFocus = connection.hasFocus() || chooser.isShowing
            group = null
            selected = true
            dismissChooser()
            name.text = target.name
            identity.text = activity.getString(R.string.rc_receiver_identity, key)
            identity.visibility = if (duplicateName) VISIBLE else GONE
            availability.setText(R.string.rc_selected)
            connection.visibility = GONE
            description.visibility = VISIBLE
            description.text = activeAddress(emptyList())
            action.setText(R.string.rc_stop)
            val accessibleName = if (duplicateName) "${target.name}, ${identity.text}" else target.name
            action.contentDescription = activity.getString(R.string.rc_stop_to, accessibleName)
            action.isEnabled = true
            if (transferFocus) focusAction()
        }
    }

    private fun renderEndpoints(endpoints: List<String>) {
        for (endpoint in endpointRows.keys.filter { it !in endpoints }) {
            addresses.removeView(endpointRows.remove(endpoint))
        }
        for ((index, endpoint) in endpoints.withIndex()) {
            val existing = endpointRows[endpoint]
            if (existing != null) {
                if (addresses.indexOfChild(existing) != index) {
                    addresses.removeView(existing)
                    addresses.addView(existing, index)
                }
                continue
            }
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.rc_row)
                setPadding(dp(12), dp(4), dp(4), dp(4))
            }
            row.addView(text(endpoint, 16f).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                textDirection = View.TEXT_DIRECTION_LTR
                minHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(button(R.string.rc_copy) {
                activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText(activity.getString(R.string.rc_clipboard_label), endpoint)
                )
                Toast.makeText(activity, R.string.rc_copied, Toast.LENGTH_SHORT).show()
            }.apply {
                contentDescription = activity.getString(R.string.rc_copy_endpoint, endpoint)
            }, LinearLayout.LayoutParams(-2, -2))
            endpointRows[endpoint] = row
            addresses.addView(row, index, spaced(top = 8))
        }
        noAddresses.visibility = if (endpoints.isEmpty()) VISIBLE else GONE
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun card() = column().apply {
        setBackgroundResource(R.drawable.rc_card)
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }

    private fun text(value: String, size: Float = 16f, secondary: Boolean = false, bold: Boolean = false) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(activity.getColor(if (secondary) R.color.rc_text_secondary else R.color.rc_text))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (bold && size >= 18f) isAccessibilityHeading = true
        }

    private fun button(label: Int, action: () -> Unit) = Button(activity).apply {
        setText(label)
        isAllCaps = false
        minHeight = dp(48)
        minimumHeight = dp(48)
        minimumWidth = dp(48)
        val disabled = activity.getColor(R.color.rc_text_secondary)
        val accent = activity.getColor(R.color.rc_accent)
        backgroundTintList = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(disabled, accent))
        setTextColor(activity.getColor(R.color.rc_on_accent))
        setOnClickListener { action() }
    }

    private fun spaced(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(top)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun endpoint(host: String, port: Int): String {
        val literal = host.removeSurrounding("[", "]")
        val unscoped = literal.substringBefore('%')
        val displayHost = if ('%' in literal && ':' in literal &&
            InetAddresses.isNumericAddress(unscoped) &&
            InetAddresses.parseNumericAddress(unscoped).isLinkLocalAddress) {
            if (host.startsWith("[")) "[$unscoped]" else unscoped
        } else host
        return if (':' in displayHost && !displayHost.startsWith("[")) "[$displayHost]:$port" else "$displayHost:$port"
    }
}
