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
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch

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
    private lateinit var recordingBannerCard: View
    private lateinit var recordingBannerText: TextView
    private lateinit var stopRecordingBannerButton: Button
    private lateinit var soundBoostBannerCard: View
    private lateinit var soundBoostBannerText: TextView
    private lateinit var restoreVolumeButton: Button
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
    private lateinit var videoSettingsToggleButton: Button
    private lateinit var videoSettingsPanel: View
    private lateinit var videoQualityRow: View
    private lateinit var qualityPickerButton: Button
    private lateinit var exposureSection: View
    private lateinit var exposureValueText: TextView
    private lateinit var exposureSeekBar: SeekBar
    private lateinit var childLightValueText: TextView
    private lateinit var childLightSeekBar: SeekBar
    private lateinit var childLightModeText: TextView
    private lateinit var childLightPermanentSwitch: MaterialSwitch
    private lateinit var childLightWhiteSwitch: MaterialSwitch
    private lateinit var lightSleepInfoButton: Button
    private lateinit var rearFlashSection: View
    private lateinit var rearFlashValueText: TextView
    private lateinit var rearFlashSeekBar: SeekBar
    private lateinit var rearFlashBinaryRow: View
    private lateinit var rearFlashToggleSwitch: MaterialSwitch
    private lateinit var rearFlashFrontHint: View
    private lateinit var rearFlashModeRow: View
    private lateinit var rearFlashModeText: TextView
    private lateinit var rearFlashPermanentSwitch: MaterialSwitch
    private lateinit var autoBoostSwitch: MaterialSwitch
    private lateinit var autoBoostOptionsContainer: View
    private lateinit var autoBoostSensitivityButton: Button
    private lateinit var autoBoostTargetButton: Button
    private lateinit var autoBoostRestoreSwitch: MaterialSwitch
    private lateinit var remoteVideoContainer: View
    private lateinit var remoteVideoView: ZoomableVideoView
    private lateinit var waitingForVideoText: View
    private lateinit var videoResolutionBadge: TextView
    private lateinit var rotateVideoButton: Button
    private lateinit var zoomHintText: View
    private lateinit var volumeView: VolumeView
    private lateinit var talkToBabyUnlockButton: Button
    private lateinit var talkToBabyArmedCard: View
    private lateinit var talkToBabyHoldButton: Button
    private lateinit var talkToBabyLockButton: Button
    private lateinit var muteButton: Button
    private lateinit var recordButton: Button
    private lateinit var reconnectButton: Button

    private val uiHandler = Handler(Looper.getMainLooper())
    private var isLandscapeLayout: Boolean = false
    private var lastVideoVisible: Boolean = false
    private var videoSettingsExpanded: Boolean = false
    private var talkToBabyArmed: Boolean = false
    private var hasShownZoomHintThisSession: Boolean = false
    private var isTrackingExposure: Boolean = false
    private var isTrackingLight: Boolean = false
    private var isTrackingFlash: Boolean = false
    private var suppressControlCallbacks: Boolean = false
    private var childLightWhiteUnlocked: Boolean = false
    private var lastExposureMin: Int = 0
    private var lastExposureMax: Int = 0

    private val autoLockTalkToBabyRunnable = Runnable {
        lockTalkToBaby()
    }

    private val hideZoomHintRunnable = Runnable {
        zoomHintText.visibility = View.GONE
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as ListenService.ListenBinder).service
            listenService = service
            volumeView.volumeHistory = service.volumeHistory
            service.onVolumeUpdate = { volumeView.postInvalidate() }
            service.onVideoFrameRendered = { w, h, rot, isFront ->
                onH264FrameRendered(w, h, rot, isFront)
            }
            service.attachVideoSurface(remoteVideoView.currentSurface())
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
        isLandscapeLayout = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        // In landscape, keep the right-side options panel permanently visible by default!
        videoSettingsExpanded = if (isLandscapeLayout) {
            true
        } else {
            savedInstanceState?.getBoolean(STATE_CONTROLS_EXPANDED, false) ?: false
        }
        setContentView(R.layout.activity_listen)

        connectedTo = findViewById(R.id.connectedTo)
        connectedAddress = findViewById(R.id.connectedAddress)
        textStatus = findViewById(R.id.textStatus)
        alarmBannerCard = findViewById(R.id.alarmBannerCard)
        recordingBannerCard = findViewById(R.id.recordingBannerCard)
        recordingBannerText = findViewById(R.id.recordingBannerText)
        stopRecordingBannerButton = findViewById(R.id.stopRecordingBannerButton)
        soundBoostBannerCard = findViewById(R.id.soundBoostBannerCard)
        soundBoostBannerText = findViewById(R.id.soundBoostBannerText)
        restoreVolumeButton = findViewById(R.id.restoreVolumeButton)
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
        videoSettingsToggleButton = findViewById(R.id.videoSettingsToggleButton)
        videoSettingsPanel = findViewById(R.id.videoSettingsPanel)
        videoQualityRow = findViewById(R.id.videoQualityRow)
        qualityPickerButton = findViewById(R.id.qualityPickerButton)
        exposureSection = findViewById(R.id.exposureSection)
        exposureValueText = findViewById(R.id.exposureValueText)
        exposureSeekBar = findViewById(R.id.exposureSeekBar)
        childLightValueText = findViewById(R.id.childLightValueText)
        childLightSeekBar = findViewById(R.id.childLightSeekBar)
        childLightModeText = findViewById(R.id.childLightModeText)
        childLightPermanentSwitch = findViewById(R.id.childLightPermanentSwitch)
        childLightWhiteSwitch = findViewById(R.id.childLightWhiteSwitch)
        lightSleepInfoButton = findViewById(R.id.lightSleepInfoButton)
        rearFlashSection = findViewById(R.id.rearFlashSection)
        rearFlashValueText = findViewById(R.id.rearFlashValueText)
        rearFlashSeekBar = findViewById(R.id.rearFlashSeekBar)
        rearFlashBinaryRow = findViewById(R.id.rearFlashBinaryRow)
        rearFlashToggleSwitch = findViewById(R.id.rearFlashToggleSwitch)
        rearFlashFrontHint = findViewById(R.id.rearFlashFrontHint)
        rearFlashModeRow = findViewById(R.id.rearFlashModeRow)
        rearFlashModeText = findViewById(R.id.rearFlashModeText)
        rearFlashPermanentSwitch = findViewById(R.id.rearFlashPermanentSwitch)
        autoBoostSwitch = findViewById(R.id.autoBoostSwitch)
        autoBoostOptionsContainer = findViewById(R.id.autoBoostOptionsContainer)
        autoBoostSensitivityButton = findViewById(R.id.autoBoostSensitivityButton)
        autoBoostTargetButton = findViewById(R.id.autoBoostTargetButton)
        autoBoostRestoreSwitch = findViewById(R.id.autoBoostRestoreSwitch)
        remoteVideoContainer = findViewById(R.id.remoteVideoContainer)
        remoteVideoView = findViewById(R.id.remoteVideoView)
        waitingForVideoText = findViewById(R.id.waitingForVideoText)
        videoResolutionBadge = findViewById(R.id.videoResolutionBadge)
        rotateVideoButton = findViewById(R.id.rotateVideoButton)
        zoomHintText = findViewById(R.id.zoomHintText)

        savedInstanceState?.getInt(STATE_MANUAL_ROTATION, 0)?.let { savedRot ->
            remoteVideoView.setManualRotationOffset(savedRot)
        }
        rotateVideoButton.setOnClickListener {
            remoteVideoView.rotateClockwise90()
        }
        volumeView = findViewById(R.id.volume)
        talkToBabyUnlockButton = findViewById(R.id.talkToBabyUnlockButton)
        talkToBabyArmedCard = findViewById(R.id.talkToBabyArmedCard)
        talkToBabyHoldButton = findViewById(R.id.talkToBabyHoldButton)
        talkToBabyLockButton = findViewById(R.id.talkToBabyLockButton)
        muteButton = findViewById(R.id.muteButton)
        recordButton = findViewById(R.id.recordButton)
        reconnectButton = findViewById(R.id.reconnectButton)

        remoteVideoView.onSurfaceChanged = { surface ->
            listenService?.attachVideoSurface(surface)
        }

        findViewById<Button>(R.id.silenceAlarmButton).setOnClickListener {
            listenService?.silenceAlarm()
        }

        stopRecordingBannerButton.setOnClickListener {
            listenService?.stopRecording()
        }

        recordButton.setOnClickListener {
            val state = listenService?.getCurrentState() ?: return@setOnClickListener
            if (state.isRecording) {
                listenService?.stopRecording()
            } else {
                showRecordingWarningDialog()
            }
        }

        lightSleepInfoButton.setOnClickListener {
            showLightSleepInfoDialog()
        }

        restoreVolumeButton.setOnClickListener {
            val st = listenService?.getCurrentState()
            if (st?.isVolumeBoosted == true) {
                listenService?.restorePreBoostVolume()
            } else {
                listenService?.dismissSoundBoostBanner()
            }
        }

        autoBoostSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            listenService?.setAutoBoostEnabled(isChecked)
        }

        autoBoostSensitivityButton.setOnClickListener {
            showAutoBoostSensitivityDialog()
        }

        autoBoostTargetButton.setOnClickListener {
            showAutoBoostTargetDialog()
        }

        autoBoostRestoreSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            listenService?.setAutoBoostAutoRestore(isChecked)
        }

        rearFlashSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressControlCallbacks || !fromUser) return
                val maxLvl = seekBar?.max ?: 1
                rearFlashValueText.text = formatFlashLabel(progress, maxLvl)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingFlash = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingFlash = false
                val level = seekBar?.progress ?: 0
                listenService?.setChildFlash(level, temporary = !rearFlashPermanentSwitch.isChecked)
            }
        })

        rearFlashToggleSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            listenService?.setChildFlash(
                level = if (isChecked) 1 else 0,
                temporary = !rearFlashPermanentSwitch.isChecked
            )
        }

        rearFlashPermanentSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            rearFlashModeText.setText(
                if (isChecked) R.string.childLightPermanent else R.string.childLightTemporary
            )
            if (isChecked) {
                Toast.makeText(this, R.string.parentRearFlashHeatHint, Toast.LENGTH_SHORT).show()
            }
            val currentLvl = listenService?.getCurrentState()?.flashLevel ?: 0
            if (currentLvl > 0) {
                listenService?.setChildFlash(currentLvl, temporary = !isChecked)
            }
        }

        cameraToggleButton.setOnClickListener {
            listenService?.toggleRemoteCamera()
        }

        cameraFlipButton.setOnClickListener {
            remoteVideoView.resetZoom()
            remoteVideoView.setManualRotationOffset(0)
            listenService?.flipRemoteCamera()
        }

        videoSettingsToggleButton.setOnClickListener {
            videoSettingsExpanded = !videoSettingsExpanded
            listenService?.getCurrentState()?.let { renderVideoControlsPanel(it) }
        }

        qualityPickerButton.setOnClickListener {
            showQualityPickerDialog()
        }

        exposureSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressControlCallbacks || !fromUser) return
                val ev = lastExposureMin + progress
                exposureValueText.text = formatExposure(ev)
                listenService?.setCameraExposure(ev)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingExposure = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingExposure = false
            }
        })

        childLightSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressControlCallbacks || !fromUser) return
                val color = if (childLightWhiteUnlocked && progress > 0) {
                    Protocol.LIGHT_COLOR_WHITE
                } else {
                    Protocol.LIGHT_COLOR_RED
                }
                childLightValueText.text = formatLightLabel(progress, color)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingLight = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingLight = false
                val percent = seekBar?.progress ?: 0
                if (percent == 0) {
                    childLightWhiteUnlocked = false
                    suppressControlCallbacks = true
                    childLightWhiteSwitch.isChecked = false
                    suppressControlCallbacks = false
                }
                val temporary = !childLightPermanentSwitch.isChecked
                val color = if (childLightWhiteUnlocked && percent > 0) {
                    Protocol.LIGHT_COLOR_WHITE
                } else {
                    Protocol.LIGHT_COLOR_RED
                }
                listenService?.setChildLight(percent, temporary, color)
            }
        })

        childLightPermanentSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            childLightModeText.setText(
                if (isChecked) R.string.childLightPermanent else R.string.childLightTemporary
            )
            val percent = childLightSeekBar.progress
            if (percent > 0) {
                val color = if (childLightWhiteUnlocked) Protocol.LIGHT_COLOR_WHITE else Protocol.LIGHT_COLOR_RED
                listenService?.setChildLight(percent, temporary = !isChecked, color = color)
            }
        }

        childLightWhiteSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            if (isChecked) {
                // Keep white light locked until parent explicitly confirms sleep warning!
                suppressControlCallbacks = true
                childLightWhiteSwitch.isChecked = false
                suppressControlCallbacks = false
                showWhiteLightConfirmDialog()
            } else {
                childLightWhiteUnlocked = false
                val percent = childLightSeekBar.progress
                childLightValueText.text = formatLightLabel(percent, Protocol.LIGHT_COLOR_RED)
                if (percent > 0) {
                    listenService?.setChildLight(
                        percent,
                        temporary = !childLightPermanentSwitch.isChecked,
                        color = Protocol.LIGHT_COLOR_RED
                    )
                }
            }
        }

        talkToBabyUnlockButton.setOnClickListener {
            armTalkToBaby()
        }

        talkToBabyLockButton.setOnClickListener {
            lockTalkToBaby()
        }

        attachTalkToBabyTouch(talkToBabyHoldButton)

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

        startAndBindService(if (savedInstanceState == null) intent else null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONTROLS_EXPANDED, videoSettingsExpanded)
        outState.putInt(STATE_MANUAL_ROTATION, remoteVideoView.getManualRotationOffset())
    }

    override fun onPause() {
        // Never leave Push-to-Talk or Talk-to-Baby mic stuck on if user switches apps mid-press
        if (!isChangingConfigurations) {
            listenService?.stopPtt()
            listenService?.stopSpeakToChild()
            lockTalkToBaby()
        }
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
        uiHandler.removeCallbacksAndMessages(null)
        dismissPinDialog()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        listenService?.attachVideoSurface(null)
        if (!isChangingConfigurations) {
            listenService?.stopPtt()
            listenService?.stopSpeakToChild()
        }
        listenService?.onStateChanged = null
        listenService?.onVolumeUpdate = null
        listenService?.onVideoFrameRendered = null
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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTalkToBabyTouch(button: Button) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    uiHandler.removeCallbacks(autoLockTalkToBabyRunnable)
                    if (!hasMicPermission()) {
                        pendingMicAction = null
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            REQ_MIC_FOR_INTERCOM
                        )
                    } else {
                        listenService?.startSpeakToChild()
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    listenService?.stopSpeakToChild()
                    if (talkToBabyArmed) {
                        uiHandler.removeCallbacks(autoLockTalkToBabyRunnable)
                        uiHandler.postDelayed(autoLockTalkToBabyRunnable, TALK_TO_BABY_REARM_LOCK_MS)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun armTalkToBaby() {
        talkToBabyArmed = true
        uiHandler.removeCallbacks(autoLockTalkToBabyRunnable)
        uiHandler.postDelayed(autoLockTalkToBabyRunnable, TALK_TO_BABY_AUTO_LOCK_MS)
        listenService?.getCurrentState()?.let { renderTalkToBabyUi(it) }
    }

    private fun lockTalkToBaby() {
        uiHandler.removeCallbacks(autoLockTalkToBabyRunnable)
        if (talkToBabyArmed) {
            talkToBabyArmed = false
            listenService?.stopSpeakToChild()
            listenService?.getCurrentState()?.let { renderTalkToBabyUi(it) }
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
        uiHandler.removeCallbacksAndMessages(null)
        dismissPinDialog()
        listenService?.attachVideoSurface(null)
        listenService?.stopRecording()
        listenService?.endCall()
        listenService?.stopPtt()
        listenService?.stopSpeakToChild()
        listenService?.onStateChanged = null
        listenService?.onVolumeUpdate = null
        listenService?.onVideoFrameRendered = null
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
            val audioBadge = if (state.status == ListenService.Status.LISTENING &&
                state.audioCodec == Protocol.AUDIO_CODEC_OPUS
            ) {
                " • Opus HD"
            } else {
                ""
            }
            connectedAddress.text = "${state.address}:${state.port}$audioBadge"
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
                renderVideoControlsPanel(state)
                renderTalkToBabyUi(state)
                renderRecordingUi(state)
                renderSoundBoostBanner(state)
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
        videoSettingsPanel.visibility = View.GONE
        talkToBabyUnlockButton.visibility = View.GONE
        talkToBabyArmedCard.visibility = View.GONE
        recordingBannerCard.visibility = View.GONE
        soundBoostBannerCard.visibility = View.GONE
        recordButton.visibility = View.GONE
        setVideoVisible(false)
    }

    private fun renderSoundBoostBanner(state: ListenService.ListenState) {
        when {
            state.isVolumeBoosted -> {
                soundBoostBannerText.text = getString(R.string.autoBoostBannerActive, state.boostedVolumePercent)
                restoreVolumeButton.setText(R.string.restoreVolume)
                soundBoostBannerCard.visibility = View.VISIBLE
            }

            state.soundDetectedWhileMuted -> {
                soundBoostBannerText.setText(R.string.autoBoostBannerMuted)
                restoreVolumeButton.setText(R.string.dismiss)
                soundBoostBannerCard.visibility = View.VISIBLE
            }

            else -> {
                soundBoostBannerCard.visibility = View.GONE
            }
        }
    }

    private fun showAutoBoostSensitivityDialog() {
        val state = listenService?.getCurrentState() ?: return
        val ids = arrayOf(
            SoundSpikeDetector.Sensitivity.HIGH.id,
            SoundSpikeDetector.Sensitivity.MEDIUM.id,
            SoundSpikeDetector.Sensitivity.LOW.id
        )
        val labels = arrayOf(
            getString(R.string.autoBoostSensitivityHigh),
            getString(R.string.autoBoostSensitivityMedium),
            getString(R.string.autoBoostSensitivityLow)
        )
        val currentIdx = ids.indexOf(state.autoBoostSensitivity).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.autoBoostSensitivityLabel)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                listenService?.setAutoBoostSensitivity(ids[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAutoBoostTargetDialog() {
        val state = listenService?.getCurrentState() ?: return
        val targets = intArrayOf(80, 85, 90, 100)
        val labels = targets.map { "$it%" }.toTypedArray()
        val currentIdx = targets.indexOf(state.autoBoostTargetPercent).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.autoBoostTargetLabel)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                listenService?.setAutoBoostTargetPercent(targets[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderRecordingUi(state: ListenService.ListenState) {
        if (state.status != ListenService.Status.LISTENING) {
            recordingBannerCard.visibility = View.GONE
            recordButton.visibility = View.GONE
            return
        }
        recordButton.visibility = View.VISIBLE
        if (state.isRecording) {
            recordButton.setText(R.string.recordStop)
            recordButton.setTextColor(ContextCompat.getColor(this, R.color.status_error))
            val mins = state.recordingElapsedSec / 60L
            val secs = state.recordingElapsedSec % 60L
            val timer = String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
            val mode = getString(
                if (state.recordingHasVideo) R.string.recordingModeVideo else R.string.recordingModeAudio
            )
            val freeStr = SessionRecorder.formatBytes(state.freeStorageBytes)
            recordingBannerText.text = getString(R.string.recordingBannerText, timer, mode, freeStr)
            recordingBannerCard.visibility = View.VISIBLE
        } else {
            recordButton.setText(R.string.recordStart)
            recordButton.setTextColor(ContextCompat.getColor(this, R.color.accent_primary))
            recordingBannerCard.visibility = View.GONE
        }
    }

    private fun showRecordingWarningDialog() {
        val freeStr = SessionRecorder.formatBytes(SessionRecorder.getFreeStorageBytes())
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.recordWarningTitle)
            .setMessage(getString(R.string.recordWarningMessage, freeStr))
            .setPositiveButton(R.string.recordStartConfirm) { _, _ ->
                listenService?.startRecording()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showWhiteLightConfirmDialog() {
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.childLightWhiteConfirmTitle)
            .setMessage(R.string.childLightWhiteConfirmMessage)
            .setPositiveButton(R.string.childLightUseWhite) { _, _ ->
                childLightWhiteUnlocked = true
                suppressControlCallbacks = true
                childLightWhiteSwitch.isChecked = true
                suppressControlCallbacks = false
                val percent = childLightSeekBar.progress
                childLightValueText.text = formatLightLabel(percent, Protocol.LIGHT_COLOR_WHITE)
                if (percent > 0) {
                    listenService?.setChildLight(
                        percent,
                        temporary = !childLightPermanentSwitch.isChecked,
                        color = Protocol.LIGHT_COLOR_WHITE
                    )
                }
            }
            .setNegativeButton(R.string.childLightKeepRed, null)
            .show()
    }

    private fun showLightSleepInfoDialog() {
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.lightSleepInfoTitle)
            .setMessage(R.string.lightSleepInfoMessage)
            .setPositiveButton(R.string.ok, null)
            .show()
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
            if (state.activeVideoResolution.isNotBlank()) {
                val codecTag = if (state.videoCodec == Protocol.VIDEO_CODEC_HEVC) "HEVC" else "H.264"
                videoResolutionBadge.text = "${state.activeVideoResolution} • $codecTag"
                videoResolutionBadge.visibility = View.VISIBLE
            } else {
                videoResolutionBadge.visibility = View.GONE
            }
            setVideoVisible(true)
        } else {
            cameraFlipButton.visibility = View.GONE
            videoResolutionBadge.visibility = View.GONE
            setVideoVisible(false)
        }
    }

    private fun renderVideoControlsPanel(state: ListenService.ListenState) {
        val controlsLabel = if (videoSettingsExpanded) {
            getString(R.string.hideControls)
        } else if (state.childLightBrightness > 0) {
            "${getString(R.string.videoSettings)} (${state.childLightBrightness}%)"
        } else {
            getString(R.string.videoSettings)
        }
        videoSettingsToggleButton.text = controlsLabel

        if (!videoSettingsExpanded || state.status != ListenService.Status.LISTENING) {
            videoSettingsPanel.visibility = View.GONE
            return
        }
        videoSettingsPanel.visibility = View.VISIBLE

        val videoLive = state.videoEnabled && state.cameraAvailable
        videoQualityRow.visibility = if (videoLive) View.VISIBLE else View.GONE
        if (videoLive) {
            qualityPickerButton.text = "${resolveQualityLabel(state)} ▾"
        }

        val hasExposureRange = videoLive && state.exposureMin < state.exposureMax
        exposureSection.visibility = if (hasExposureRange) View.VISIBLE else View.GONE
        if (hasExposureRange) {
            lastExposureMin = state.exposureMin
            lastExposureMax = state.exposureMax
            if (!isTrackingExposure) {
                suppressControlCallbacks = true
                exposureSeekBar.max = (state.exposureMax - state.exposureMin).coerceAtLeast(1)
                exposureSeekBar.progress = (state.exposureCurrent - state.exposureMin)
                    .coerceIn(0, exposureSeekBar.max)
                exposureValueText.text = formatExposure(state.exposureCurrent)
                suppressControlCallbacks = false
            }
        }

        if (!isTrackingLight) {
            suppressControlCallbacks = true
            childLightSeekBar.progress = state.childLightBrightness.coerceIn(0, 100)
            val isWhite = state.childLightBrightness > 0 && state.childLightColor == Protocol.LIGHT_COLOR_WHITE
            if (state.childLightBrightness == 0) {
                childLightWhiteUnlocked = false
            } else if (isWhite) {
                childLightWhiteUnlocked = true
            }
            val displayColor = if (childLightWhiteUnlocked) Protocol.LIGHT_COLOR_WHITE else Protocol.LIGHT_COLOR_RED
            childLightValueText.text = formatLightLabel(state.childLightBrightness, displayColor)
            val isPermanent = !state.childLightTemporary
            childLightPermanentSwitch.isChecked = isPermanent
            childLightModeText.setText(
                if (isPermanent) R.string.childLightPermanent else R.string.childLightTemporary
            )
            childLightWhiteSwitch.isChecked = childLightWhiteUnlocked
            suppressControlCallbacks = false
        }

        // Conditional Rear Flash controls — completely hidden unless enabled & tested on child device
        if (!state.flashAllowed) {
            rearFlashSection.visibility = View.GONE
        } else {
            rearFlashSection.visibility = View.VISIBLE
            val blockedByFront = state.videoEnabled && state.cameraFacing == Protocol.CAMERA_FRONT
            if (!isTrackingFlash) {
                suppressControlCallbacks = true
                rearFlashValueText.text = formatFlashLabel(state.flashLevel, state.flashMaxLevel)
                val isPermanentFlash = !state.flashTemporary
                rearFlashPermanentSwitch.isChecked = isPermanentFlash
                rearFlashModeText.setText(
                    if (isPermanentFlash) R.string.childLightPermanent else R.string.childLightTemporary
                )
                if (blockedByFront) {
                    rearFlashFrontHint.visibility = View.VISIBLE
                    rearFlashSeekBar.visibility = View.GONE
                    rearFlashBinaryRow.visibility = View.GONE
                    rearFlashModeRow.visibility = View.GONE
                } else {
                    rearFlashFrontHint.visibility = View.GONE
                    rearFlashModeRow.visibility = View.VISIBLE
                    if (state.flashMaxLevel > 1) {
                        rearFlashSeekBar.visibility = View.VISIBLE
                        rearFlashBinaryRow.visibility = View.GONE
                        rearFlashSeekBar.max = state.flashMaxLevel
                        rearFlashSeekBar.progress = state.flashLevel.coerceIn(0, state.flashMaxLevel)
                    } else {
                        rearFlashSeekBar.visibility = View.GONE
                        rearFlashBinaryRow.visibility = View.VISIBLE
                        rearFlashToggleSwitch.isChecked = state.flashLevel > 0
                    }
                }
                suppressControlCallbacks = false
            }
        }

        // Sync Smart Auto-Volume Boost controls
        suppressControlCallbacks = true
        autoBoostSwitch.isChecked = state.autoBoostEnabled
        autoBoostOptionsContainer.visibility = if (state.autoBoostEnabled) View.VISIBLE else View.GONE
        val sensLabel = when (state.autoBoostSensitivity) {
            SoundSpikeDetector.Sensitivity.LOW.id -> getString(R.string.autoBoostSensitivityLow)
            SoundSpikeDetector.Sensitivity.MEDIUM.id -> getString(R.string.autoBoostSensitivityMedium)
            else -> getString(R.string.autoBoostSensitivityHigh)
        }
        autoBoostSensitivityButton.text = "${getString(R.string.autoBoostSensitivityLabel)}: $sensLabel ▾"
        autoBoostTargetButton.text = "${getString(R.string.autoBoostTargetLabel)}: ${state.autoBoostTargetPercent}% ▾"
        autoBoostRestoreSwitch.isChecked = state.autoBoostAutoRestore
        suppressControlCallbacks = false
    }

    private fun renderTalkToBabyUi(state: ListenService.ListenState) {
        if (state.status != ListenService.Status.LISTENING) {
            talkToBabyUnlockButton.visibility = View.GONE
            talkToBabyArmedCard.visibility = View.GONE
            return
        }
        val inActiveCall = state.callState.status == ListenService.CallStatus.ACTIVE
        if (talkToBabyArmed && !inActiveCall) {
            talkToBabyUnlockButton.visibility = View.GONE
            talkToBabyArmedCard.visibility = View.VISIBLE
            talkToBabyHoldButton.isEnabled = true
            talkToBabyHoldButton.setText(
                if (state.isSpeakingToChild) R.string.talkToBabySpeaking else R.string.talkToBabyHold
            )
        } else {
            if (inActiveCall) {
                talkToBabyArmed = false
            }
            talkToBabyArmedCard.visibility = View.GONE
            talkToBabyUnlockButton.visibility = View.VISIBLE
            talkToBabyUnlockButton.isEnabled = !inActiveCall
        }
    }

    private fun showQualityPickerDialog() {
        val state = listenService?.getCurrentState() ?: return
        val options = if (state.availableVideoQualities.isNotEmpty()) {
            state.availableVideoQualities
        } else {
            listOf(Protocol.QualityOption(Protocol.QUALITY_AUTO, getString(R.string.qualityAuto)))
        }
        val labels = options.map { it.label }.toTypedArray()
        val currentIdx = options.indexOfFirst { it.id == state.videoQuality }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.qualityLabel)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = options.getOrNull(which)
                if (chosen != null) {
                    listenService?.setVideoQuality(chosen.id)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun resolveQualityLabel(state: ListenService.ListenState): String {
        val match = state.availableVideoQualities.firstOrNull { it.id == state.videoQuality }
        if (match != null) return match.label
        return when (state.videoQuality) {
            Protocol.QUALITY_LOW -> getString(R.string.qualityLow)
            Protocol.QUALITY_MEDIUM -> getString(R.string.qualityMedium)
            Protocol.QUALITY_HIGH -> getString(R.string.qualityHigh)
            Protocol.QUALITY_MAX -> getString(R.string.qualityMax)
            else -> getString(R.string.qualityAuto)
        }
    }

    private fun formatExposure(ev: Int): String = if (ev > 0) "+$ev" else "$ev"

    private fun formatFlashLabel(level: Int, maxLevel: Int): String {
        if (level <= 0) return getString(R.string.childLightOff)
        return if (maxLevel > 1) {
            getString(R.string.parentRearFlashLevel, level, maxLevel)
        } else {
            getString(R.string.parentRearFlashOn)
        }
    }

    private fun formatLightLabel(percent: Int, color: String): String {
        if (percent <= 0) return getString(R.string.childLightOff)
        return if (color == Protocol.LIGHT_COLOR_WHITE) {
            getString(R.string.childLightWhitePercent, percent)
        } else {
            getString(R.string.childLightRedPercent, percent)
        }
    }

    private fun setVideoVisible(visible: Boolean) {
        if (visible == lastVideoVisible) return
        lastVideoVisible = visible
        val lp = volumeView.layoutParams as LinearLayout.LayoutParams
        if (visible) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            remoteVideoContainer.visibility = View.VISIBLE
            waitingForVideoText.visibility = View.VISIBLE
            hasShownZoomHintThisSession = false
            zoomHintText.visibility = View.GONE
            remoteVideoView.currentSurface()?.let { surface ->
                listenService?.attachVideoSurface(surface)
            }
            val barDp = if (isLandscapeLayout) 40 else 60
            lp.height = (barDp * resources.displayMetrics.density).toInt()
            lp.weight = 0f
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            uiHandler.removeCallbacks(hideZoomHintRunnable)
            remoteVideoContainer.visibility = View.GONE
            zoomHintText.visibility = View.GONE
            remoteVideoView.resetZoom()
            lp.height = 0
            lp.weight = 1f
        }
        volumeView.layoutParams = lp
    }

    private fun onH264FrameRendered(width: Int, height: Int, rotationDegrees: Int, isFront: Boolean) {
        if (!lastVideoVisible || isFinishing || isDestroyed) return
        waitingForVideoText.visibility = View.GONE
        remoteVideoView.setVideoGeometry(width, height, rotationDegrees, isFront)
        if (!hasShownZoomHintThisSession) {
            hasShownZoomHintThisSession = true
            zoomHintText.visibility = View.VISIBLE
            uiHandler.removeCallbacks(hideZoomHintRunnable)
            uiHandler.postDelayed(hideZoomHintRunnable, ZOOM_HINT_DURATION_MS)
        }
    }

    private fun renderIncomingSpeakers(state: ListenService.ListenState) {
        if (state.incomingSpeakers.isEmpty()) {
            incomingSpeakerBanner.visibility = View.GONE
        } else {
            val babySpeakers = state.incomingSpeakers.values.filter {
                it.mode == Protocol.INTERCOM_MODE_CHILD_SPEAK
            }
            val parentSpeakers = state.incomingSpeakers.values.filter {
                it.mode != Protocol.INTERCOM_MODE_CHILD_SPEAK
            }
            val lines = ArrayList<String>()
            if (babySpeakers.isNotEmpty()) {
                lines.add(
                    getString(
                        R.string.parentSpeakingToBaby,
                        babySpeakers.joinToString(", ") { it.name }
                    )
                )
            }
            if (parentSpeakers.isNotEmpty()) {
                lines.add(
                    getString(
                        R.string.parentIsTalking,
                        parentSpeakers.joinToString(", ") { it.name }
                    )
                )
            }
            incomingSpeakerText.text = lines.joinToString("\n")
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
        private const val TALK_TO_BABY_AUTO_LOCK_MS = 10_000L
        private const val TALK_TO_BABY_REARM_LOCK_MS = 8_000L
        private const val ZOOM_HINT_DURATION_MS = 4_500L
        private const val STATE_CONTROLS_EXPANDED = "controls_expanded"
        private const val STATE_MANUAL_ROTATION = "manual_rotation_offset"
    }
}
