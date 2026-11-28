package com.omnimesh.app.ui.qr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.transport.qr.AnimatedQrTransferController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Built-in Camera2 + ZXing real-time QR code scanner supporting both:
 * 1. [MODE_SINGLE_CONTACT] — imports a single static OmniMesh contact QR code.
 * 2. [MODE_FOUNTAIN_STREAM] — continuously scans rateless LT fountain `OMQR1|...` frames,
 *    shows live frame progress, tolerates dropped frames, and returns reconstructed payload bytes.
 */
public class QrScannerActivity : ComponentActivity() {
    private lateinit var textureView: TextureView
    private lateinit var statusLabel: TextView
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var scanMode: String = MODE_SINGLE_CONTACT
    private var fountainController: AnimatedQrTransferController? = null

    private val deliveredResult = AtomicBoolean(false)
    private val qrReader = QRCodeReader()
    private val decodeHints = mapOf(DecodeHintType.TRY_HARDER to true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finish()
            return
        }
        scanMode = intent.getStringExtra(EXTRA_SCAN_MODE) ?: MODE_SINGLE_CONTACT
        if (scanMode == MODE_FOUNTAIN_STREAM) {
            val crypto = OmniMeshServiceLocator.activeCryptoOrNull
            if (crypto == null) {
                finish()
                return
            }
            fountainController =
                AnimatedQrTransferController(AnimatedQrTransferController.coreFountainDecoderBridge(crypto))
        }
        setContentView(buildScannerLayout())
    }

    override fun onResume() {
        super.onResume()
        startCameraThread()
        if (textureView.isAvailable) {
            openBackCamera(textureView.surfaceTexture)
        } else {
            textureView.surfaceTextureListener = surfaceTextureListener
        }
    }

    override fun onPause() {
        closeCamera()
        stopCameraThread()
        super.onPause()
    }

    private fun buildScannerLayout(): FrameLayout {
        textureView = TextureView(this)
        val root = FrameLayout(this)
        root.addView(textureView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val overlay =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(48, 72, 48, 72)
                setBackgroundColor(OVERLAY_BG_COLOR)
            }
        statusLabel =
            TextView(this).apply {
                text =
                    if (scanMode == MODE_FOUNTAIN_STREAM) {
                        "Point camera at Animated Fountain QR stream (0 frames)"
                    } else {
                        "Point camera at an OmniMesh Contact QR code"
                    }
                setTextColor(TEXT_COLOR_WHITE)
                textSize = TITLE_TEXT_SIZE_SP
                gravity = Gravity.CENTER
            }
        val cancelButton =
            Button(this).apply {
                text = "Cancel"
                setOnClickListener {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        overlay.addView(statusLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        overlay.addView(cancelButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val overlayParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
        root.addView(overlay, overlayParams)
        return root
    }

    private val surfaceTextureListener =
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surface: SurfaceTexture,
                width: Int,
                height: Int,
            ) {
                openBackCamera(surface)
            }

            override fun onSurfaceTextureSizeChanged(
                surface: SurfaceTexture,
                width: Int,
                height: Int,
            ) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }

    private fun startCameraThread() {
        val thread = HandlerThread("OmniMeshQrCamera").apply { start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(THREAD_JOIN_TIMEOUT_MS) }
        cameraThread = null
        cameraHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openBackCamera(surfaceTexture: SurfaceTexture?) {
        val manager = getSystemService(CameraManager::class.java)
        val cameraId = findPreferredCameraId(manager)
        if (surfaceTexture == null || manager == null || cameraId == null) {
            finish()
            return
        }
        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        startPreviewSession(camera, surfaceTexture)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(
                        camera: CameraDevice,
                        error: Int,
                    ) {
                        camera.close()
                        cameraDevice = null
                        runOnUiThread { finish() }
                    }
                },
                cameraHandler,
            )
        }.onFailure { finish() }
    }

    private fun findPreferredCameraId(manager: CameraManager?): String? {
        val ids = manager?.cameraIdList.orEmpty()
        val back =
            ids.firstOrNull { id ->
                manager?.getCameraCharacteristics(id)?.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }
        return back ?: ids.firstOrNull()
    }

    @Suppress("DEPRECATION")
    private fun startPreviewSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
    ) {
        surfaceTexture.setDefaultBufferSize(SCAN_WIDTH, SCAN_HEIGHT)
        val previewSurface = Surface(surfaceTexture)
        val reader =
            ImageReader.newInstance(SCAN_WIDTH, SCAN_HEIGHT, ImageFormat.YUV_420_888, MAX_READER_IMAGES).apply {
                setOnImageAvailableListener({ r -> processNextFrame(r) }, cameraHandler)
            }
        imageReader = reader
        val requestBuilder =
            camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        camera.createCaptureSession(
            listOf(previewSurface, reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    runCatching { session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler) }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { finish() }
                }
            },
            cameraHandler,
        )
    }

    private fun processNextFrame(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        try {
            if (!deliveredResult.get()) {
                val decoded = decodeQrFromYuvImage(image)
                if (decoded != null) {
                    handleDecodedQrText(decoded)
                }
            }
        } finally {
            image.close()
        }
    }

    private fun handleDecodedQrText(decoded: String) {
        val controller = fountainController
        if (scanMode == MODE_FOUNTAIN_STREAM && controller != null) {
            val reconstructed = controller.onScannedQrText(decoded)
            val progress = controller.progress.value
            val pct = (progress.progressFraction * 100).toInt()
            runOnUiThread {
                statusLabel.text =
                    "Fountain QR: ${progress.receivedUniqueFrames}/${progress.minRequiredFrames} frames ($pct%)"
            }
            if (reconstructed != null && deliveredResult.compareAndSet(false, true)) {
                runOnUiThread {
                    val data =
                        Intent()
                            .putExtra(EXTRA_RECONSTRUCTED_BYTES, reconstructed)
                            .putExtra(EXTRA_FOUNTAIN_FRAMES_SCANNED, progress.receivedUniqueFrames)
                    setResult(RESULT_OK, data)
                    finish()
                }
            }
        } else if (deliveredResult.compareAndSet(false, true)) {
            runOnUiThread {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_SCANNED_QR, decoded))
                finish()
            }
        }
    }

    private fun decodeQrFromYuvImage(image: Image): String? {
        val yPlane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val rowStride = yPlane.rowStride
        val buffer = yPlane.buffer
        val raw = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val yBytes = extractTightYPlane(raw, width, height, rowStride)
        return tryDecodeLuminance(yBytes, width, height)
            ?: tryDecodeLuminance(rotateCw90(yBytes, width, height), height, width)
    }

    private fun tryDecodeLuminance(
        yBytes: ByteArray,
        width: Int,
        height: Int,
    ): String? {
        val source = PlanarYUVLuminanceSource(yBytes, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return runCatching {
            qrReader.reset()
            qrReader.decode(bitmap, decodeHints).text
        }.getOrNull()
    }

    private fun extractTightYPlane(
        raw: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
    ): ByteArray {
        val tight = ByteArray(width * height)
        for (row in 0 until height) {
            val srcOffset = row * rowStride
            val copyLen = minOf(width, raw.size - srcOffset)
            if (copyLen > 0) {
                System.arraycopy(raw, srcOffset, tight, row * width, copyLen)
            }
        }
        return tight
    }

    private fun rotateCw90(
        src: ByteArray,
        width: Int,
        height: Int,
    ): ByteArray {
        val dst = ByteArray(src.size)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                dst[x * height + (height - 1 - y)] = src[rowOffset + x]
            }
        }
        return dst
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { imageReader?.close() }
        captureSession = null
        cameraDevice = null
        imageReader = null
    }

    public companion object {
        public const val EXTRA_SCAN_MODE: String = "com.omnimesh.app.EXTRA_SCAN_MODE"
        public const val MODE_SINGLE_CONTACT: String = "single_contact"
        public const val MODE_FOUNTAIN_STREAM: String = "fountain_stream"
        public const val EXTRA_SCANNED_QR: String = "com.omnimesh.app.EXTRA_SCANNED_QR"
        public const val EXTRA_RECONSTRUCTED_BYTES: String = "com.omnimesh.app.EXTRA_RECONSTRUCTED_BYTES"
        public const val EXTRA_FOUNTAIN_FRAMES_SCANNED: String = "com.omnimesh.app.EXTRA_FOUNTAIN_FRAMES_SCANNED"
        private const val SCAN_WIDTH: Int = 640
        private const val SCAN_HEIGHT: Int = 480
        private const val MAX_READER_IMAGES: Int = 2
        private const val THREAD_JOIN_TIMEOUT_MS: Long = 1_000L
        private const val OVERLAY_BG_COLOR: Int = 0xAA000000.toInt()
        private const val TEXT_COLOR_WHITE: Int = 0xFFFFFFFF.toInt()
        private const val TITLE_TEXT_SIZE_SP: Float = 16f
    }
}
