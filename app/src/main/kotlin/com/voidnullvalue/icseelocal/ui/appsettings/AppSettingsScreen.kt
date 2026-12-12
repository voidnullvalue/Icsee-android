package com.voidnullvalue.icseelocal.ui.appsettings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.voidnullvalue.icseelocal.ui.components.AppScaffold

@Composable
fun AppSettingsScreen(
    onBack: () -> Unit,
    viewModel: AppSettingsViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsState()
    val cameras by viewModel.cameras.collectAsState()

    AppScaffold(title = "App settings", onBack = onBack) { padding ->
        Column(
            Modifier
                .fillMaxWidth()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Picture-in-Picture")
                    Text(
                        "Keep the live stream in a floating window when you leave the app",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.pipEnabled,
                    onCheckedChange = { viewModel.setPipEnabled(it) },
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Set camera clock")
                    Text(
                        "Overwrite the selected device's clock with this phone's time",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CameraClockControls(
                    cameras = cameras,
                    selectedId = state.selectedCameraId,
                    busy = state.clockBusy,
                    onSelect = viewModel::selectCamera,
                    onSet = viewModel::setCameraClock,
                )
            }
            state.clockStatus?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun CameraClockControls(
    cameras: List<com.voidnullvalue.icseelocal.model.CameraDescriptor>,
    selectedId: String?,
    busy: Boolean,
    onSelect: (String) -> Unit,
    onSet: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val selected = cameras.firstOrNull { it.id == selectedId }
    Column(horizontalAlignment = Alignment.End) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { menuOpen = true }, enabled = !busy && cameras.isNotEmpty()) {
                Text(selected?.displayName ?: "Camera")
            }
            Button(
                onClick = onSet,
                enabled = !busy && selected != null,
                modifier = Modifier.padding(start = 8.dp),
            ) {
                Text(if (busy) "Setting…" else "Set clock")
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            cameras.forEach { camera ->
                DropdownMenuItem(
                    text = { Text(camera.displayName) },
                    onClick = {
                        onSelect(camera.id)
                        menuOpen = false
                    },
                )
            }
        }
    }
}
