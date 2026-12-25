package com.example.noballdetector

import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.hypot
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

    // Pre-allocated buffers for fast, zero-GC blob detection at 60 FPS
    private var matchMask = BooleanArray(0)
    private var visited = BooleanArray(0)
    private var bfsQueue = IntArray(0)

    private val recentPoints = ArrayDeque<Pair<NormalizedPoint, Long>>()
    private var isFalling = false
    private var maxYPoint: NormalizedPoint? = null
    private var lastBounceTimeMs: Long = 0L

    private val cooldownMs = 2000L
    private val motionThreshold = 22

    // Ball shape & size thresholds (in downsampled grid pixels, step = 3)
    private val minBlobPixels = 8
    private val maxBlobPixels = 450
    private val minAspectRatio = 0.52f   // 1.0 = perfect square/circle (allows slight motion blur)
    private val minFillRatio = 0.42f     // Circle fills ~0.785 of its bounding box
    private val maxFillRatio = 0.95f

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
        val gridSize = gridW * gridH

        if (matchMask.size != gridSize) {
            matchMask = BooleanArray(gridSize)
            visited = BooleanArray(gridSize)
            bfsQueue = IntArray(gridSize)
        } else {
            matchMask.fill(false)
            visited.fill(false)
        }

        val currentLuma = ByteArray(gridSize)
        val previous = prevLuma
        val hasPrev = previous != null && prevWidth == gridW && prevHeight == gridH
        val preset = colorPreset

        var anyMatch = false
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
                            matchMask[gridIdx] = true
                            anyMatch = true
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

        if (!anyMatch) {
            resetIfStale(now)
            return TrackingResult(ballPosition = null, bounceEvent = null)
        }

        val lastEntry = recentPoints.lastOrNull()
        val lastPoint = if (lastEntry != null && (now - lastEntry.second) < 180L) lastEntry.first else null

        val bestBall = findBestBallBlob(gridW, gridH, rotation, lastPoint)
        if (bestBall == null) {
            resetIfStale(now)
            return TrackingResult(ballPosition = null, bounceEvent = null)
        }

        var bounceEvent: BounceEvent? = null
        val prevPoint = recentPoints.lastOrNull()?.first
        recentPoints.addLast(bestBall to now)
        if (recentPoints.size > 8) recentPoints.removeFirst()

        if (prevPoint != null && (now - lastBounceTimeMs) > cooldownMs) {
            val dy = bestBall.y - prevPoint.y

            if (dy > 0.007f) {
                isFalling = true
                val currentMax = maxYPoint
                if (currentMax == null || bestBall.y > currentMax.y) {
                    maxYPoint = bestBall
                }
            } else if (isFalling && dy < -0.006f) {
                val landingPoint = maxYPoint ?: prevPoint
                val verdict = evaluateVerdict(landingPoint.x)
                bounceEvent = BounceEvent(landingPoint, verdict, now)

                lastBounceTimeMs = now
                isFalling = false
                maxYPoint = null
                recentPoints.clear()
            }
        }

        return TrackingResult(ballPosition = bestBall, bounceEvent = bounceEvent)
    }

    private fun findBestBallBlob(
        gridW: Int,
        gridH: Int,
        rotation: Int,
        lastPoint: NormalizedPoint?
    ): NormalizedPoint? {
        var bestPoint: NormalizedPoint? = null
        var bestScore = Float.NEGATIVE_INFINITY

        val gridSize = gridW * gridH
        for (idx in 0 until gridSize) {
            if (!matchMask[idx] || visited[idx]) continue

            // BFS flood-fill to extract one connected object
            var head = 0
            var tail = 0
            bfsQueue[tail++] = idx
            visited[idx] = true

            var count = 0
            var sumX = 0L
            var sumY = 0L
            var minX = gridW
            var maxX = 0
            var minY = gridH
            var maxY = 0

            while (head < tail) {
                val curr = bfsQueue[head++]
                val cx = curr % gridW
                val cy = curr / gridW

                count++
                sumX += cx
                sumY += cy
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                // 4-connected neighbors
                if (cx > 0) {
                    val n = curr - 1
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cx + 1 < gridW) {
                    val n = curr + 1
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cy > 0) {
                    val n = curr - gridW
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cy + 1 < gridH) {
                    val n = curr + gridW
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
            }

            // 1. Size check (reject tiny noise and huge body/shirt blobs)
            if (count < minBlobPixels || count > maxBlobPixels) continue

            val bw = (maxX - minX + 1)
            val bh = (maxY - minY + 1)

            // 2. Aspect ratio check (reject long/thin shapes like arms or lines)
            val aspectRatio = min(bw, bh).toFloat() / max(bw, bh).toFloat()
            if (aspectRatio < minAspectRatio) continue

            // 3. Circularity / Fill ratio check (circle fills ~0.785 of bounding box)
            val fillRatio = count.toFloat() / (bw * bh).toFloat()
            if (fillRatio < minFillRatio || fillRatio > maxFillRatio) continue

            val normX = (sumX.toFloat() / count) / gridW.toFloat()
            val normY = (sumY.toFloat() / count) / gridH.toFloat()
            val candidate = mapToScreenCoordinates(normX, normY, rotation)

            // Score: closer to a perfect circle + closer to previous ball position
            val circularityScore = 1f - abs(fillRatio - 0.785f)
            val shapeScore = aspectRatio + circularityScore
            val proximityBonus = if (lastPoint != null) {
                val dist = hypot(candidate.x - lastPoint.x, candidate.y - lastPoint.y)
                (1f - dist).coerceAtLeast(0f) * 1.5f
            } else {
                0f
            }

            val totalScore = shapeScore + proximityBonus
            if (totalScore > bestScore) {
                bestScore = totalScore
                bestPoint = candidate
            }
        }

        return bestPoint
    }

    private fun resetIfStale(now: Long) {
        val lastTs = recentPoints.lastOrNull()?.second ?: 0L
        if (now - lastTs > 250L) {
            isFalling = false
            maxYPoint = null
            recentPoints.clear()
        }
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