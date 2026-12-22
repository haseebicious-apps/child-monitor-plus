/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Modernized UI, added editable device name, Android 13+ notification
 * permission support, and GPLv3 about dialog.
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
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch

class StartActivity : AppCompatActivity() {

    private lateinit var prefs: DevicePrefs
    private lateinit var deviceNameValue: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        Log.i(TAG, "ChildMonitor launched")
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_start)

        prefs = DevicePrefs(this)
        deviceNameValue = findViewById(R.id.deviceNameValue)
        refreshDeviceName()

        findViewById<Button>(R.id.editDeviceNameButton).setOnClickListener {
            showRenameDialog()
        }

        findViewById<Button>(R.id.useChildDevice).setOnClickListener {
            launchChildModeWithPermissions()
        }

        findViewById<Button>(R.id.useParentDevice).setOnClickListener {
            launchParentModeWithPermissions()
        }

        val checkUpdatesButton = findViewById<Button>(R.id.checkUpdatesButton)
        if (AppUpdater.isSupported) {
            checkUpdatesButton.visibility = View.VISIBLE
            checkUpdatesButton.setOnClickListener {
                AppUpdater.checkForUpdates(this)
            }
        } else {
            checkUpdatesButton.visibility = View.GONE
        }

        findViewById<Button>(R.id.aboutButton).setOnClickListener {
            MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
                .setTitle(R.string.aboutAndLicense)
                .setMessage(R.string.aboutMessage)
                .setPositiveButton(R.string.ok, null)
                .show()
        }

        setupThemeControls()
        requestStartupPermissionsIfNeeded()
    }

    private fun requestStartupPermissionsIfNeeded() {
        if (prefs.hasPromptedStartupPermissions) return
        prefs.hasPromptedStartupPermissions = true
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_STARTUP_PERMISSIONS)
        }
    }

    private fun setupThemeControls() {
        val toggleGroup = findViewById<MaterialButtonToggleGroup>(R.id.themeToggleGroup)
        val initialId = when (prefs.themeMode) {
            DevicePrefs.THEME_LIGHT -> R.id.themeLightButton
            DevicePrefs.THEME_DARK -> R.id.themeDarkButton
            else -> R.id.themeSystemButton
        }
        toggleGroup.check(initialId)
        toggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.themeLightButton -> DevicePrefs.THEME_LIGHT
                R.id.themeDarkButton -> DevicePrefs.THEME_DARK
                else -> DevicePrefs.THEME_SYSTEM
            }
            if (prefs.themeMode != mode) {
                prefs.themeMode = mode
                AppCompatDelegate.setDefaultNightMode(prefs.themeModeToNightMode())
            }
        }

        val childDarkSwitch = findViewById<MaterialSwitch>(R.id.childAlwaysDarkSwitch)
        childDarkSwitch.isChecked = prefs.childAlwaysDark
        childDarkSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.childAlwaysDark = isChecked
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDeviceName()
    }

    private fun refreshDeviceName() {
        deviceNameValue.text = prefs.deviceName
    }

    private fun showRenameDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(prefs.deviceName)
            setSelection(text.length)
            hint = getString(R.string.renameDeviceHint)
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.renameDeviceTitle)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.deviceName = input.text.toString()
                refreshDeviceName()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun launchChildModeWithPermissions() {
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            startActivity(Intent(this, MonitorActivity::class.java))
        } else {
            ActivityCompat.requestPermissions(
                this,
                needed.toTypedArray(),
                REQ_CHILD_PERMISSIONS
            )
        }
    }

    private fun launchParentModeWithPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_PARENT_PERMISSIONS
            )
        } else {
            startActivity(Intent(this, DiscoverActivity::class.java))
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_CHILD_PERMISSIONS -> {
                val hasAudio = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasAudio) {
                    startActivity(Intent(this, MonitorActivity::class.java))
                } else {
                    Toast.makeText(this, R.string.audioPermissionRequired, Toast.LENGTH_LONG).show()
                }
            }

            REQ_PARENT_PERMISSIONS -> {
                // Notification permission is helpful but optional; always allow entering Parent mode
                startActivity(Intent(this, DiscoverActivity::class.java))
            }
        }
    }

    companion object {
        const val TAG = "ChildMonitor"
        private const val REQ_STARTUP_PERMISSIONS = 1000
        private const val REQ_CHILD_PERMISSIONS = 1001
        private const val REQ_PARENT_PERMISSIONS = 1002
    }
}
