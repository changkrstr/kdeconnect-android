/*
 * SPDX-FileCopyrightText: 2026 KDE Connect contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui.compose.screen.tailscale

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.kde.kdeconnect.tailscale.TailscaleManager.Phase
import org.kde.kdeconnect.tailscale.TailscaleManager.SaveError
import org.kde.kdeconnect.tailscale.TailscaleManager.TailscaleUiState
import org.kde.kdeconnect.ui.compose.KdeTheme
import org.kde.kdeconnect.ui.compose.KdeTopAppBar
import org.kde.kdeconnect.ui.compose.components.KdeThemePreviews
import org.kde.kdeconnect_tp.R

@Composable
fun TailscaleSettingsScreen(
    uiState: TailscaleUiState,
    onNavigateUp: () -> Unit,
    onSave: (String, String) -> SaveError?
) {
    var hostname by rememberSaveable { mutableStateOf(uiState.hostname) }
    // An auth key is deliberately kept out of SavedState: rememberSaveable can
    // persist its value to disk/instance state. It stays in memory only.
    var authKey by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf<String?>(null) }

    val invalidHostname = stringResource(R.string.tailscale_error_device_name)
    val invalidAuthKey = stringResource(R.string.tailscale_error_auth_key)
    val authKeyRequired = stringResource(R.string.tailscale_auth_key_required)
    val notInitialized = stringResource(R.string.tailscale_error_not_initialized)

    Scaffold(
        topBar = {
            KdeTopAppBar(
                title = stringResource(R.string.tailscale_settings_title),
                navIconDescription = stringResource(
                    androidx.appcompat.R.string.abc_action_bar_up_description
                ),
                navIconOnClick = onNavigateUp
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TailnetStatusCard(uiState)

            Text(
                text = stringResource(R.string.tailscale_device_name),
                style = MaterialTheme.typography.titleMedium
            )
            OutlinedTextField(
                value = hostname,
                onValueChange = {
                    hostname = it
                    formError = null
                },
                label = { Text(stringResource(R.string.tailscale_device_name_hint)) },
                supportingText = { Text(stringResource(R.string.tailscale_device_name_help)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = stringResource(R.string.tailscale_auth_key),
                style = MaterialTheme.typography.titleMedium
            )
            OutlinedTextField(
                value = authKey,
                onValueChange = {
                    authKey = it
                    formError = null
                },
                label = { Text(stringResource(R.string.tailscale_auth_key_hint)) },
                supportingText = { Text(stringResource(R.string.tailscale_auth_key_help)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = {
                    when (onSave(hostname, authKey)) {
                        null -> {
                            authKey = ""
                            formError = null
                        }
                        SaveError.InvalidHostname -> formError = invalidHostname
                        SaveError.InvalidAuthKey -> formError = invalidAuthKey
                        SaveError.AuthKeyRequired -> formError = authKeyRequired
                        SaveError.NotInitialized -> formError = notInitialized
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.tailscale_save_and_connect))
            }

            formError?.let { message ->
                Text(
                    text = message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.tailscale_about_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.tailscale_about),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TailnetStatusCard(uiState: TailscaleUiState) {
    val connected = uiState.phase == Phase.Connected
    val statusColor = when (uiState.phase) {
        Phase.Connected -> Color(0xFF2E7D32)
        Phase.Connecting -> MaterialTheme.colorScheme.primary
        Phase.Error, Phase.NeedsLogin, Phase.NeedsMachineAuth -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    val statusTitle = when (uiState.phase) {
        Phase.NotConfigured -> stringResource(R.string.tailscale_status_not_configured)
        Phase.Connecting -> stringResource(R.string.tailscale_status_connecting)
        Phase.Connected -> stringResource(R.string.tailscale_status_connected)
        Phase.NeedsLogin -> stringResource(R.string.tailscale_status_needs_login)
        Phase.NeedsMachineAuth -> stringResource(R.string.tailscale_status_needs_machine_auth)
        Phase.Error -> stringResource(R.string.tailscale_status_error)
        Phase.Disconnected -> stringResource(R.string.tailscale_status_disconnected)
    }
    val statusDetail = when (uiState.phase) {
        Phase.NotConfigured -> stringResource(R.string.tailscale_status_not_configured_detail)
        Phase.Connecting -> stringResource(R.string.tailscale_status_connecting_detail)
        Phase.Connected -> ""
        Phase.NeedsLogin -> stringResource(R.string.tailscale_status_needs_login_detail)
        Phase.NeedsMachineAuth -> stringResource(R.string.tailscale_status_needs_machine_auth_detail)
        Phase.Error -> uiState.detail.ifBlank { stringResource(R.string.tailscale_status_error_detail) }
        Phase.Disconnected -> stringResource(R.string.tailscale_status_disconnected_detail)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.tailscale_status_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Text(
                    text = statusTitle,
                    style = MaterialTheme.typography.titleMedium
                )
            }
            if (connected && uiState.tailnetIp.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.tailscale_tailnet_ip, uiState.tailnetIp),
                    style = MaterialTheme.typography.bodyLarge
                )
                if (uiState.selfHostname.isNotEmpty() && uiState.selfHostname != uiState.hostname) {
                    Text(
                        text = stringResource(R.string.tailscale_status_device, uiState.selfHostname),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Text(
                    text = statusDetail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@KdeThemePreviews
@Composable
private fun TailscaleSettingsPreview() {
    KdeTheme(context = LocalContext.current) {
        TailscaleSettingsScreen(
            uiState = TailscaleUiState(
                phase = Phase.Connected,
                hostname = "my-phone",
                tailnetIp = "100.100.1.2",
                configured = true
            ),
            onNavigateUp = {},
            onSave = { _, _ -> null }
        )
    }
}
