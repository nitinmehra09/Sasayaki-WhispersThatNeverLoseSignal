package com.omnimesh.app.ui.qr

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.omnimesh.transport.qr.AnimatedQrFrame
import kotlinx.coroutines.delay

/**
 * Live rateless LT fountain QR emitter dialog (`Phase 2`).
 * Cycles through [frames] at ~4 fps so a receiving phone camera can reconstruct the signed `.omb`
 * bundle even if frames are missed, with Pause/Resume controls.
 */
@Composable
public fun AnimatedQrDisplayDialog(
    frames: List<AnimatedQrFrame>,
    onDismiss: () -> Unit,
) {
    if (frames.isEmpty()) {
        onDismiss()
        return
    }
    var currentIndex by remember(frames) { mutableIntStateOf(0) }
    var isPaused by remember(frames) { mutableStateOf(false) }

    LaunchedEffect(frames, isPaused) {
        while (!isPaused) {
            delay(FRAME_INTERVAL_MS)
            currentIndex = (currentIndex + 1) % frames.size
        }
    }

    val activeFrame = frames[currentIndex]
    val qrBitmap =
        remember(activeFrame) {
            StaticQrGenerator.generateBitmap(activeFrame.encodeToQrText(), sizePx = QR_SIZE_PX)
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Animated QR Fountain Stream") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text =
                        "Frame ${currentIndex + 1} / ${frames.size} " +
                            "(min ${activeFrame.minRequiredFrames} needed • ${activeFrame.totalLengthBytes} B)",
                    style = MaterialTheme.typography.labelLarge,
                )
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "Animated fountain QR frame ${currentIndex + 1}",
                        modifier = Modifier.size(260.dp),
                    )
                }
                Text(
                    text = "Point the receiving phone's \"Scan Animated QR\" camera at this screen.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { isPaused = !isPaused }) {
                        Text(if (isPaused) "Resume" else "Pause")
                    }
                    OutlinedButton(onClick = { currentIndex = (currentIndex + 1) % frames.size }) {
                        Text("Next Frame")
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Done") }
        },
    )
}

private const val FRAME_INTERVAL_MS: Long = 260L
private const val QR_SIZE_PX: Int = 560
