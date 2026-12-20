/*
 * This file is part of Child Monitor (v2.1 fork).
 * Modified 2026: Modernized parent listening UI with truthful connection states,
 * live "Other Parents Listening" controls (Hold-to-Talk Walkie-Talkie + Full-Duplex Call),
 * automatic 4-digit PIN pairing dialog, and safe screen-off background persistence.
 *
 * Child Monitor is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Bundle
import android.os.IBinder
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class ListenActivity : AppCompatActivity() {

    private var listenService: ListenService? = null
    private var isBound = false
    private var pinDialog: AlertDialog? = null

    private var renderedOtherListeners: List<Protocol.ListenerInfo> = emptyList()
    private val otherParentRows = LinkedHashMap<String, View>()

    // Remember pending call/accept action if we had to ask for RECORD_AUDIO permission first
    private var pendingMicAction: (() -> Unit)? = null

    private lateinit var connectedTo: TextView
    private lateinit var connectedAddress: TextView
    private lateinit var textStatus: TextView
    private lateinit var alarmBannerCard: View
    private lateinit var incomingSpeakerBanner: View
    private lateinit var incomingSpeakerText: TextView
    private lateinit var callBannerCard: View
    private lateinit var callBannerTitle: TextView
    private lateinit var callBannerSubtitle: TextView
    private lateinit var callAcceptButton: Button
    private lateinit var callMicMuteButton: Button
    private lateinit var callEndOrDeclineButton: Button
    private lateinit var otherListenersCard: View
    private lateinit var otherParentsContainer: LinearLayout
    private lateinit var talkToAllButton: Button
    private lateinit var onlyYouText: TextView
    private lateinit var disconnectReasonText: TextView
    private lateinit var cameraControlsRow: View
    private lateinit var cameraToggleButton: Button
    private lateinit var cameraFlipButton: Button
    private lateinit var remoteVideoContainer: View
    private lateinit var remoteVideoView: ImageView
    private lateinit var waitingForVideoText: View
    private lateinit var volumeView: VolumeView
    private lateinit var muteButton: Button
    private lateinit var reconnectButton: Button

    private var currentVideoBitmap: Bitmap? = null
    private var lastVideoVisible: Boolean = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as ListenService.ListenBinder).service
            listenService = service
            volumeView.volumeHistory = service.volumeHistory
            service.onVolumeUpdate = { volumeView.postInvalidate() }
            service.onVideoFrame = { bmp -> displayVideoFrame(bmp) }
            service.onEventMessage = { msg ->
                Toast.makeText(this@ListenActivity, msg, Toast.LENGTH_SHORT).show()
            }
            service.onStateChanged = { state -> renderState(state) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            listenService = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_listen)

        connectedTo = findViewById(R.id.connectedTo)
        connectedAddress = findViewById(R.id.connectedAddress)
        textStatus = findViewById(R.id.textStatus)
        alarmBannerCard = findViewById(R.id.alarmBannerCard)
        incomingSpeakerBanner = findViewById(R.id.incomingSpeakerBanner)
        incomingSpeakerText = findViewById(R.id.incomingSpeakerText)
        callBannerCard = findViewById(R.id.callBannerCard)
        callBannerTitle = findViewById(R.id.callBannerTitle)
        callBannerSubtitle = findViewById(R.id.callBannerSubtitle)
        callAcceptButton = findViewById(R.id.callAcceptButton)
        callMicMuteButton = findViewById(R.id.callMicMuteButton)
        callEndOrDeclineButton = findViewById(R.id.callEndOrDeclineButton)
        otherListenersCard = findViewById(R.id.otherListenersCard)
        otherParentsContainer = findViewById(R.id.otherParentsContainer)
        talkToAllButton = findViewById(R.id.talkToAllButton)
        onlyYouText = findViewById(R.id.onlyYouText)
        disconnectReasonText = findViewById(R.id.disconnectReasonText)
        cameraControlsRow = findViewById(R.id.cameraControlsRow)
        cameraToggleButton = findViewById(R.id.cameraToggleButton)
        cameraFlipButton = findViewById(R.id.cameraFlipButton)
        remoteVideoContainer = findViewById(R.id.remoteVideoContainer)
        remoteVideoView = findViewById(R.id.remoteVideoView)
        waitingForVideoText = findViewById(R.id.waitingForVideoText)
        volumeView = findViewById(R.id.volume)
        muteButton = findViewById(R.id.muteButton)
        reconnectButton = findViewById(R.id.reconnectButton)

        findViewById<Button>(R.id.silenceAlarmButton).setOnClickListener {
            listenService?.silenceAlarm()
        }

        cameraToggleButton.setOnClickListener {
            listenService?.toggleRemoteCamera()
        }

        cameraFlipButton.setOnClickListener {
            listenService?.flipRemoteCamera()
        }

        muteButton.setOnClickListener {
            listenService?.toggleMute()
        }

        reconnectButton.setOnClickListener {
            val state = listenService?.getCurrentState()
            if (state?.status == ListenService.Status.PIN_REQUIRED) {
                showPinDialog(state)
            } else {
                listenService?.reconnectNow()
            }
        }

        findViewById<Button>(R.id.disconnectButton).setOnClickListener {
            stopServiceAndFinish()
        }

        callAcceptButton.setOnClickListener {
            runWithMicPermission {
                listenService?.acceptIncomingCall()
            }
        }

        callMicMuteButton.setOnClickListener {
            listenService?.toggleCallMicMute()
        }

        callEndOrDeclineButton.setOnClickListener {
            val status = listenService?.getCurrentState()?.callState?.status
            when (status) {
                ListenService.CallStatus.OUTGOING_RINGING -> listenService?.cancelOutgoingCall()
                ListenService.CallStatus.INCOMING_RINGING -> listenService?.declineIncomingCall()
                ListenService.CallStatus.ACTIVE -> listenService?.endCall()
                else -> {}
            }
        }

        attachHoldToTalkTouch(talkToAllButton, Protocol.TARGET_ALL_PARENTS)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                stopServiceAndFinish()
            }
        })

        startAndBindService(intent)
    }

    override fun onPause() {
        // Never leave Push-to-Talk mic stuck on if user switches apps mid-press
        listenService?.stopPtt()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(ListenService.EXTRA_ADDRESS)) {
            startAndBindService(intent)
        }
    }

    override fun onDestroy() {
        dismissPinDialog()
        clearVideoBitmap()
        listenService?.stopPtt()
        listenService?.onStateChanged = null
        listenService?.onVolumeUpdate = null
        listenService?.onVideoFrame = null
        listenService?.onEventMessage = null
        if (isBound) {
            try {
                unbindService(connection)
            } catch (_: Exception) {
            }
            isBound = false
        }
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun runWithMicPermission(action: () -> Unit) {
        if (hasMicPermission()) {
            action()
        } else {
            pendingMicAction = action
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQ_MIC_FOR_INTERCOM
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC_FOR_INTERCOM) {
            val action = pendingMicAction
            pendingMicAction = null
            if (hasMicPermission()) {
                action?.invoke()
            } else {
                Toast.makeText(this, R.string.micPermissionForIntercom, Toast.LENGTH_LONG).show()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHoldToTalkTouch(button: Button, targetId: String) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (!hasMicPermission()) {
                        pendingMicAction = null
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            REQ_MIC_FOR_INTERCOM
                        )
                    } else {
                        listenService?.startPtt(targetId)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    listenService?.stopPtt()
                    true
                }

                else -> false
            }
        }
    }

    private fun startAndBindService(launchIntent: Intent?) {
        val serviceIntent = Intent(this, ListenService::class.java)
        val address = launchIntent?.getStringExtra(ListenService.EXTRA_ADDRESS)
        if (!address.isNullOrBlank()) {
            val port = launchIntent.getIntExtra(ListenService.EXTRA_PORT, Protocol.DEFAULT_STREAM_PORT)
            val name = launchIntent.getStringExtra(ListenService.EXTRA_NAME) ?: address
            val childId = launchIntent.getStringExtra(ListenService.EXTRA_CHILD_ID).orEmpty()

            connectedTo.text = name
            connectedAddress.text = "$address:$port"

            serviceIntent.putExtra(ListenService.EXTRA_ADDRESS, address)
            serviceIntent.putExtra(ListenService.EXTRA_PORT, port)
            serviceIntent.putExtra(ListenService.EXTRA_NAME, name)
            serviceIntent.putExtra(ListenService.EXTRA_CHILD_ID, childId)
            ContextCompat.startForegroundService(this, serviceIntent)
        }
        if (!isBound) {
            if (bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)) {
                isBound = true
            } else {
                Log.e(TAG, "Failed to bind ListenService")
            }
        }
    }

    private fun stopServiceAndFinish() {
        dismissPinDialog()
        clearVideoBitmap()
        listenService?.endCall()
        listenService?.stopPtt()
        listenService?.onStateChanged = null
        listenService?.onVolumeUpdate = null
        listenService?.onVideoFrame = null
        listenService?.onEventMessage = null
        if (isBound) {
            try {
                unbindService(connection)
            } catch (_: Exception) {
            }
            isBound = false
        }
        stopService(Intent(this, ListenService::class.java))
        finish()
    }

    private fun renderState(state: ListenService.ListenState) {
        if (state.childName.isNotBlank()) {
            connectedTo.text = state.childName
        }
        if (state.address.isNotBlank()) {
            connectedAddress.text = "${state.address}:${state.port}"
        }

        muteButton.setText(if (state.isMuted) R.string.unmute else R.string.mute)
        alarmBannerCard.visibility = if (state.isAlarmActive) View.VISIBLE else View.GONE

        when (state.status) {
            ListenService.Status.CONNECTING -> {
                dismissPinDialog()
                textStatus.setText(R.string.connecting)
                textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                hideIntercomUi()
                onlyYouText.visibility = View.GONE
                disconnectReasonText.visibility = View.GONE
                reconnectButton.visibility = View.GONE
            }

            ListenService.Status.AUTHENTICATING -> {
                dismissPinDialog()
                textStatus.setText(R.string.authenticating)
                textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                hideIntercomUi()
                onlyYouText.visibility = View.GONE
                disconnectReasonText.visibility = View.GONE
                reconnectButton.visibility = View.GONE
            }

            ListenService.Status.PIN_REQUIRED -> {
                textStatus.setText(R.string.pinRequiredStatus)
                textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                hideIntercomUi()
                onlyYouText.visibility = View.GONE
                disconnectReasonText.visibility = View.GONE
                reconnectButton.visibility = View.VISIBLE
                showPinDialog(state)
            }

            ListenService.Status.LISTENING -> {
                dismissPinDialog()
                if (state.isMuted) {
                    textStatus.setText(R.string.muted)
                    textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                } else {
                    textStatus.setText(R.string.listening)
                    textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_live))
                }
                disconnectReasonText.visibility = View.GONE
                reconnectButton.visibility = View.GONE

                renderIncomingSpeakers(state)
                renderCallBanner(state)
                renderOtherParents(state)
                renderCameraUi(state)
            }

            ListenService.Status.RECONNECTING -> {
                dismissPinDialog()
                textStatus.text = getString(R.string.reconnecting, state.reconnectAttempt.coerceAtLeast(1))
                textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                hideIntercomUi()
                onlyYouText.visibility = View.GONE
                disconnectReasonText.visibility = View.GONE
                reconnectButton.visibility = View.GONE
            }

            ListenService.Status.DISCONNECTED -> {
                dismissPinDialog()
                textStatus.setText(R.string.disconnected)
                textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_error))
                hideIntercomUi()
                onlyYouText.visibility = View.GONE
                reconnectButton.visibility = View.VISIBLE
                if (!state.disconnectReason.isNullOrBlank()) {
                    disconnectReasonText.text = state.disconnectReason
                    disconnectReasonText.visibility = View.VISIBLE
                } else {
                    disconnectReasonText.visibility = View.GONE
                }
            }
        }
    }

    private fun hideIntercomUi() {
        incomingSpeakerBanner.visibility = View.GONE
        callBannerCard.visibility = View.GONE
        otherListenersCard.visibility = View.GONE
        cameraControlsRow.visibility = View.GONE
        setVideoVisible(false)
    }

    private fun renderCameraUi(state: ListenService.ListenState) {
        cameraControlsRow.visibility = View.VISIBLE
        cameraToggleButton.setText(if (state.videoEnabled) R.string.cameraOff else R.string.cameraOn)
        cameraToggleButton.alpha = if (state.cameraAvailable || state.videoEnabled) 1.0f else 0.55f

        if (state.videoEnabled && state.cameraAvailable) {
            cameraFlipButton.visibility = View.VISIBLE
            val nextLabel = if (state.cameraFacing == Protocol.CAMERA_BACK) {
                getString(R.string.cameraFront)
            } else {
                getString(R.string.cameraBack)
            }
            cameraFlipButton.text = "${getString(R.string.flipCamera)} ($nextLabel)"
            setVideoVisible(true)
        } else {
            cameraFlipButton.visibility = View.GONE
            setVideoVisible(false)
        }
    }

    private fun setVideoVisible(visible: Boolean) {
        if (visible == lastVideoVisible) return
        lastVideoVisible = visible
        val lp = volumeView.layoutParams as LinearLayout.LayoutParams
        if (visible) {
            remoteVideoContainer.visibility = View.VISIBLE
            waitingForVideoText.visibility = View.VISIBLE
            lp.height = (72 * resources.displayMetrics.density).toInt()
            lp.weight = 0f
        } else {
            remoteVideoContainer.visibility = View.GONE
            clearVideoBitmap()
            lp.height = 0
            lp.weight = 1f
        }
        volumeView.layoutParams = lp
    }

    private fun displayVideoFrame(bitmap: Bitmap) {
        if (!lastVideoVisible || isFinishing || isDestroyed) {
            bitmap.recycle()
            return
        }
        waitingForVideoText.visibility = View.GONE
        val prev = currentVideoBitmap
        currentVideoBitmap = bitmap
        remoteVideoView.setImageBitmap(bitmap)
        if (prev != null && prev !== bitmap && !prev.isRecycled) {
            prev.recycle()
        }
    }

    private fun clearVideoBitmap() {
        remoteVideoView.setImageDrawable(null)
        currentVideoBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        currentVideoBitmap = null
    }

    private fun renderIncomingSpeakers(state: ListenService.ListenState) {
        if (state.incomingSpeakers.isEmpty()) {
            incomingSpeakerBanner.visibility = View.GONE
        } else {
            val names = state.incomingSpeakers.values.joinToString(", ")
            incomingSpeakerText.text = getString(R.string.parentIsTalking, names)
            incomingSpeakerBanner.visibility = View.VISIBLE
        }
    }

    private fun renderCallBanner(state: ListenService.ListenState) {
        val call = state.callState
        when (call.status) {
            ListenService.CallStatus.NONE -> {
                callBannerCard.visibility = View.GONE
            }

            ListenService.CallStatus.OUTGOING_RINGING -> {
                callBannerCard.visibility = View.VISIBLE
                callBannerTitle.text = getString(R.string.callingParent, call.peerName)
                callBannerSubtitle.setText(R.string.incomingCallSubtitle)
                callAcceptButton.visibility = View.GONE
                callMicMuteButton.visibility = View.GONE
                callEndOrDeclineButton.setText(R.string.cancel)
            }

            ListenService.CallStatus.INCOMING_RINGING -> {
                callBannerCard.visibility = View.VISIBLE
                callBannerTitle.text = getString(R.string.incomingCallTitle, call.peerName)
                callBannerSubtitle.setText(R.string.incomingCallSubtitle)
                callAcceptButton.visibility = View.VISIBLE
                callMicMuteButton.visibility = View.GONE
                callEndOrDeclineButton.setText(R.string.declineCall)
            }

            ListenService.CallStatus.ACTIVE -> {
                callBannerCard.visibility = View.VISIBLE
                callBannerTitle.text = getString(R.string.inCallWith, call.peerName)
                callBannerSubtitle.setText(R.string.inCallSubtitle)
                callAcceptButton.visibility = View.GONE
                callMicMuteButton.visibility = View.VISIBLE
                callMicMuteButton.setText(if (call.isMicMuted) R.string.unmuteMic else R.string.muteMic)
                callEndOrDeclineButton.setText(R.string.endCall)
            }
        }
    }

    private fun renderOtherParents(state: ListenService.ListenState) {
        if (state.otherListeners.isEmpty()) {
            otherListenersCard.visibility = View.GONE
            onlyYouText.visibility = View.VISIBLE
            if (renderedOtherListeners.isNotEmpty()) {
                renderedOtherListeners = emptyList()
                otherParentRows.clear()
                otherParentsContainer.removeAllViews()
            }
            return
        }

        otherListenersCard.visibility = View.VISIBLE
        onlyYouText.visibility = View.GONE

        // Rebuild rows ONLY when the list of connected parents actually changes
        // (so holding down Hold-to-Talk never gets interrupted by view recreation)
        if (state.otherListeners != renderedOtherListeners) {
            renderedOtherListeners = state.otherListeners
            otherParentRows.clear()
            otherParentsContainer.removeAllViews()
            val inflater = LayoutInflater.from(this)
            for (parent in state.otherListeners) {
                val row = inflater.inflate(R.layout.item_other_parent, otherParentsContainer, false)
                row.findViewById<TextView>(R.id.otherParentName).text = parent.name
                val pttBtn = row.findViewById<Button>(R.id.holdToTalkButton)
                val callBtn = row.findViewById<Button>(R.id.callParentButton)

                attachHoldToTalkTouch(pttBtn, parent.id)
                callBtn.setOnClickListener {
                    runWithMicPermission {
                        listenService?.startCall(parent.id, parent.name)
                    }
                }
                otherParentRows[parent.id] = row
                otherParentsContainer.addView(row)
            }
        }

        val inCall = state.callState.status != ListenService.CallStatus.NONE
        for (parent in state.otherListeners) {
            val row = otherParentRows[parent.id] ?: continue
            val pttBtn = row.findViewById<Button>(R.id.holdToTalkButton)
            val callBtn = row.findViewById<Button>(R.id.callParentButton)

            val isTalkingToThis = state.pttTargetId == parent.id
            pttBtn.isEnabled = state.callState.status != ListenService.CallStatus.ACTIVE
            pttBtn.setText(if (isTalkingToThis) R.string.talkingNow else R.string.holdToTalk)
            callBtn.isEnabled = !inCall
        }

        if (state.otherListeners.size >= 2) {
            talkToAllButton.visibility = View.VISIBLE
            talkToAllButton.isEnabled = state.callState.status != ListenService.CallStatus.ACTIVE
            talkToAllButton.setText(
                if (state.pttTargetId == Protocol.TARGET_ALL_PARENTS) R.string.talkingNow else R.string.talkToAll
            )
        } else {
            talkToAllButton.visibility = View.GONE
        }
    }

    private fun showPinDialog(state: ListenService.ListenState) {
        if (isFinishing || isDestroyed) return
        dismissPinDialog()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }

        val promptTv = TextView(this).apply {
            text = getString(R.string.enterPinPrompt, state.childName.ifBlank { state.address })
            setTextColor(ContextCompat.getColor(this@ListenActivity, R.color.text_secondary))
            textSize = 14f
        }
        layout.addView(promptTv)

        if (!state.pinError.isNullOrBlank()) {
            val errorTv = TextView(this).apply {
                text = state.pinError
                setTextColor(ContextCompat.getColor(this@ListenActivity, R.color.status_error))
                textSize = 13f
                val padTop = (8 * resources.displayMetrics.density).toInt()
                setPadding(0, padTop, 0, 0)
            }
            layout.addView(errorTv)
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
            hint = getString(R.string.enterNewPinHint)
        }
        val inputWrapper = FrameLayout(this).apply {
            val padTop = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, padTop, 0, 0)
            addView(input)
        }
        layout.addView(inputWrapper)

        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.enterPinForChild)
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton(R.string.connect, null)
            .setNegativeButton(R.string.cancel) { _, _ ->
                stopServiceAndFinish()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val entered = input.text.toString().trim()
                if (entered.length != 4 || !entered.all { c -> c.isDigit() }) {
                    input.error = getString(R.string.pinMustBe4Digits)
                    return@setOnClickListener
                }
                dialog.dismiss()
                listenService?.submitPin(entered)
            }
        }
        pinDialog = dialog
        dialog.show()
    }

    private fun dismissPinDialog() {
        try {
            pinDialog?.dismiss()
        } catch (_: Exception) {
        }
        pinDialog = null
    }

    companion object {
        private const val TAG = "ListenActivity"
        private const val REQ_MIC_FOR_INTERCOM = 2001
    }
}
