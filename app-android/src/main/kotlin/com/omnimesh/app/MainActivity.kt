package com.omnimesh.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.omnimesh.app.ui.OmniMeshApp

/**
 * OmniMesh Android entry point wired to [OmniMeshServiceLocator.service]
 * (`FakeMessagingService` for pre-freeze `B1.1`/`B1.4` UI work; switched to real core in `B1.3`).
 */
public class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OmniMeshApp(
                service = OmniMeshServiceLocator.service,
                fakeService = OmniMeshServiceLocator.fakeServiceOrNull,
            )
        }
    }
}
