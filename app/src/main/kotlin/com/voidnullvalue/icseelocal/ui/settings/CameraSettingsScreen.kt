package com.voidnullvalue.icseelocal.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import com.voidnullvalue.icseelocal.ble.BlePairedCamera
import com.voidnullvalue.icseelocal.discovery.DiscoveryBeacon
import com.voidnullvalue.icseelocal.model.StreamType
import com.voidnullvalue.icseelocal.video.RtspUrlBuilder
import com.voidnullvalue.icseelocal.video.RtspUrlRedactor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraSettingsScreen(
    cameraId: String?,
    prefillBeacon: DiscoveryBeacon? = null,
    prefillBle: BlePairedCamera? = null,
    onDone: () -> Unit,
    viewModel: CameraSettingsViewModel = viewModel(),
) {
    LaunchedEffect(cameraId, prefillBeacon, prefillBle) {
        when {
            prefillBeacon != null -> viewModel.loadFromDiscovery(prefillBeacon)
            prefillBle != null -> viewModel.loadFromBlePairing(prefillBle)
            else -> viewModel.load(cameraId)
        }
    }
    val state by viewModel.state.collectAsState()

    com.voidnullvalue.icseelocal.ui.components.AppScaffold(
        title = if (state.isExisting) "Camera settings" else "Add camera",
        onBack = onDone,
    ) { padding ->
        Column(
            Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
        ) {
            OutlinedTextField(
                value = state.displayName,
                onValueChange = { v -> viewModel.update { it.copy(displayName = v) } },
                label = { Text("Name") },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            OutlinedTextField(
                value = state.host,
                onValueChange = { v -> viewModel.update { it.copy(host = v) } },
                label = { Text("Host / IP address") },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            OutlinedTextField(
                value = state.dvripPort,
                onValueChange = { v -> viewModel.update { it.copy(dvripPort = v.filter { c -> c.isDigit() }) } },
                label = { Text("DVRIP port") },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            OutlinedTextField(
                value = state.channel,
                onValueChange = { v -> viewModel.update { it.copy(channel = v.filter { c -> c.isDigit() }) } },
                label = { Text("Channel") },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            if (!state.isExisting) {
                // Multi-channel NVR/PVR: one save creates one entry per channel
                // (see expandChannelDescriptors). Detect asks the device via
                // CONFIG_GET; the catalogs it uses are not live-confirmed, so the
                // field stays manually editable as the fallback.
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.channelCount,
                        onValueChange = { v -> viewModel.update { it.copy(channelCount = v.filter { c -> c.isDigit() }.take(2)) } },
                        label = { Text("Channels") },
                        modifier = Modifier.width(140.dp).padding(end = 8.dp),
                    )
                    // Detect needs a real account: probing admin/blank is
                    // pointless on a provisioned device and can trip the
                    // camera's login-rate lockout before the real login runs.
                    val detectEnabled = !state.detecting &&
                        state.username.isNotBlank() &&
                        !state.username.equals("admin", ignoreCase = true)
                    OutlinedButton(onClick = { viewModel.detectChannels() }, enabled = detectEnabled) {
                        if (state.detecting) {
                            CircularProgressIndicator(Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                        } else {
                            Text("Detect")
                        }
                    }
                }
                val detectHint = when {
                    state.username.isBlank() -> "Detect needs a username (entered below)."
                    state.username.equals("admin", ignoreCase = true) ->
                        "Detect needs a non-admin account (the factory admin can't query channels)."
                    else -> null
                }
                detectHint?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                }
                state.detectResult?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                }
            }
            OutlinedTextField(
                value = state.username,
                onValueChange = { v -> viewModel.update { it.copy(username = v) } },
                label = { Text("Username") },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            var passwordVisible by remember { mutableStateOf(false) }
            OutlinedTextField(
                value = state.password,
                onValueChange = { v -> viewModel.update { it.copy(password = v) } },
                label = { Text("Password") },
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                trailingIcon = {
                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                        Icon(
                            imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (passwordVisible) "Hide password" else "Show password",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Text("RTSP fallback (admin/blank first)", modifier = Modifier.padding(top = 12.dp, end = 8.dp))
                Switch(
                    checked = state.rtspFallbackEnabled,
                    onCheckedChange = { v -> viewModel.update { it.copy(rtspFallbackEnabled = v) } },
                )
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Text(
                    "Use sub stream (lower res — needed on some phones)",
                    modifier = Modifier.weight(1f).padding(top = 12.dp, end = 8.dp),
                )
                Switch(
                    checked = state.streamType == StreamType.SUB,
                    onCheckedChange = { v ->
                        viewModel.update {
                            it.copy(streamType = if (v) StreamType.SUB else StreamType.MAIN)
                        }
                    },
                )
            }
            if (state.rtspFallbackEnabled) {
                OutlinedTextField(
                    value = state.rtspPort,
                    onValueChange = { v -> viewModel.update { it.copy(rtspPort = v.filter { c -> c.isDigit() }) } },
                    label = { Text("RTSP port") },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
            }

            if (state.host.isNotBlank()) {
                // Convenience: the exact RTSP URL this app plays, so it can be pasted
                // into VLC/ffmpeg/another NVR. Channel is descriptor 0-based + 1 (the
                // camera's RTSP path is 1-based); stream 0 = main, 1 = sub. Mirrors
                // RtspVideoPlayer.start(). Username falls back to the factory "admin".
                val clipboard = LocalClipboardManager.current
                val rtspUrl = remember(state.host, state.rtspPort, state.username, state.password, state.channel, state.streamType) {
                    RtspUrlBuilder.build(
                        host = state.host,
                        port = state.rtspPort.toIntOrNull() ?: 554,
                        username = state.username.ifBlank { RtspUrlBuilder.FALLBACK_USERNAME },
                        password = state.password,
                        channel = (state.channel.toIntOrNull() ?: 0) + 1,
                        mainStream = state.streamType == StreamType.MAIN,
                    )
                }
                var copied by remember { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1500); copied = false } }

                Text(
                    "RTSP stream URL",
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
                SelectionContainer {
                    Text(
                        RtspUrlRedactor.redact(rtspUrl),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
                Text(
                    "Password is hidden on screen; Copy URL includes credentials for VLC.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp)) {
                    Button(onClick = { clipboard.setText(AnnotatedString(rtspUrl)); copied = true }) {
                        Text(if (copied) "Copied!" else "Copy URL")
                    }
                }
            }

            Text(
                "Default credentials: admin / admin",
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp, top = 4.dp),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Button(onClick = viewModel::testConnection, enabled = !state.testing && state.host.isNotBlank()) {
                    if (state.testing) CircularProgressIndicator(Modifier.padding(end = 8.dp))
                    Text(if (state.testing) "Testing..." else "Test connection")
                }
            }
            state.testResult?.let {
                Text(it, modifier = Modifier.padding(bottom = 8.dp, top = 4.dp),
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall
                )
            }

            Divider(modifier = Modifier.padding(vertical = 16.dp))

            // Retrieve real provisioned credentials
            Text("Retrieve Real Credentials", style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
            Text(
                "After provisioning, the factory admin account (admin/no-password) works temporarily. " +
                    "Use this to retrieve the real account credentials.",
                modifier = Modifier.padding(bottom = 8.dp, top = 4.dp),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Button(
                    onClick = viewModel::retrieveRealCredentials,
                    enabled = !state.retrievingCreds && state.host.isNotBlank() && state.username.isNotBlank()
                ) {
                    if (state.retrievingCreds) CircularProgressIndicator(Modifier.padding(end = 8.dp))
                    Text(if (state.retrievingCreds) "Retrieving..." else "Retrieve Credentials")
                }
            }

            state.retrievedUsername?.let { username ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
                    ),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Real Account Credentials Found:", style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
                        SelectionContainer {
                            Column {
                                Text(
                                    "Username: $username",
                                    modifier = Modifier.padding(top = 8.dp),
                                    style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                )
                                state.retrievedPassword?.let { password ->
                                    Text(
                                        "Password: $password",
                                        modifier = Modifier.padding(top = 6.dp),
                                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = { viewModel.update { it.copy(username = username, password = state.retrievedPassword ?: "") } },
                            modifier = Modifier.padding(top = 8.dp)
                        ) {
                            Text("Use These Credentials")
                        }
                    }
                }
            }

            state.retrieveCredsError?.let {
                Text(
                    "✗ $it",
                    modifier = Modifier.padding(top = 8.dp),
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.error
                )
            }

            state.saveError?.let {
                Text(
                    "Error: $it",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                com.voidnullvalue.icseelocal.ui.components.GradientButton(
                    text = if (state.saving) "Saving…" else "Save",
                    busy = state.saving,
                    enabled = !state.saving,
                    modifier = Modifier.weight(1f),
                    onClick = { viewModel.save(onDone) },
                )
                if (state.isExisting) {
                    androidx.compose.foundation.layout.Spacer(Modifier.width(10.dp))
                    Button(
                        onClick = { viewModel.delete(onDone) },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                    ) { Text("Delete") }
                }
            }
        }
    }
}
