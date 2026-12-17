/*
 * This file is part of Child Monitor (v2.1 fork).
 * Modified 2026: Added Application class to apply saved Light/Dark/System theme on startup.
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

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate

class ChildMonitorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = DevicePrefs(this)
        AppCompatDelegate.setDefaultNightMode(prefs.themeModeToNightMode())
    }
}
