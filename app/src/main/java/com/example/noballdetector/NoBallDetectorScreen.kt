package com.example.noballdetector

import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun NoBallDetectorScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val tracker = remember { BallTracker() }
    val soundAlert = remember { SoundAlert() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var lineX by remember { mutableFloatStateOf(0.5f) }
    var bowlerOnLeft by remember { mutableStateOf(true) }
    var selectedColor by remember { mutableStateOf(BallColorPreset.TENNIS) }

    var liveBallPoint by remember { mutableStateOf<NormalizedPoint?>(null) }
    var lastBounce by remember { mutableStateOf<BounceEvent?>(null) }
    var liveFps by remember { mutableIntStateOf(0) }

    var latestSnapshot by remember { mutableStateOf<NoBallSnapshot?>(null) }
    var showFullSnapshot by remember { mutableStateOf(false) }

    LaunchedEffect(lineX, bowlerOnLeft, selectedColor) {
        tracker.lineX = lineX
        tracker.bowlerOnLeft = bowlerOnLeft
        tracker.colorPreset = selectedColor
    }

    LaunchedEffect(lastBounce) {
        if (lastBounce != null) {
            delay(2500L)
            lastBounce = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            soundAlert.release()
            analysisExecutor.shutdown()
        }
    }

    LaunchedEffect(previewView) {
        val view = previewView ?: return@LaunchedEffect
        val cameraProvider = ProcessCameraProvider.awaitInstance(context)
        val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

        // Lock strict 60 FPS on both Preview and ImageAnalysis via Camera2Interop
        val targetFpsRange = Range(60, 60)

        val previewBuilder = Preview.Builder()
        Camera2Interop.Extender(previewBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
        val preview = previewBuilder.build().apply {
            surfaceProvider = view.surfaceProvider
        }

        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        Camera2Interop.Extender(analysisBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)

        var frameCounter = 0
        var fpsWindowStart = System.currentTimeMillis()

        val analysis = analysisBuilder.build().apply {
            setAnalyzer(analysisExecutor) { imageProxy ->
                try {
                    // Measure live FPS
                    frameCounter++
                    val now = System.currentTimeMillis()
                    if (now - fpsWindowStart >= 1000L) {
                        liveFps = frameCounter
                        frameCounter = 0
                        fpsWindowStart = now
                    }

                    val result = tracker.analyzeFrame(imageProxy)
                    liveBallPoint = result.ballPosition

                    val bounce = result.bounceEvent
                    if (bounce != null) {
                        lastBounce = bounce
                        if (bounce.verdict != DeliveryVerdict.LEGAL_BALL) {
                            soundAlert.playNoBallBeep()

                            // Capture & save annotated snapshot of the No-Ball frame with timestamp
                            val rawBitmap = imageProxy.toBitmap()
                            val snapshot = SnapshotManager.createAndSaveNoBallSnapshot(
                                context = context,
                                rawBitmap = rawBitmap,
                                rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                                bounceEvent = bounce,
                                lineX = tracker.lineX,
                                lineTolerance = tracker.lineTolerance
                            )
                            latestSnapshot = snapshot
                        }
                    }
                } finally {
                    imageProxy.close()
                }
            }
        }

        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, analysis)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Camera Preview
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    previewView = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Interactive No-Ball Line & Tracking Overlay
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, dragAmount ->
                        change.consume()
                        val deltaNorm = dragAmount / size.width.toFloat()
                        lineX = (lineX + deltaNorm).coerceIn(0.1f, 0.9f)
                    }
                }
        ) {
            val linePx = lineX * size.width
            val tolPx = tracker.lineTolerance * size.width

            if (bowlerOnLeft) {
                drawRect(
                    color = Color.Red.copy(alpha = 0.16f),
                    topLeft = Offset.Zero,
                    size = Size(linePx + tolPx, size.height)
                )
            } else {
                drawRect(
                    color = Color.Red.copy(alpha = 0.16f),
                    topLeft = Offset(linePx - tolPx, 0f),
                    size = Size(size.width - (linePx - tolPx), size.height)
                )
            }

            drawRect(
                color = Color.Yellow.copy(alpha = 0.22f),
                topLeft = Offset(linePx - tolPx, 0f),
                size = Size(tolPx * 2f, size.height)
            )

            drawLine(
                color = Color.Red,
                start = Offset(linePx, 0f),
                end = Offset(linePx, size.height),
                strokeWidth = 6f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(20f, 12f), 0f)
            )

            liveBallPoint?.let { pt ->
                drawCircle(
                    color = Color.Yellow,
                    radius = 22f,
                    center = Offset(pt.x * size.width, pt.y * size.height),
                    style = Stroke(width = 6f)
                )
            }

            lastBounce?.let { bounce ->
                val isNoBall = bounce.verdict != DeliveryVerdict.LEGAL_BALL
                val markerColor = if (isNoBall) Color.Red else Color(0xFF22C55E)
                val center = Offset(bounce.point.x * size.width, bounce.point.y * size.height)
                drawCircle(
                    color = markerColor,
                    radius = 34f,
                    center = center,
                    style = Stroke(width = 8f)
                )
                drawCircle(
                    color = markerColor.copy(alpha = 0.45f),
                    radius = 18f,
                    center = center
                )
            }
        }

        // Top Bar: Live FPS Badge + Verdict Banner
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 40.dp, start = 14.dp, end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val fpsColor = if (liveFps >= 55) Color(0xFF16A34A) else Color(0xFFD97706)
                Surface(
                    color = fpsColor.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "LIVE: $liveFps FPS (Target 60)",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                // Latest No-Ball Snapshot Thumbnail (tap to inspect)
                latestSnapshot?.let { snap ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.78f))
                            .border(2.dp, Color.Red, RoundedCornerShape(8.dp))
                            .clickable { showFullSnapshot = true }
                            .padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Image(
                            bitmap = snap.bitmap.asImageBitmap(),
                            contentDescription = "Last No-Ball Snapshot",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(4.dp))
                        )
                        Column {
                            Text(
                                text = "Last No-Ball",
                                color = Color(0xFFFCA5A5),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Tap to view",
                                color = Color.White,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            val bounce = lastBounce
            if (bounce != null) {
                val (label, bgColor) = when (bounce.verdict) {
                    DeliveryVerdict.NO_BALL_ON_LINE -> "NO BALL (ON LINE)" to Color(0xFFDC2626)
                    DeliveryVerdict.NO_BALL_BEHIND -> "NO BALL (SHORT)" to Color(0xFFDC2626)
                    DeliveryVerdict.LEGAL_BALL -> "LEGAL BALL" to Color(0xFF16A34A)
                }
                Surface(
                    color = bgColor,
                    shape = RoundedCornerShape(12.dp),
                    shadowElevation = 6.dp
                ) {
                    Text(
                        text = label,
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp)
                    )
                }
            } else {
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Drag red line onto pitch no-ball line • Keep phone steady",
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // Bottom Controls
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.72f))
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Ball:", color = Color.LightGray, fontSize = 13.sp)
                BallColorPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = selectedColor == preset,
                        onClick = { selectedColor = preset },
                        label = { Text(preset.label) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { bowlerOnLeft = !bowlerOnLeft },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF334155))
                ) {
                    Text(if (bowlerOnLeft) "Bowler: LEFT (Red)" else "Bowler: RIGHT (Red)")
                }

                OutlinedButton(onClick = { soundAlert.playNoBallBeep() }) {
                    Text("Test Beep", color = Color.White)
                }
            }
        }

        // Full-Screen Snapshot Review Overlay
        val snap = latestSnapshot
        if (showFullSnapshot && snap != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .padding(16.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = snap.verdictLabel,
                            color = Color(0xFFF87171),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = snap.formattedTime,
                            color = Color.LightGray,
                            fontSize = 13.sp
                        )
                        if (snap.savedToGallery) {
                            Text(
                                text = "Saved to Gallery → Pictures/NoBallDetector",
                                color = Color(0xFF4ADE80),
                                fontSize = 12.sp
                            )
                        }
                    }

                    Image(
                        bitmap = snap.bitmap.asImageBitmap(),
                        contentDescription = "No-Ball Snapshot",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(vertical = 12.dp)
                    )

                    Button(
                        onClick = { showFullSnapshot = false },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Close & Resume")
                    }
                }
            }
        }
    }
}
