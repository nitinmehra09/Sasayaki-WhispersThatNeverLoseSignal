package com.omnimesh.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.omnimesh.app.spike.BleSpikeScreen
import com.omnimesh.app.ui.theme.OmniMeshTheme
import com.omnimesh.core.service.InternetConsentState

/**
 * Minimal Phase 0 Android skeleton entry point (`B0.2`).
 * Hosts the normal Material 3 theme shell and direct access to the `B0.1` BLE feasibility spike.
 * Phase 1 UI (`B1.1`) starts only after `AB0.2` freezes all five shared contracts.
 */
public class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val defaultConsent = InternetConsentState()
            OmniMeshTheme(isInternetMode = defaultConsent.isInternetActive) {
                OmniMeshPhase0Shell()
            }
        }
    }
}

@Composable
private fun OmniMeshPhase0Shell() {
    var showBleSpike by rememberSaveable { mutableStateOf(false) }

    if (showBleSpike) {
        BleSpikeScreen(onBack = { showBleSpike = false })
    } else {
        Scaffold { innerPadding ->
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "OmniMesh — Phase 0 Skeleton",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Offline by default (Internet Mode: OFF)",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text =
                                "Android backups disabled. Ready for Phase 0 BLE feasibility testing " +
                                    "on physical devices (API ${Build.VERSION.SDK_INT}).",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Button(
                    onClick = { showBleSpike = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Open BLE Feasibility Spike (B0.1)")
                }
            }
        }
    }
}
