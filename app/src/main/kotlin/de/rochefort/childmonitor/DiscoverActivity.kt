/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Replaced flaky NsdManager-only discovery with dual-layer UDP + fixed
 * mDNS scanner, added instant recent-device reconnect, live listener & PIN badges,
 * refresh button, and inline manual IP/VPN entry.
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

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class DiscoverActivity : AppCompatActivity() {

    private lateinit var prefs: DevicePrefs
    private lateinit var scanner: ChildDeviceScanner

    private lateinit var parentDeviceNameSubtitle: TextView
    private lateinit var recentChildCard: View
    private lateinit var recentChildName: TextView
    private lateinit var recentChildAddress: TextView
    private lateinit var recentReconnectButton: Button
    private lateinit var emptyDevicesText: TextView
    private lateinit var discoveredDevicesContainer: LinearLayout
    private lateinit var manualConnectCard: View
    private lateinit var ipAddressField: EditText
    private lateinit var portField: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_discover)
        prefs = DevicePrefs(this)

        parentDeviceNameSubtitle = findViewById(R.id.parentDeviceNameSubtitle)
        recentChildCard = findViewById(R.id.recentChildCard)
        recentChildName = findViewById(R.id.recentChildName)
        recentChildAddress = findViewById(R.id.recentChildAddress)
        recentReconnectButton = findViewById(R.id.recentReconnectButton)
        emptyDevicesText = findViewById(R.id.emptyDevicesText)
        discoveredDevicesContainer = findViewById(R.id.discoveredDevicesContainer)
        manualConnectCard = findViewById(R.id.manualConnectCard)
        ipAddressField = findViewById(R.id.ipAddressField)
        portField = findViewById(R.id.portField)

        refreshParentNameSubtitle()
        parentDeviceNameSubtitle.setOnClickListener { showRenameDialog() }

        scanner = ChildDeviceScanner(
            context = this,
            unicastHintProvider = {
                listOfNotNull(
                    prefs.recentChild?.address?.takeIf { it.isNotBlank() },
                    prefs.lastManualAddress.takeIf { it.isNotBlank() }
                ).distinct()
            },
            onDevicesChanged = { devices ->
                renderDiscoveredDevices(devices)
            }
        )

        findViewById<Button>(R.id.refreshButton).setOnClickListener {
            scanner.refresh()
        }

        findViewById<Button>(R.id.toggleManualConnectButton).setOnClickListener {
            manualConnectCard.visibility = if (manualConnectCard.visibility == View.VISIBLE) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }

        ipAddressField.setText(prefs.lastManualAddress)
        portField.setText(prefs.lastManualPort.toString())

        findViewById<Button>(R.id.connectViaAddressButton).setOnClickListener {
            val address = ipAddressField.text.toString().trim()
            val portStr = portField.text.toString().trim()
            if (address.isEmpty()) {
                Toast.makeText(this, R.string.invalidAddress, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val port = portStr.toIntOrNull()
            if (port == null || port !in 1..65535) {
                Toast.makeText(this, R.string.invalidPort, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.lastManualAddress = address
            prefs.lastManualPort = port
            connectToChild(address = address, port = port, name = address, childId = "")
        }

        refreshRecentCard()
    }

    override fun onStart() {
        super.onStart()
        refreshParentNameSubtitle()
        refreshRecentCard()
        scanner.start()
    }

    override fun onStop() {
        scanner.stop()
        super.onStop()
    }

    override fun onDestroy() {
        scanner.shutdown()
        super.onDestroy()
    }

    private fun refreshParentNameSubtitle() {
        parentDeviceNameSubtitle.text = "${getString(R.string.deviceNameLabel)}: ${prefs.deviceName} (${getString(R.string.edit)})"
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
                refreshParentNameSubtitle()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun refreshRecentCard() {
        val recent = prefs.recentChild
        if (recent == null) {
            recentChildCard.visibility = View.GONE
            return
        }
        recentChildCard.visibility = View.VISIBLE
        recentChildName.text = recent.name
        recentChildAddress.text = "${recent.address}:${recent.port}"
        recentReconnectButton.setOnClickListener {
            connectToChild(
                address = recent.address,
                port = recent.port,
                name = recent.name,
                childId = recent.childId
            )
        }
    }

    private fun renderDiscoveredDevices(devices: List<DiscoveredChild>) {
        // Keep recentChild's IP fresh if discovery found the same childId at a new IP
        val recent = prefs.recentChild
        if (recent != null && recent.childId.isNotBlank()) {
            val updated = devices.firstOrNull { it.childId == recent.childId }
            if (updated != null && (updated.address != recent.address || updated.port != recent.port || updated.name != recent.name)) {
                prefs.recentChild = RecentChild(
                    childId = updated.childId,
                    name = updated.name,
                    address = updated.address,
                    port = updated.port,
                    pinRequired = updated.pinRequired
                )
                refreshRecentCard()
            }
        }

        discoveredDevicesContainer.removeAllViews()
        if (devices.isEmpty()) {
            emptyDevicesText.visibility = View.VISIBLE
            return
        }
        emptyDevicesText.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        for (device in devices) {
            val itemView = inflater.inflate(R.layout.item_discovered_child, discoveredDevicesContainer, false)
            itemView.findViewById<TextView>(R.id.childItemName).text = device.name
            itemView.findViewById<TextView>(R.id.childItemMeta).text = "${device.address}:${device.port}"

            val listenersBadge = itemView.findViewById<TextView>(R.id.childItemListenersBadge)
            if (device.listenersCount > 0) {
                listenersBadge.visibility = View.VISIBLE
                listenersBadge.text = getString(R.string.listenersCountBadge, device.listenersCount)
            } else {
                listenersBadge.visibility = View.GONE
            }

            val pinBadge = itemView.findViewById<TextView>(R.id.childItemPinBadge)
            pinBadge.visibility = if (device.pinRequired) View.VISIBLE else View.GONE

            itemView.setOnClickListener {
                connectToChild(
                    address = device.address,
                    port = device.port,
                    name = device.name,
                    childId = device.childId
                )
            }
            discoveredDevicesContainer.addView(itemView)
        }
    }

    private fun connectToChild(address: String, port: Int, name: String, childId: String) {
        val intent = Intent(this, ListenActivity::class.java).apply {
            putExtra(ListenService.EXTRA_ADDRESS, address)
            putExtra(ListenService.EXTRA_PORT, port)
            putExtra(ListenService.EXTRA_NAME, name)
            putExtra(ListenService.EXTRA_CHILD_ID, childId)
        }
        startActivity(intent)
    }
}
