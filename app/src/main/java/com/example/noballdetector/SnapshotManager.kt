package com.example.noballdetector

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NoBallSnapshot(
    val bitmap: Bitmap,
    val verdictLabel: String,
    val formattedTime: String,
    val savedToGallery: Boolean
)

object SnapshotManager {
    private val displayTimeFormat = SimpleDateFormat("hh:mm:ss.SSS a  •  dd MMM yyyy", Locale.getDefault())
    private val fileTimeFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    fun createAndSaveNoBallSnapshot(
        context: Context,
        rawBitmap: Bitmap,
        rotationDegrees: Int,
        bounceEvent: BounceEvent,
        lineX: Float,
        lineTolerance: Float
    ): NoBallSnapshot {
        val rotated = rotateBitmap(rawBitmap, rotationDegrees)
        val annotated = rotated.copy(Bitmap.Config.ARGB_8888, true)
        if (rotated !== rawBitmap) rotated.recycle()

        val canvas = Canvas(annotated)
        val w = annotated.width.toFloat()
        val h = annotated.height.toFloat()

        val timeText = displayTimeFormat.format(Date(bounceEvent.timestampMs))
        val verdictText = when (bounceEvent.verdict) {
            DeliveryVerdict.NO_BALL_ON_LINE -> "NO BALL (ON LINE)"
            DeliveryVerdict.NO_BALL_BEHIND -> "NO BALL (SHORT)"
            DeliveryVerdict.LEGAL_BALL -> "LEGAL BALL"
        }

        // Draw tolerance band
        val linePx = lineX * w
        val tolPx = lineTolerance * w
        val tolPaint = Paint().apply {
            color = Color.argb(65, 255, 235, 59)
            style = Paint.Style.FILL
        }
        canvas.drawRect(linePx - tolPx, 0f, linePx + tolPx, h, tolPaint)

        // Draw red dashed No-Ball line
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            strokeWidth = (w * 0.008f).coerceAtLeast(4f)
            style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(20f, 12f), 0f)
        }
        canvas.drawLine(linePx, 0f, linePx, h, linePaint)

        // Draw bounce point marker
        val bx = bounceEvent.point.x * w
        val by = bounceEvent.point.y * h
        val markerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            strokeWidth = (w * 0.01f).coerceAtLeast(5f)
            style = Paint.Style.STROKE
        }
        val markerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 255, 0, 0)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(bx, by, (w * 0.045f).coerceAtLeast(20f), markerRingPaint)
        canvas.drawCircle(bx, by, (w * 0.022f).coerceAtLeast(10f), markerFillPaint)

        // Draw bottom banner with Verdict + Timestamp
        val bannerHeight = (h * 0.13f).coerceAtLeast(90f)
        val bannerPaint = Paint().apply {
            color = Color.argb(200, 180, 20, 20)
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, h - bannerHeight, w, h, bannerPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (h * 0.038f).coerceAtLeast(28f)
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 240, 200)
            textSize = (h * 0.024f).coerceAtLeast(18f)
            textAlign = Paint.Align.CENTER
        }

        canvas.drawText(verdictText, w / 2f, h - bannerHeight * 0.52f, titlePaint)
        canvas.drawText(timeText, w / 2f, h - bannerHeight * 0.18f, timePaint)

        val saved = saveToGallery(context, annotated, bounceEvent.timestampMs)

        return NoBallSnapshot(
            bitmap = annotated,
            verdictLabel = verdictText,
            formattedTime = timeText,
            savedToGallery = saved
        )
    }

    private fun rotateBitmap(source: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return source
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun saveToGallery(context: Context, bitmap: Bitmap, timestampMs: Long): Boolean {
        val fileName = "NoBall_${fileTimeFormat.format(Date(timestampMs))}.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/NoBallDetector")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.cacheDir
                val file = File(dir, fileName)
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
