/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui.components.qrscan

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executor

internal class QrCameraSession(
    private val runtime: QrCameraRuntime,
    private val lifecycleOwner: LifecycleOwner,
) {
    private val providerRequest = runtime.requestProvider()

    fun start(
        previewView: PreviewView,
        onScanSuccess: (String) -> Unit,
    ) {
        val provider = providerRequest.await()
        val camera = runtime.prepare(runtime.mainExecutor, onScanSuccess) { true }
        runtime.bind(provider, lifecycleOwner, camera, previewView)
    }

    fun dispose() = Unit
}

internal interface QrCameraRuntime {
    val mainExecutor: Executor

    fun requestProvider(): QrCameraProviderRequest

    fun prepare(
        analysisExecutor: Executor,
        onScanSuccess: (String) -> Unit,
        isCurrent: () -> Boolean,
    ): QrPreparedCamera

    fun bind(
        provider: QrCameraProvider,
        lifecycleOwner: LifecycleOwner,
        camera: QrPreparedCamera,
        previewView: PreviewView,
    )

    fun unbind(provider: QrCameraProvider, camera: QrPreparedCamera)
}

internal interface QrCameraProviderRequest {
    fun await(): QrCameraProvider

    fun onReady(
        executor: Executor,
        onSuccess: (QrCameraProvider) -> Unit,
        onFailure: (Throwable) -> Unit,
    )
}

internal interface QrCameraProvider

internal interface QrPreparedCamera {
    fun close()
}

internal interface QrFrame {
    fun inputImage(): InputImage?

    fun close()
}

internal interface QrDecoder {
    fun process(
        frame: QrFrame,
        onSuccess: (String?) -> Unit,
        onComplete: () -> Unit,
    )

    fun close()
}

internal class QrFrameAnalyzer(
    private val decoder: QrDecoder,
    private val onScanSuccess: (String) -> Unit,
    private val isCurrent: () -> Boolean,
) {
    fun analyze(frame: QrFrame) {
        if (frame.inputImage() != null) {
            decoder.process(
                frame = frame,
                onSuccess = { code ->
                    code?.let {
                        // Never log the scanned content: a join URL is not guaranteed to be free
                        // of sensitive query data, such as a commercial extension embedding key
                        // material.
                        Log.d("QRScanner", "Found a QR code")
                        onScanSuccess(it)
                    }
                },
                onComplete = frame::close,
            )
        }
    }

    fun close() = decoder.close()
}

internal class CameraXQrCameraRuntime(private val context: Context) : QrCameraRuntime {
    override val mainExecutor: Executor = ContextCompat.getMainExecutor(context)

    override fun requestProvider(): QrCameraProviderRequest {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        return CameraXProviderRequest(providerFuture)
    }

    override fun prepare(
        analysisExecutor: Executor,
        onScanSuccess: (String) -> Unit,
        isCurrent: () -> Boolean,
    ): QrPreparedCamera {
        val scanner = BarcodeScanning.getClient()
        val analyzer = QrFrameAnalyzer(MlKitQrDecoder(scanner, analysisExecutor), onScanSuccess, isCurrent)
        val preview = Preview.Builder().build()
        val analysis = ImageAnalysis.Builder().build().also { useCase ->
            useCase.setAnalyzer(analysisExecutor) { image ->
                analyzer.analyze(CameraXQrFrame(image))
            }
        }
        return CameraXPreparedCamera(preview, analysis, analyzer)
    }

    override fun bind(
        provider: QrCameraProvider,
        lifecycleOwner: LifecycleOwner,
        camera: QrPreparedCamera,
        previewView: PreviewView,
    ) {
        val cameraProvider = (provider as CameraXProvider).delegate
        val prepared = camera as CameraXPreparedCamera
        prepared.preview.surfaceProvider = previewView.surfaceProvider
        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            prepared.preview,
            prepared.analysis,
        )
    }

    override fun unbind(provider: QrCameraProvider, camera: QrPreparedCamera) {
        val cameraProvider = (provider as CameraXProvider).delegate
        val prepared = camera as CameraXPreparedCamera
        cameraProvider.unbind(prepared.preview, prepared.analysis)
    }
}

private class CameraXProviderRequest(
    private val future: ListenableFuture<ProcessCameraProvider>,
) : QrCameraProviderRequest {
    override fun await(): QrCameraProvider = CameraXProvider(future.get())

    override fun onReady(
        executor: Executor,
        onSuccess: (QrCameraProvider) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        future.addListener(
            {
                runCatching { CameraXProvider(future.get()) }
                    .onSuccess(onSuccess)
                    .onFailure(onFailure)
            },
            executor,
        )
    }
}

private class CameraXProvider(val delegate: ProcessCameraProvider) : QrCameraProvider

private class CameraXPreparedCamera(
    val preview: Preview,
    val analysis: ImageAnalysis,
    private val analyzer: QrFrameAnalyzer,
) : QrPreparedCamera {
    override fun close() {
        analysis.clearAnalyzer()
        analyzer.close()
    }
}

@androidx.annotation.OptIn(ExperimentalGetImage::class)
private class CameraXQrFrame(private val image: ImageProxy) : QrFrame {
    private val input by lazy {
        image.image?.let { mediaImage ->
            InputImage.fromMediaImage(mediaImage, image.imageInfo.rotationDegrees)
        }
    }

    override fun inputImage(): InputImage? = input

    override fun close() = image.close()
}

private class MlKitQrDecoder(
    private val scanner: BarcodeScanner,
    private val callbackExecutor: Executor,
) : QrDecoder {
    override fun process(
        frame: QrFrame,
        onSuccess: (String?) -> Unit,
        onComplete: () -> Unit,
    ) {
        scanner.process(requireNotNull(frame.inputImage()))
            .addOnSuccessListener(callbackExecutor) { barcodes ->
                onSuccess(barcodes.firstOrNull()?.rawValue)
            }
            .addOnCompleteListener(callbackExecutor) { onComplete() }
    }

    override fun close() = scanner.close()
}
