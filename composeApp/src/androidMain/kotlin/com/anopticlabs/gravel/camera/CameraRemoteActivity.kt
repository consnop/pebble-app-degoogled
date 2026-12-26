package com.anopticlabs.gravel.camera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import co.touchlab.kermit.Logger
import coredevices.coreapp.shared.R
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * The camera remote's phone side: shown while the watch app runs, over the lock screen too, like a
 * camera opened from the lock screen. It has no viewfinder; the watch shows the preview. It takes
 * photos into DCIM/Camera when the watch says, and finishes when the watch app closes.
 */
class CameraRemoteActivity : ComponentActivity() {
    private val remote: CameraRemote by inject()

    private lateinit var analysisExecutor: ExecutorService
    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var frontCamera = false
    private var cameraBound = false
    private var timedShot: Job? = null

    // Written on the main thread, read by the analyzer thread.
    @Volatile
    private var session: CameraRemoteSession? = null

    @Volatile
    private var mirror = false

    // Plane copies, reused from frame to frame; only the analysis thread touches them.
    private var yBuffer = ByteArray(0)
    private var uBuffer = ByteArray(0)
    private var vBuffer = ByteArray(0)

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else session?.report(CameraRemoteStatus.NO_PERMISSION)
    }

    // The photo and the watch's preview turn with the phone; the screen itself may not.
    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val rotation = when (degrees) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rotation
                imageAnalysis?.targetRotation = rotation
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(
            TextView(this).apply {
                setText(R.string.camera_remote_screen)
                gravity = Gravity.CENTER
                textSize = 18f
                val padding = (24 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
            },
        )
        analysisExecutor = Executors.newSingleThreadExecutor()

        lifecycleScope.launch {
            remote.session.collectLatest { current ->
                session = current
                if (current == null) {
                    finish()
                    return@collectLatest
                }
                if (cameraBound) current.report(CameraRemoteStatus.READY)
                for (command in current.commands) handle(command, current)
            }
        }

        startOrAskForCamera()
        // The watch asking again reaches this instance: after a denied permission, ask once more.
        addOnNewIntentListener { if (!cameraBound) startOrAskForCamera() }
    }

    private fun startOrAskForCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
        // Bound use cases restart with the lifecycle.
        if (cameraBound) session?.report(CameraRemoteStatus.READY)
    }

    override fun onStop() {
        orientation.disable()
        timedShot?.cancel()
        session?.report(CameraRemoteStatus.CLOSED)
        super.onStop()
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    private fun startCamera() {
        lifecycleScope.launch {
            try {
                provider = ProcessCameraProvider.awaitInstance(this@CameraRemoteActivity)
                bind()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(e) { "the camera could not be started" }
                cameraBound = false
                session?.report(CameraRemoteStatus.OPEN_FAILED)
            }
        }
    }

    private fun bind() {
        val provider = provider ?: return
        val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!provider.hasCamera(selector)) {
            logger.w { "no ${if (frontCamera) "front" else "rear"} camera" }
            frontCamera = !frontCamera
            if (!provider.hasCamera(if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA)) {
                session?.report(CameraRemoteStatus.OPEN_FAILED)
                return
            }
            return bind()
        }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build(),
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor) { image -> image.use(::analyze) }
        provider.unbindAll()
        provider.bindToLifecycle(this, selector, capture, analysis)
        imageCapture = capture
        imageAnalysis = analysis
        mirror = frontCamera
        cameraBound = true
        session?.report(CameraRemoteStatus.READY)
    }

    // On the analysis thread. Frames the watch has no room for are dropped unencoded.
    private fun analyze(image: ImageProxy) {
        val current = session ?: return
        if (!current.wantsFrame()) return
        val format = current.format
        val planes = image.planes
        yBuffer = copyPlane(planes[0].buffer, yBuffer)
        val yuv = if (format == FORMAT_COLOUR) {
            uBuffer = copyPlane(planes[1].buffer, uBuffer)
            vBuffer = copyPlane(planes[2].buffer, vBuffer)
            YuvImage(
                image.width, image.height, yBuffer, planes[0].rowStride,
                uBuffer, vBuffer, planes[1].rowStride, planes[1].pixelStride,
            )
        } else {
            YuvImage(image.width, image.height, yBuffer, planes[0].rowStride)
        }
        current.offerFrame(encodePreview(yuv, image.imageInfo.rotationDegrees, mirror, format))
    }

    // YUV_420_888 gives U and V the same row and pixel strides, which YuvImage relies on.
    private fun copyPlane(buffer: ByteBuffer, reuse: ByteArray): ByteArray {
        val size = buffer.remaining()
        val out = if (reuse.size >= size) reuse else ByteArray(size)
        buffer.get(out, 0, size)
        return out
    }

    private fun handle(command: CameraCommand, current: CameraRemoteSession) {
        when (command) {
            is CameraCommand.Shutter -> {
                timedShot?.cancel()
                timedShot = lifecycleScope.launch {
                    delay(command.delaySeconds * 1000L)
                    takePhoto(current)
                }
            }
            CameraCommand.Cancel -> timedShot?.cancel()
            CameraCommand.Flip -> {
                if (!cameraBound) return
                frontCamera = !frontCamera
                try {
                    bind()
                } catch (e: Exception) {
                    logger.w(e) { "the other camera could not be started" }
                    current.report(CameraRemoteStatus.OPEN_FAILED)
                }
            }
        }
    }

    private fun takePhoto(current: CameraRemoteSession) {
        val capture = imageCapture
        if (capture == null) {
            current.report(CameraRemoteStatus.FAILED)
            return
        }
        current.report(CameraRemoteStatus.CAPTURING)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            // Below Android 10 MediaStore needs the storage permission Gravel does not hold, so the save fails and is reported.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
        }
        val options = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    current.report(CameraRemoteStatus.SAVED)
                    current.report(stateAfterPhoto())
                }

                override fun onError(exception: ImageCaptureException) {
                    logger.w(exception) { "the photo was not saved" }
                    current.report(CameraRemoteStatus.FAILED)
                    current.report(stateAfterPhoto())
                }
            },
        )
    }

    // A photo can finish after the screen was left, which has already told the watch so.
    private fun stateAfterPhoto() =
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) CameraRemoteStatus.READY else CameraRemoteStatus.CLOSED

    private companion object {
        val logger = Logger.withTag("CameraRemoteActivity")
    }
}
