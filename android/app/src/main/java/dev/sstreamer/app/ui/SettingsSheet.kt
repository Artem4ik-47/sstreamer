package dev.sstreamer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.sstreamer.app.DEVICE_NAME_MAX
import dev.sstreamer.app.ModelChoice
import dev.sstreamer.app.Settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    initial: Settings,
    /** Models the server reports as loaded; null = unknown, then nothing is disabled. */
    available: Set<String>?,
    onDismiss: () -> Unit,
    onSave: (Settings) -> Unit,
    onTest: (url: String) -> Unit,
) {
    var url by remember { mutableStateOf(initial.url) }
    val tokenState = rememberTextFieldState(initial.token)
    val token = tokenState.text.toString()
    var showToken by remember { mutableStateOf(false) }
    var voice by remember { mutableStateOf(initial.voiceProcessing) }
    var model by remember { mutableStateOf(initial.model) }
    var deviceName by remember { mutableStateOf(initial.deviceName) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            SheetValue.Hidden,
            setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            // scrollable and keyboard-aware: with the keyboard open the sheet is short, and a plain column
            // would squeeze its last rows (the Voice processing switch ended up drawn over the fields above)
            Modifier
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Server", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Address of your sstreamer server and its access token.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Server URL") },
                placeholder = { Text("http://your-server:8080") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedSecureTextField(
                state = tokenState,
                label = { Text("Access token") },
                textObfuscationMode = if (showToken) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showToken = !showToken }) {
                        Icon(
                            if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showToken) "Hide token" else "Show token",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = deviceName,
                onValueChange = { deviceName = it.take(DEVICE_NAME_MAX) },
                label = { Text("Device name") },
                placeholder = { Text(android.os.Build.MODEL) },
                supportingText = { Text("Shown in the Recordings list and to PCs that watch this phone") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Recognition model", style = MaterialTheme.typography.titleMedium)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    ModelChoice.entries.forEachIndexed { i, choice ->
                        SegmentedButton(
                            selected = model == choice,
                            onClick = { model = choice },
                            shape = SegmentedButtonDefaults.itemShape(i, ModelChoice.entries.size),
                            enabled = available == null || available.containsAll(choice.models),
                        ) { Text(choice.label) }
                    }
                }
                Text(
                    "Parakeet is fast. Whisper is slower but more accurate on difficult audio. " +
                        "Both shows the two results together.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Voice processing", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Echo cancellation and noise suppression. Turn on when you speak into the phone; " +
                            "leave off to transcribe sound playing from the phone itself.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = voice, onCheckedChange = { voice = it })
            }
            Spacer(Modifier.height(4.dp))
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(
                    onClick = { onTest(url.trim()) },
                    enabled = url.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("Test connection") }
                Button(
                    onClick = { onSave(Settings(url.trim(), token.trim(), voice, model, deviceName.trim())) },
                    enabled = url.isNotBlank() && token.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("Save") }
            }
            if (version != null) {
                Text(
                    "Version $version",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
