/*
 * SPDX-FileCopyrightText: 2026 KDE Connect contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.kde.kdeconnect.tailscale.TailscaleManager
import org.kde.kdeconnect.ui.compose.KdeTheme
import org.kde.kdeconnect.ui.compose.screen.tailscale.TailscaleSettingsScreen

class TailscaleSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        TailscaleManager.initialize(applicationContext)

        setContent {
            KdeTheme(this) {
                val uiState by TailscaleManager.state.collectAsStateWithLifecycle()
                TailscaleSettingsScreen(
                    uiState = uiState,
                    onNavigateUp = { onBackPressedDispatcher.onBackPressed() },
                    onSave = { hostname, authKey ->
                        TailscaleManager.saveSettings(hostname, authKey)
                    }
                )
            }
        }
    }
}
