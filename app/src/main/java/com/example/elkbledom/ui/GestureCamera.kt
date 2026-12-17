package com.example.elkbledom.ui

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import android.util.Size
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mediapipe.framework.image.MediaImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

data class HandControlSample(
    val brightness: Int,
    val hue: Float,
    val handOpen: Float,
    val horizontal: Float,
)

@Composable
fun GestureControlCard(vm: MainViewModel) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(false) }
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) cameraError = "Camera permission is required for hand tracking."
    }

    GestureSectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Hand gesture control", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Move your hand vertically to change colour. Open or close your hand to control brightness.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (enabled) {
                OutlinedButton(onClick = { enabled = false }) { Text("Stop") }
            } else {
                Button(onClick = {
                    if (granted) enabled = true else permissionLauncher.launch(Manifest.permission.CAMERA)
                }) { Text("Start") }
            }
        }
        AnimatedVisibility(visible = enabled && granted) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HandCameraPreview(
                    onSample = { vm.onHandGesture(it) },
                    onError = { cameraError = it; enabled = false },
                )
                Text(
                    "Hand open = brighter • Closed fist = 0% brightness • Move up/down = colour shift",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        cameraError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalGetImage::class)
@androidx.annotation.OptIn(markerClass = [ExperimentalGetImage::class])
@SuppressLint("MissingPermission") // The preview is only composed after the explicit CAMERA permission result.
@Composable
private fun HandCameraPreview(
    onSample: (HandControlSample) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }

    AndroidView(
        factory = { previewView },
        modifier = Modifier.fillMaxWidth().height(220.dp).padding(top = 8.dp),
    )

    DisposableEffect(previewView, lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        var cameraProvider: ProcessCameraProvider? = null
        var landmarker: HandLandmarker? = null
        var lastX = 0f
        var lastEmit = 0L
        try {
            val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .build()
            landmarker = HandLandmarker.createFromOptions(context, options)
        } catch (e: Exception) {
            onError("Hand tracking could not start: ${e.localizedMessage ?: "model unavailable"}")
        }

        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    // MediaPipe's MediaImageBuilder requires an RGBA_8888 Android Image.
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    // A small frame is much faster on entry-level phones; latest-only avoids queue lag.
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    var mpImage: com.google.mediapipe.framework.image.MPImage? = null
                    try {
                        val now = SystemClock.uptimeMillis()
                        // Cap inference to ~10 fps; camera preview remains smooth independently.
                        if (now - lastEmit < 100L) return@setAnalyzer
                        val detector = landmarker
                        val mediaImage = proxy.image
                        if (detector != null && mediaImage != null) {
                            mpImage = MediaImageBuilder(mediaImage).build()
                            val processing = ImageProcessingOptions.builder()
                                .setRotationDegrees(proxy.imageInfo.rotationDegrees)
                                .build()
                            val result = detector.detectForVideo(mpImage, processing, now)
                            val points = result.landmarks().firstOrNull()
                            if (points != null && points.size >= 21) {
                                fun distance(a: Int, b: Int): Float {
                                    val dx = points[a].x() - points[b].x()
                                    val dy = points[a].y() - points[b].y()
                                    return sqrt(dx * dx + dy * dy)
                                }
                                val palm = distance(5, 17).coerceAtLeast(0.01f)
                                val openness = (distance(8, 0) + distance(12, 0) + distance(16, 0) + distance(20, 0)) / (4f * palm)
                                val open = ((openness - 1.05f) / 1.25f).coerceIn(0f, 1f)
                                val wrist = points[0]
                                lastEmit = now
                                lastX = wrist.x()
                                onSample(
                                    HandControlSample(
                                        brightness = (open * 100f).toInt(),
                                        hue = ((1f - wrist.y()).coerceIn(0f, 1f) * 360f) % 360f,
                                        handOpen = open,
                                        horizontal = lastX,
                                    )
                                )
                            }
                        }
                    } catch (e: Exception) {
                        onError("Hand tracking paused: ${e.localizedMessage ?: "camera frame error"}")
                    } finally {
                        try { mpImage?.close() } catch (_: Exception) { }
                        proxy.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
            } catch (e: Exception) {
                onError("Camera unavailable: ${e.localizedMessage ?: "unable to open camera"}")
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            try { cameraProvider?.unbindAll() } catch (_: Exception) { }
            try { landmarker?.close() } catch (_: Exception) { }
            executor.shutdown()
        }
    }
}

@Composable
internal fun GestureSectionCard(content: @Composable () -> Unit) {
    androidx.compose.material3.Card(
        modifier = Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
        shape = RoundedCornerShape(24.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}
