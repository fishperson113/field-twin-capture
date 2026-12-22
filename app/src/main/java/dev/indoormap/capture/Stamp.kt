package dev.indoormap.capture

import android.graphics.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.camera.core.CameraEffect
import androidx.camera.effects.OverlayEffect
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object Stamp {
    private val clock = DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm:ss", Locale.US)
    fun time(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = clock.format(Instant.ofEpochMilli(ms).atZone(zone))

    // Draw in upright output coordinates by undoing CameraX's rotation and mirror.
    fun draw(canvas: Canvas, crop: Rect, degrees: Int, mirror: Boolean, timestamp: String, readings: String) {
        val width = if (degrees % 180 == 0) crop.width() else crop.height()
        val height = if (degrees % 180 == 0) crop.height() else crop.width()
        val saved = canvas.save()
        canvas.translate(crop.exactCenterX(), crop.exactCenterY())
        canvas.rotate(-degrees.toFloat())
        if (mirror) canvas.scale(-1f, 1f)
        canvas.translate(-width / 2f, -height / 2f)
        val scale = minOf(width, height) / 360f
        canvas.scale(scale, scale)
        val bottom = height / scale - 12f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 14f
        }
        val labelWidth = paint.measureText(timestamp)
        paint.textSize = 11f
        val w = maxOf(labelWidth, paint.measureText(readings))
        val top = bottom - if (readings.isEmpty()) 30f else 46f
        paint.color = 0x99000000.toInt()
        canvas.drawRoundRect(12f, top, 32f + w, bottom, 7f, 7f, paint)
        paint.color = Color.WHITE
        paint.textSize = 14f
        canvas.drawText(timestamp, 22f, top + 20f, paint)
        paint.textSize = 11f
        if (readings.isNotEmpty()) canvas.drawText(readings, 22f, top + 36f, paint)
        canvas.restoreToCount(saved)
    }

    // Runs on the archive worker after camera resources have been released.
    fun photos(dir: File) {
        val file = File(dir, "photos.json")
        val photos = JSONArray(file.readText())
        for (i in 0 until photos.length()) {
            val p = photos.getJSONObject(i)
            if (!p.has("stamp") || p.optString("quality") == "stamped_jpeg") continue
            val source = File(dir, p.getString("path"))
            val options = BitmapFactory.Options().apply {
                inMutable = true
                val pixels = p.getLong("width") * p.getLong("height")
                val limit = minOf(12_500_000L, Runtime.getRuntime().maxMemory() / 12)
                while (pixels / inSampleSize.coerceAtLeast(1) / inSampleSize.coerceAtLeast(1) > limit)
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
            }
            val bitmap = checkNotNull(BitmapFactory.decodeFile(source.path, options))
            val temp = File(source.path + ".new")
            try {
                val rotation = p.getInt("rotation_degrees")
                draw(Canvas(bitmap), Rect(0, 0, bitmap.width, bitmap.height), rotation, false,
                    p.getString("stamp"), p.optString("readings"))
                temp.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                if (rotation != 0) ExifInterface(temp).apply { resetOrientation(); rotate(rotation); saveAttributes() }
                check(temp.renameTo(source))
                p.put("width", bitmap.width).put("height", bitmap.height).put("quality", "stamped_jpeg")
                    .put("crop_rect", Rect(0, 0, bitmap.width, bitmap.height).flattenToString())
                SessionFiles.write(file, photos)
            } finally { bitmap.recycle(); temp.delete() }
        }
    }
}

internal class VideoStamp(state: () -> RecorderState, onError: (Throwable) -> Unit) : AutoCloseable {
    private val thread = HandlerThread("camera-stamp").apply { start() }
    private var lastSecond = Long.MIN_VALUE
    private var lastReadings = ""
    @Volatile var realtime = false
    val effect = OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, Handler(thread.looper)) { onError(it) }
    init {
        effect.setOnDrawListener { frame ->
            val capture = state()
            if (capture.recording) {
                val now = SystemClock.elapsedRealtimeNanos()
                val ns = if (realtime && frame.timestampNanos in (now - 2_000_000_000L)..now)
                    frame.timestampNanos else now
                val ms = capture.startUtc + (ns - capture.startNs) / 1_000_000L
                // CameraX retains the overlay texture. No canvas lock for unchanged frames.
                if (lastSecond != ms / 1000L || lastReadings != capture.readings) {
                    lastSecond = ms / 1000L
                    lastReadings = capture.readings
                    val canvas = frame.overlayCanvas
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    Stamp.draw(canvas, frame.cropRect, frame.rotationDegrees, frame.isMirroring,
                        Stamp.time(ms), capture.readings)
                }
            }
            true
        }
    }
    override fun close() {
        effect.close()
        thread.quitSafely()
    }
}
