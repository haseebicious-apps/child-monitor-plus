/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Modernized child screen with live multi-parent listener display,
 * 4-digit PIN setup/toggle, trusted parent management, battery guidance, and safe
 * screen-off background persistence.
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
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch

class MonitorActivity : AppCompatActivity() {

    private lateinit var prefs: DevicePrefs
    private var monitorService: MonitorService? = null
    private var isBound = false
    private var pinVisible = false

    private lateinit var textService: TextView
    private lateinit var textStatus: TextView
    private lateinit var noActiveListenersText: TextView
    private lateinit var activeListenersContainer: LinearLayout
    private lateinit var pinStatusText: TextView
    private lateinit var setPinButton: Button
    private lateinit var toggleShowPinButton: Button
    private lateinit var removePinButton: Button
    private lateinit var revokeAllButton: Button
    private lateinit var noTrustedDevicesText: TextView
    private lateinit var trustedDevicesContainer: LinearLayout
    private lateinit var addressText: TextView
    private lateinit var portText: TextView
    private lateinit var batteryHintContainer: View
    private lateinit var remoteCameraSwitch: MaterialSwitch
    private lateinit var cameraStatusText: TextView
    private lateinit var remoteFlashCard: View
    private lateinit var remoteFlashSwitch: MaterialSwitch
    private lateinit var flashStatusText: TextView
    private lateinit var turnOffFlashNowButton: Button
    private lateinit var childLightOverlay: View
    private lateinit var childLightOverlayText: TextView
    private var updatingCameraSwitch = false
    private var updatingFlashSwitch = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as MonitorService.MonitorBinder).service
            monitorService = service
            service.onStateChanged = { state -> renderState(state) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            monitorService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = DevicePrefs(this)
        if (prefs.childAlwaysDark) {
            delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        }
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        setContentView(R.layout.activity_monitor)

        textService = findViewById(R.id.textService)
        textStatus = findViewById(R.id.textStatus)
        noActiveListenersText = findViewById(R.id.noActiveListenersText)
        activeListenersContainer = findViewById(R.id.activeListenersContainer)
        pinStatusText = findViewById(R.id.pinStatusText)
        setPinButton = findViewById(R.id.setPinButton)
        toggleShowPinButton = findViewById(R.id.toggleShowPinButton)
        removePinButton = findViewById(R.id.removePinButton)
        revokeAllButton = findViewById(R.id.revokeAllButton)
        noTrustedDevicesText = findViewById(R.id.noTrustedDevicesText)
        trustedDevicesContainer = findViewById(R.id.trustedDevicesContainer)
        addressText = findViewById(R.id.address)
        portText = findViewById(R.id.port)
        batteryHintContainer = findViewById(R.id.batteryHintContainer)
        remoteCameraSwitch = findViewById(R.id.remoteCameraSwitch)
        cameraStatusText = findViewById(R.id.cameraStatusText)
        remoteFlashCard = findViewById(R.id.remoteFlashCard)
        remoteFlashSwitch = findViewById(R.id.remoteFlashSwitch)
        flashStatusText = findViewById(R.id.flashStatusText)
        turnOffFlashNowButton = findViewById(R.id.turnOffFlashNowButton)
        childLightOverlay = findViewById(R.id.childLightOverlay)
        childLightOverlayText = findViewById(R.id.childLightOverlayText)

        childLightOverlay.setOnClickListener {
            monitorService?.turnOffChildLight()
        }

        turnOffFlashNowButton.setOnClickListener {
            monitorService?.turnOffChildFlash()
        }

        remoteFlashSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingFlashSwitch) return@setOnCheckedChangeListener
            if (isChecked) {
                // Keep OFF until user reads safety guide AND runs the 3-second red-filter test!
                updatingFlashSwitch = true
                remoteFlashSwitch.isChecked = false
                updatingFlashSwitch = false
                showRearFlashSafetyTestDialog()
            } else {
                prefs.remoteFlashEnabled = false
                monitorService?.turnOffChildFlash()
                monitorService?.onSettingsChanged()
                updateFlashUi(monitorService?.getCurrentState())
            }
        }

        remoteCameraSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingCameraSwitch) return@setOnCheckedChangeListener
            if (isChecked) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    prefs.remoteCameraEnabled = true
                    monitorService?.onSettingsChanged()
                    updateCameraUi(monitorService?.getCurrentState())
                } else {
                    updatingCameraSwitch = true
                    remoteCameraSwitch.isChecked = false
                    updatingCameraSwitch = false
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.CAMERA),
                        REQ_CAMERA_PERMISSION
                    )
                }
            } else {
                prefs.remoteCameraEnabled = false
                monitorService?.onSettingsChanged()
                updateCameraUi(monitorService?.getCurrentState())
            }
        }

        setPinButton.setOnClickListener { showSetPinDialog() }
        toggleShowPinButton.setOnClickListener {
            pinVisible = !pinVisible
            updatePinUi()
        }
        removePinButton.setOnClickListener {
            prefs.childPin = null
            pinVisible = false
            Toast.makeText(this, R.string.pinDisabled, Toast.LENGTH_SHORT).show()
            updatePinUi()
            monitorService?.onSettingsChanged()
        }
        revokeAllButton.setOnClickListener {
            prefs.clearAllTrustedParents()
            monitorService?.onSettingsChanged(revokeAll = true)
        }
        findViewById<Button>(R.id.batterySettingsButton).setOnClickListener {
            openBatterySettings()
        }
        findViewById<Button>(R.id.stopMonitoringButton).setOnClickListener {
            stopServiceAndFinish()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                MaterialAlertDialogBuilder(this@MonitorActivity, R.style.Theme_ChildMonitor_Dialog)
                    .setTitle(R.string.childDevice)
                    .setMessage(R.string.screenOffTip)
                    .setPositiveButton(R.string.stopMonitoring) { _, _ ->
                        stopServiceAndFinish()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        })

        updatePinUi()
        updateCameraUi(null)
        updateBatteryHint()
        startAndBindService()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                prefs.remoteCameraEnabled = true
                monitorService?.onSettingsChanged()
                updateCameraUi(monitorService?.getCurrentState())
            } else {
                Toast.makeText(this, R.string.cameraPermissionRequired, Toast.LENGTH_LONG).show()
                updateCameraUi(monitorService?.getCurrentState())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateBatteryHint()
        monitorService?.getCurrentState()?.let { renderState(it) }
    }

    override fun onDestroy() {
        monitorService?.onStateChanged = null
        if (isBound) {
            try {
                unbindService(connection)
            } catch (_: Exception) {
            }
            isBound = false
        }
        super.onDestroy()
    }

    private fun startAndBindService() {
        val intent = Intent(this, MonitorService::class.java)
        ContextCompat.startForegroundService(this, intent)
        if (bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            isBound = true
        } else {
            Log.e(TAG, "Failed to bind MonitorService")
        }
    }

    private fun stopServiceAndFinish() {
        monitorService?.onStateChanged = null
        if (isBound) {
            try {
                unbindService(connection)
            } catch (_: Exception) {
            }
            isBound = false
        }
        stopService(Intent(this, MonitorService::class.java))
        finish()
    }

    private fun renderState(state: MonitorService.MonitorState) {
        textService.text = state.deviceName

        if (state.activeListeners.isEmpty()) {
            textStatus.text = getString(R.string.waitingForParent)
            textStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_primary))
            noActiveListenersText.visibility = View.VISIBLE
            activeListenersContainer.removeAllViews()
        } else {
            textStatus.text = getString(R.string.streamingToCount, state.activeListeners.size)
            textStatus.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            noActiveListenersText.visibility = View.GONE
            activeListenersContainer.removeAllViews()
            for (listener in state.activeListeners) {
                val tv = TextView(this).apply {
                    text = "\u25CF  ${listener.name}"
                    setTextColor(ContextCompat.getColor(this@MonitorActivity, R.color.status_live))
                    textSize = 15f
                    val padV = (5 * resources.displayMetrics.density).toInt()
                    setPadding(0, padV, 0, padV)
                }
                activeListenersContainer.addView(tv)
            }
        }

        updatePinUi()
        updateCameraUi(state)
        updateFlashUi(state)
        applyNightLightUi(state.lightBrightness, state.lightColor)
        renderTrustedParents(state.trustedParents)

        if (state.addresses.isEmpty()) {
            addressText.setText(R.string.notConnected)
        } else {
            addressText.text = state.addresses.joinToString("\n") { "${it.hostAddress} (${it.interfaceName})" }
        }
        portText.text = "${getString(R.string.portTitle)}: ${state.port}"
    }

    private fun applyNightLightUi(brightnessPercent: Int, color: String) {
        val lp = window.attributes
        if (brightnessPercent > 0) {
            childLightOverlay.visibility = View.VISIBLE
            if (color == Protocol.LIGHT_COLOR_WHITE) {
                childLightOverlay.setBackgroundColor(Color.parseColor("#FFF3DC"))
                childLightOverlayText.setTextColor(Color.parseColor("#555555"))
                childLightOverlayText.text = getString(R.string.childLightActiveWhiteBanner, brightnessPercent)
            } else {
                // Pure red (#FF0000): zero green & blue channels -> zero blue subpixels on OLED!
                childLightOverlay.setBackgroundColor(Color.parseColor("#FF0000"))
                childLightOverlayText.setTextColor(Color.parseColor("#3A0000"))
                childLightOverlayText.text = getString(R.string.childLightActiveBanner, brightnessPercent)
            }
            lp.screenBrightness = (brightnessPercent / 100f).coerceIn(0.01f, 1.0f)
            window.attributes = lp
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            childLightOverlay.visibility = View.GONE
            if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun updateCameraUi(state: MonitorService.MonitorState?) {
        val hasPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val allowed = prefs.remoteCameraEnabled && hasPerm
        updatingCameraSwitch = true
        remoteCameraSwitch.isChecked = allowed
        updatingCameraSwitch = false

        when {
            !allowed -> {
                cameraStatusText.setText(R.string.cameraDisabledStatus)
                cameraStatusText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }

            state?.cameraActive == true -> {
                val facingLabel = if (state.cameraFacing == Protocol.CAMERA_FRONT) {
                    getString(R.string.cameraFront)
                } else {
                    getString(R.string.cameraBack)
                }
                cameraStatusText.text = getString(R.string.cameraActiveStatus, facingLabel)
                cameraStatusText.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            }

            else -> {
                cameraStatusText.setText(R.string.cameraStandbyStatus)
                cameraStatusText.setTextColor(ContextCompat.getColor(this, R.color.accent_primary))
            }
        }
    }

    private fun updateFlashUi(state: MonitorService.MonitorState?) {
        if (state == null || !state.flashHardwareAvailable) {
            remoteFlashCard.visibility = View.GONE
            return
        }
        remoteFlashCard.visibility = View.VISIBLE
        val enabled = prefs.remoteFlashEnabled
        updatingFlashSwitch = true
        remoteFlashSwitch.isChecked = enabled
        updatingFlashSwitch = false

        val capsText = if (state.flashHardwareMaxLevel > 1) {
            getString(R.string.flashCapabilitiesLevels, state.flashHardwareMaxLevel)
        } else {
            getString(R.string.flashCapabilitiesOnOff)
        }

        when {
            !enabled -> {
                flashStatusText.setText(R.string.flashDisabledStatus)
                flashStatusText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                turnOffFlashNowButton.visibility = View.GONE
            }

            state.flashLevel > 0 -> {
                val levelDesc = if (state.flashMaxLevel > 1) {
                    getString(R.string.parentRearFlashLevel, state.flashLevel, state.flashMaxLevel)
                } else {
                    getString(R.string.parentRearFlashOn)
                }
                flashStatusText.text = getString(R.string.flashActiveStatus, levelDesc)
                flashStatusText.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                turnOffFlashNowButton.visibility = View.VISIBLE
            }

            else -> {
                flashStatusText.text = getString(R.string.flashStandbyStatus, capsText)
                flashStatusText.setTextColor(ContextCompat.getColor(this, R.color.accent_primary))
                turnOffFlashNowButton.visibility = View.GONE
            }
        }
    }

    private fun showRearFlashSafetyTestDialog() {
        var hasTested = false
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.flashSetupDialogTitle)
            .setMessage(R.string.flashSetupDialogMessage)
            .setNeutralButton(R.string.flashTestButton, null)
            .setPositiveButton(R.string.flashEnableButton, null)
            .setNegativeButton(R.string.cancel) { _, _ ->
                monitorService?.cancelTestRearFlash()
            }
            .create()

        dialog.setOnCancelListener {
            monitorService?.cancelTestRearFlash()
        }

        dialog.setOnShowListener {
            val enableBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val testBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            enableBtn.alpha = 0.45f

            testBtn.setOnClickListener {
                hasTested = true
                enableBtn.alpha = 1.0f
                monitorService?.testRearFlashBrief()
                Toast.makeText(this, R.string.flashTestingToast, Toast.LENGTH_SHORT).show()
            }

            enableBtn.setOnClickListener {
                if (!hasTested) {
                    Toast.makeText(this, R.string.flashTestRequiredHint, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                monitorService?.cancelTestRearFlash()
                prefs.remoteFlashEnabled = true
                monitorService?.onSettingsChanged()
                updateFlashUi(monitorService?.getCurrentState())
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun updatePinUi() {
        val pin = prefs.childPin
        if (pin == null) {
            pinStatusText.setText(R.string.pinNotSet)
            pinStatusText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            setPinButton.setText(R.string.setPin)
            toggleShowPinButton.visibility = View.GONE
            removePinButton.visibility = View.GONE
        } else {
            pinStatusText.text = if (pinVisible) {
                getString(R.string.pinEnabledVisible, pin)
            } else {
                getString(R.string.pinEnabledMasked)
            }
            pinStatusText.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            setPinButton.setText(R.string.changePin)
            toggleShowPinButton.visibility = View.VISIBLE
            toggleShowPinButton.setText(if (pinVisible) R.string.hidePin else R.string.showPin)
            removePinButton.visibility = View.VISIBLE
        }
    }

    private fun renderTrustedParents(parents: List<TrustedParent>) {
        trustedDevicesContainer.removeAllViews()
        if (parents.isEmpty()) {
            noTrustedDevicesText.visibility = View.VISIBLE
            revokeAllButton.visibility = View.GONE
            return
        }
        noTrustedDevicesText.visibility = View.GONE
        revokeAllButton.visibility = View.VISIBLE

        val inflater = LayoutInflater.from(this)
        for (parent in parents) {
            val row = inflater.inflate(R.layout.item_trusted_parent, trustedDevicesContainer, false)
            row.findViewById<TextView>(R.id.trustedParentName).text = parent.name
            row.findViewById<Button>(R.id.trustedParentRevokeButton).setOnClickListener {
                prefs.removeTrustedParent(parent.id)
                monitorService?.onSettingsChanged(revokedClientId = parent.id)
            }
            trustedDevicesContainer.addView(row)
        }
    }

    private fun showSetPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(4))
            hint = getString(R.string.enterNewPinHint)
            prefs.childPin?.let {
                setText(it)
                setSelection(it.length)
            }
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.enterNewPinTitle)
            .setView(container)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val entered = input.text.toString().trim()
                if (entered.length != 4 || !entered.all { c -> c.isDigit() }) {
                    input.error = getString(R.string.pinMustBe4Digits)
                    return@setOnClickListener
                }
                prefs.childPin = entered
                pinVisible = true
                Toast.makeText(this, R.string.pinSaved, Toast.LENGTH_SHORT).show()
                updatePinUi()
                monitorService?.onSettingsChanged()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun updateBatteryHint() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            batteryHintContainer.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) {
                View.GONE
            } else {
                View.VISIBLE
            }
        } else {
            batteryHintContainer.visibility = View.GONE
        }
    }

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        const val TAG = "MonitorActivity"
        private const val REQ_CAMERA_PERMISSION = 3001
    }
}
