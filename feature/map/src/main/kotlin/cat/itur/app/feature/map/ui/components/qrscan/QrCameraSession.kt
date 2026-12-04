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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class QrCameraSession(
    private val runtime: QrCameraRuntime,
    private val lifecycleOwner: LifecycleOwner,
    private val analysisExecutor: ExecutorService = newQrAnalysisExecutor(),
) {
    private val lock = Any()
    private val providerRequest = runtime.requestProvider()
    private var generation = 0L
    private var started = false
    private var disposed = false
    private var bound = false
    private var provider: QrCameraProvider? = null
    private var camera: QrPreparedCamera? = null
    private var pendingCamera: QrPreparedCamera? = null
    private var previewView: PreviewView? = null
    private var onScanSuccess: (String) -> Unit = {}

    fun start(
        previewView: PreviewView,
        onScanSuccess: (String) -> Unit,
    ) {
        val activeGeneration = synchronized(lock) {
            if (disposed) return
            this.onScanSuccess = onScanSuccess
            if (started) return
            started = true
            this.previewView = previewView
            ++generation
        }
        providerRequest.onReady(
            executor = runtime.mainExecutor,
            onSuccess = { acceptProvider(activeGeneration, it) },
            onFailure = { fail(activeGeneration, "Unable to acquire the QR camera provider", it) },
        )
        analysisExecutor.execute {
            val prepared = runCatching {
                runtime.prepare(
                    analysisExecutor = analysisExecutor,
                    onScanSuccess = { code -> deliver(activeGeneration, code) },
                    isCurrent = { isCurrent(activeGeneration) },
                )
            }.getOrElse { error ->
                runtime.mainExecutor.execute {
                    fail(activeGeneration, "Unable to prepare the QR camera", error)
                }
                return@execute
            }
            val stale = synchronized(lock) {
                if (isCurrentLocked(activeGeneration)) {
                    pendingCamera = prepared
                    false
                } else {
                    true
                }
            }
            if (stale) {
                prepared.close(analysisExecutor::shutdown)
            } else {
                runtime.mainExecutor.execute { acceptPrepared(activeGeneration, prepared) }
            }
        }
    }

    fun dispose() {
        val cleanup = synchronized(lock) {
            if (disposed) return
            disposed = true
            generation++
            val result = Cleanup(provider, camera ?: pendingCamera, bound)
            provider = null
            camera = null
            pendingCamera = null
            bound = false
            result
        }
        if (cleanup.bound && cleanup.provider != null && cleanup.camera != null) {
            runtime.unbind(cleanup.provider, cleanup.camera)
        }
        cleanup.camera?.let { prepared ->
            analysisExecutor.execute { prepared.close(analysisExecutor::shutdown) }
        } ?: analysisExecutor.shutdown()
    }

    private fun acceptProvider(activeGeneration: Long, acquired: QrCameraProvider) {
        synchronized(lock) {
            if (!isCurrentLocked(activeGeneration)) return
            provider = acquired
        }
        bindIfReady(activeGeneration)
    }

    private fun acceptPrepared(activeGeneration: Long, prepared: QrPreparedCamera) {
        synchronized(lock) {
            if (!isCurrentLocked(activeGeneration) || pendingCamera !== prepared) return
            pendingCamera = null
            camera = prepared
        }
        bindIfReady(activeGeneration)
    }

    private fun bindIfReady(activeGeneration: Long) {
        val binding = synchronized(lock) {
            val acquired = provider
            val prepared = camera
            val view = previewView
            val dependenciesReady = acquired != null && prepared != null && view != null
            if (isCurrentLocked(activeGeneration) && !bound && dependenciesReady) {
                bound = true
                Binding(acquired, prepared, view)
            } else {
                null
            }
        } ?: return
        runCatching {
            runtime.bind(binding.provider, lifecycleOwner, binding.camera, binding.previewView)
        }.onFailure {
            synchronized(lock) { bound = false }
            fail(activeGeneration, "Unable to bind the QR camera", it)
        }
    }

    private fun deliver(activeGeneration: Long, code: String) {
        if (!isCurrent(activeGeneration)) return
        runtime.mainExecutor.execute {
            val callback = synchronized(lock) {
                if (!isCurrentLocked(activeGeneration)) return@execute
                onScanSuccess
            }
            callback(code)
        }
    }

    private fun fail(activeGeneration: Long, message: String, error: Throwable) {
        if (!isCurrent(activeGeneration)) return
        Log.e("QRScanner", message, error)
        dispose()
    }

    private fun isCurrent(activeGeneration: Long): Boolean = synchronized(lock) {
        isCurrentLocked(activeGeneration)
    }

    private fun isCurrentLocked(activeGeneration: Long): Boolean {
        val active = started && !disposed
        return active && generation == activeGeneration
    }

    private data class Binding(
        val provider: QrCameraProvider,
        val camera: QrPreparedCamera,
        val previewView: PreviewView,
    )

    private data class Cleanup(
        val provider: QrCameraProvider?,
        val camera: QrPreparedCamera?,
        val bound: Boolean,
    )

    companion object {
        private fun newQrAnalysisExecutor(): ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "itur-qr-analysis").apply { isDaemon = true }
        }
    }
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
    fun stopAnalysis()

    fun close(onClosed: () -> Unit)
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
    private val lock = Any()
    private var inFlight = 0
    private var closing = false
    private var closed = false
    private val closeCallbacks = mutableListOf<() -> Unit>()

    @Suppress("TooGenericExceptionCaught")
    fun analyze(frame: QrFrame) {
        val closeOnce = AtomicBoolean()
        fun closeFrame() {
            if (closeOnce.compareAndSet(false, true)) frame.close()
        }
        if (frame.inputImage() == null) {
            closeFrame()
            return
        }
        val accepted = synchronized(lock) {
            if (closing) {
                false
            } else {
                inFlight++
                true
            }
        }
        if (!accepted) {
            closeFrame()
            return
        }
        try {
            decoder.process(
                frame = frame,
                onSuccess = { code ->
                    if (code != null && isCurrent()) {
                        // Never log the scanned content: a join URL is not guaranteed to be free
                        // of sensitive query data, such as a commercial extension embedding key
                        // material.
                        Log.d("QRScanner", "Found a QR code")
                        onScanSuccess(code)
                    }
                },
                onComplete = {
                    if (closeOnce.compareAndSet(false, true)) {
                        frame.close()
                        completeFrame()
                    }
                },
            )
        } catch (error: RuntimeException) {
            if (closeOnce.compareAndSet(false, true)) {
                frame.close()
                completeFrame()
            }
            throw error
        }
    }

    fun close(onClosed: () -> Unit) {
        val closeNow = synchronized(lock) {
            closeCallbacks += onClosed
            closing = true
            inFlight == 0 && !closed
        }
        if (closeNow) closeDecoder()
    }

    private fun completeFrame() {
        val closeNow = synchronized(lock) {
            inFlight--
            closing && inFlight == 0 && !closed
        }
        if (closeNow) closeDecoder()
    }

    private fun closeDecoder() {
        val callbacks = synchronized(lock) {
            if (closed) return
            closed = true
            val callbacks = closeCallbacks.toList()
            closeCallbacks.clear()
            callbacks
        }
        decoder.close()
        callbacks.forEach { it() }
    }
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
        prepared.stopAnalysis()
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
    override fun stopAnalysis() {
        analysis.clearAnalyzer()
    }

    override fun close(onClosed: () -> Unit) = analyzer.close(onClosed)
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
