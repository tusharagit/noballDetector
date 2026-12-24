package com.example.noballdetector

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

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

    // Keep tracker config in sync with UI
    LaunchedEffect(lineX, bowlerOnLeft, selectedColor) {
        tracker.lineX = lineX
        tracker.bowlerOnLeft = bowlerOnLeft
        tracker.colorPreset = selectedColor
    }

    // Clear bounce banner after 2.5 seconds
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

        val preview = Preview.Builder().build().apply {
            surfaceProvider = view.surfaceProvider
        }

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .apply {
                setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        val result = tracker.analyzeFrame(imageProxy)
                        liveBallPoint = result.ballPosition
                        val bounce = result.bounceEvent
                        if (bounce != null) {
                            lastBounce = bounce
                            if (bounce.verdict != DeliveryVerdict.LEGAL_BALL) {
                                soundAlert.playNoBallBeep()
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

            // Shaded No-Ball Zone (Bowler's side)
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

            // On-line tolerance band
            drawRect(
                color = Color.Yellow.copy(alpha = 0.22f),
                topLeft = Offset(linePx - tolPx, 0f),
                size = Size(tolPx * 2f, size.height)
            )

            // Main Draggable No-Ball Line
            drawLine(
                color = Color.Red,
                start = Offset(linePx, 0f),
                end = Offset(linePx, size.height),
                strokeWidth = 6f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(20f, 12f), 0f)
            )

            // Live Ball Position
            liveBallPoint?.let { pt ->
                drawCircle(
                    color = Color.Yellow,
                    radius = 22f,
                    center = Offset(pt.x * size.width, pt.y * size.height),
                    style = Stroke(width = 6f)
                )
            }

            // Last Bounce Landing Marker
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

        // Top Verdict / Instruction Banner
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 44.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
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
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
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
            // Ball Color Presets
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

            // Bowler Side Toggle + Test Beep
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
    }
}
