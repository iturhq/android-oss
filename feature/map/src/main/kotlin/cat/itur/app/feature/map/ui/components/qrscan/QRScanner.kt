/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui.components.qrscan

import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
fun QRScanner(
    onScanSuccess: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val cameraSession = remember(context, lifecycleOwner) {
        QrCameraSession(
            runtime = CameraXQrCameraRuntime(context),
            lifecycleOwner = lifecycleOwner,
        )
    }

    AndroidView(factory = { previewView }, modifier = modifier.fillMaxSize()) { view ->
        cameraSession.start(view, onScanSuccess)
    }

    DisposableEffect(cameraSession) {
        onDispose(cameraSession::dispose)
    }
}
