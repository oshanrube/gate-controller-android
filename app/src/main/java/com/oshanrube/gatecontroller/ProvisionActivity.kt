package com.oshanrube.gatecontroller

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier

/**
 * The native "add a gate or beacon" screen, opened by the web app over
 * gatecontroller://add-device?ticket=...&kind=... (see the web app's ProvisioningService).
 *
 * All the work is in ProvisionViewModel; this just reads the deep link and shows the screen.
 */
class ProvisionActivity : ComponentActivity() {

    private val viewModel: ProvisionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val data = intent?.data
        viewModel.start(data?.getQueryParameter("ticket"), data?.getQueryParameter("kind"))

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ProvisionScreen(viewModel, onClose = { finish() })
                }
            }
        }
    }
}
