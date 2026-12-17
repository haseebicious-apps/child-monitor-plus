/*
 * This file is part of Child Monitor Plus.
 * F-Droid flavor stub: in-app updating is intentionally excluded so F-Droid manages updates.
 *
 * Child Monitor Plus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor Plus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor Plus. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import androidx.appcompat.app.AppCompatActivity

object AppUpdater {
    const val isSupported: Boolean = false

    fun checkForUpdates(activity: AppCompatActivity) {
        // Not used in F-Droid flavor
    }
}
