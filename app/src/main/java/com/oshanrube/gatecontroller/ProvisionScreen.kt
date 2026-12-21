package com.oshanrube.gatecontroller

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/**
 * The provisioning screen. Stateless over the view model's one flow: each state draws itself,
 * and the only ways out are the view model's own calls and the Close/Done button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProvisionScreen(viewModel: ProvisionViewModel, onClose: () -> Unit) {
    val state by viewModel.state.collectAsState()

    Scaffold(topBar = { TopAppBar(title = { Text("Add a device") }) }) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            when (val s = state) {
                is ProvisionUiState.Preparing -> Busy("Checking your setup link…")
                is ProvisionUiState.Working -> Busy(s.message)
                is ProvisionUiState.Form -> FormContent(s, viewModel)
                is ProvisionUiState.Done -> Message(
                    title = "Settings sent",
                    body = "The device is restarting and will come online in a moment. You can "
                        + "follow along back in the app.",
                    buttonLabel = "Done",
                    onButton = onClose,
                )
                is ProvisionUiState.Failed -> Message(
                    title = "Couldn't finish",
                    body = s.message,
                    buttonLabel = "Close",
                    onButton = onClose,
                )
            }
        }
    }
}

@Composable
private fun Busy(message: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = 24.dp),
        )
    }
}

@Composable
private fun FormContent(form: ProvisionUiState.Form, viewModel: ProvisionViewModel) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Pick the Wi-Fi network this ${form.kind.label} should join. It is the network "
                + "the device uses from then on, not the one it is broadcasting now.",
            style = MaterialTheme.typography.bodyMedium,
        )

        if (form.networks.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                form.networks.forEach { network ->
                    val label = network.ssid + if (!network.secure) "  ·  open" else ""
                    if (network.ssid == form.ssid) {
                        Button(
                            onClick = { viewModel.onNetworkPick(network) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(label)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { viewModel.onNetworkPick(network) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(label)
                        }
                    }
                }
            }
            OutlinedButton(onClick = viewModel::rescan, modifier = Modifier.fillMaxWidth()) {
                Text("Rescan")
            }
        } else if (form.scanFailed) {
            Text(
                text = "Couldn't list nearby networks. Type your network's name below, or tap "
                    + "Rescan to try again.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = viewModel::rescan, modifier = Modifier.fillMaxWidth()) {
                Text("Rescan")
            }
        }

        OutlinedTextField(
            value = form.ssid,
            onValueChange = viewModel::onSsidChange,
            label = { Text("Wi-Fi network name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = form.password,
            onValueChange = viewModel::onPasswordChange,
            label = { Text("Wi-Fi password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        if (form.kind.needsName) {
            OutlinedTextField(
                value = form.beaconName,
                onValueChange = viewModel::onBeaconNameChange,
                label = { Text("Beacon name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (form.error != null) {
            Text(
                text = form.error,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Button(
            onClick = viewModel::submit,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Continue")
        }
    }
}

@Composable
private fun Message(title: String, body: String, buttonLabel: String, onButton: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.headlineSmall)
        Text(text = body, style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(
            onClick = onButton,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(buttonLabel)
        }
    }
}
