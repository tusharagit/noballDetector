package com.example.noballdetector

import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class BallColorPreset(val label: String) {
    TENNIS("Tennis"),
    RED("Red"),
    WHITE("White")
}

enum class DeliveryVerdict {
    NO_BALL_ON_LINE,
    NO_BALL_BEHIND,
    LEGAL_BALL
}

data class NormalizedPoint(val x: Float, val y: Float)

data class BounceEvent(
    val point: NormalizedPoint,
    val verdict: DeliveryVerdict,
    val timestampMs: Long
)

data class TrackingResult(
    val ballPosition: NormalizedPoint?,
    val bounceEvent: BounceEvent?
)

class BallTracker {
    @Volatile var colorPreset: BallColorPreset = BallColorPreset.TENNIS
    @Volatile var lineX: Float = 0.5f
    @Volatile var bowlerOnLeft: Boolean = true
    @Volatile var lineTolerance: Float = 0.025f

    private var prevLuma: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0

    private val recentPoints = ArrayDeque<Pair<NormalizedPoint, Long>>()
    private var isFalling = false
    private var maxYPoint: NormalizedPoint? = null
    private var lastBounceTimeMs: Long = 0L

    private val cooldownMs = 2000L
    private val motionThreshold = 24
    private val minMovingColorPixels = 18

    fun analyzeFrame(image: ImageProxy): TrackingResult {
        val now = System.currentTimeMillis()
        val width = image.width
        val height = image.height
        val rotation = image.imageInfo.rotationDegrees

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        val step = 3
        val gridW = width / step
        val gridH = height / step
        val currentLuma = ByteArray(gridW * gridH)

        val previous = prevLuma
        val hasPrev = previous != null && prevWidth == gridW && prevHeight == gridH

        var sumX = 0L
        var sumY = 0L
        var matchCount = 0

        val preset = colorPreset

        var gy = 0
        var y = 0
        while (y < height && gy < gridH) {
            val yRowOffset = y * yRowStride
            val uvRowOffset = (y / 2) * uvRowStride

            var gx = 0
            var x = 0
            while (x < width && gx < gridW) {
                val yIdx = yRowOffset + x
                val luma = yBuffer.get(yIdx).toInt() and 0xFF
                val gridIdx = gy * gridW + gx
                currentLuma[gridIdx] = luma.toByte()

                if (hasPrev) {
                    val prevVal = previous!![gridIdx].toInt() and 0xFF
                    if (abs(luma - prevVal) > motionThreshold) {
                        val uvIdx = uvRowOffset + (x / 2) * uvPixelStride
                        val u = (uBuffer.get(uvIdx).toInt() and 0xFF) - 128
                        val v = (vBuffer.get(uvIdx).toInt() and 0xFF) - 128

                        if (matchesBallColor(luma, u, v, preset)) {
                            sumX += x
                            sumY += y
                            matchCount++
                        }
                    }
                }
                x += step
                gx++
            }
            y += step
            gy++
        }

        prevLuma = currentLuma
        prevWidth = gridW
        prevHeight = gridH

        if (matchCount < minMovingColorPixels) {
            // Reset falling state if ball disappears for > 300ms
            val lastTs = recentPoints.lastOrNull()?.second ?: 0L
            if (now - lastTs > 300L) {
                isFalling = false
                maxYPoint = null
                recentPoints.clear()
            }
            return TrackingResult(ballPosition = null, bounceEvent = null)
        }

        val rawNormX = (sumX.toFloat() / matchCount) / width.toFloat()
        val rawNormY = (sumY.toFloat() / matchCount) / height.toFloat()
        val screenPoint = mapToScreenCoordinates(rawNormX, rawNormY, rotation)

        var bounceEvent: BounceEvent? = null

        // Track vertical velocity to detect bounce (Y increases downward in screen coords)
        val prevPoint = recentPoints.lastOrNull()?.first
        recentPoints.addLast(screenPoint to now)
        if (recentPoints.size > 6) recentPoints.removeFirst()

        if (prevPoint != null && (now - lastBounceTimeMs) > cooldownMs) {
            val dy = screenPoint.y - prevPoint.y

            if (dy > 0.012f) {
                // Ball is moving downward toward the pitch
                isFalling = true
                val currentMax = maxYPoint
                if (currentMax == null || screenPoint.y > currentMax.y) {
                    maxYPoint = screenPoint
                }
            } else if (isFalling && dy < -0.010f) {
                // Ball just reversed upward -> bounce detected!
                val landingPoint = maxYPoint ?: prevPoint
                val verdict = evaluateVerdict(landingPoint.x)
                bounceEvent = BounceEvent(landingPoint, verdict, now)

                lastBounceTimeMs = now
                isFalling = false
                maxYPoint = null
                recentPoints.clear()
            }
        }

        return TrackingResult(ballPosition = screenPoint, bounceEvent = bounceEvent)
    }

    private fun evaluateVerdict(bounceX: Float): DeliveryVerdict {
        val lx = lineX
        val tol = lineTolerance

        if (abs(bounceX - lx) <= tol) {
            return DeliveryVerdict.NO_BALL_ON_LINE
        }

        return if (bowlerOnLeft) {
            if (bounceX < lx) DeliveryVerdict.NO_BALL_BEHIND else DeliveryVerdict.LEGAL_BALL
        } else {
            if (bounceX > lx) DeliveryVerdict.NO_BALL_BEHIND else DeliveryVerdict.LEGAL_BALL
        }
    }

    private fun mapToScreenCoordinates(x: Float, y: Float, rotationDegrees: Int): NormalizedPoint {
        return when (rotationDegrees) {
            90 -> NormalizedPoint(1f - y, x)
            180 -> NormalizedPoint(1f - x, 1f - y)
            270 -> NormalizedPoint(y, 1f - x)
            else -> NormalizedPoint(x, y)
        }
    }

    private fun matchesBallColor(y: Int, u: Int, v: Int, preset: BallColorPreset): Boolean {
        val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
        val g = (y - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
        val b = (y + 1.772f * u).toInt().coerceIn(0, 255)

        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f

        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC

        val value = maxC
        val saturation = if (maxC == 0f) 0f else delta / maxC

        val hue = when {
            delta == 0f -> 0f
            maxC == rf -> 60f * (((gf - bf) / delta) % 6f)
            maxC == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        return when (preset) {
            BallColorPreset.TENNIS -> hue in 35f..100f && saturation >= 0.30f && value >= 0.35f
            BallColorPreset.RED -> (hue <= 25f || hue >= 335f) && saturation >= 0.40f && value >= 0.28f
            BallColorPreset.WHITE -> saturation <= 0.22f && value >= 0.72f
        }
    }
}
