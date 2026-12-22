package dev.indoormap.capture

import android.content.Context
import android.hardware.*
import android.os.*
import androidx.camera.core.ImageProxy
import androidx.camera.video.AudioStats
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.time.Instant
import java.util.UUID

class AndroidCaptureRepository(context: Context) : SensorEventListener {
    private val app = context.applicationContext
    val gallery = PhoneGallery(app)
    val archives = ArchiveStore(app, gallery)
    private val manager = app.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val base = File(app.filesDir, "sessions").also { it.mkdirs() }
    private val guard = Any()
    private val thread = HandlerThread("field-imu").also { it.start() }
    private val handler = Handler(thread.looper)
    private val mutable = MutableStateFlow(RecorderState())
    val state = mutable.asStateFlow()
    private var root: File? = null
    private var writer: BufferedWriter? = null
    private var manifest = JSONObject()
    private var photos = JSONArray()
    private var landmarks = JSONArray()
    private var closures = JSONArray()
    private val audioTracks = JSONArray()
    private val readings = mutableMapOf<Int, Float>()
    private var nextReading = 0L
    private val row = StringBuilder(200)
    private var recording: Recording? = null
    private var video = JSONObject()
    private var cameraClock: BufferedWriter? = null
    private var statusClock: BufferedWriter? = null
    private var lastStatusNs = 0L
    private var interruptedReason: String? = null
    private var closing = false
    private var cameraInfo = JSONObject().put("available", false)
    private var lastFlush = 0L
    private val stats = mutableMapOf<String, SensorStats>()
    private val sensorTypes = linkedMapOf(Sensor.TYPE_ACCELEROMETER to "accelerometer", Sensor.TYPE_GYROSCOPE to "gyroscope",
        Sensor.TYPE_PRESSURE to "pressure", Sensor.TYPE_MAGNETIC_FIELD to "magnetometer", Sensor.TYPE_ROTATION_VECTOR to "rotation_vector")
    private data class SensorStats(var count: Long = 0, var first: Long = 0, var last: Long = 0, var maxGap: Long = 0, var nonMonotonic: Int = 0)

    suspend fun refresh() = withContext(Dispatchers.IO) {
        // A recording manifest from another process cannot still have an active writer here.
        synchronized(guard) {
            // This runs once per repository, before its first capture.
            if (root == null) base.listFiles().orEmpty().filter { it.isFile && it.extension == "new" }.forEach { it.delete() }
            for (dir in base.listFiles().orEmpty().filter { it.isDirectory }) {
                val file = File(dir, "manifest.json")
                if (!file.exists()) continue
                runCatching {
                    val value = SessionFiles.json(file)
                    if (value.optString("status") == "recording" && dir != root) {
                        value.put("status", "interrupted").put("recovery_note", "Previous process ended; last buffered samples may be missing")
                        SessionFiles.write(file, value)
                    }
                    if (value.optBoolean("export_blocked", false) && dir != root) {
                        value.put("export_blocked", false).put("status", "interrupted").put("recovery_note", "Previous writer stopped with process; audio metadata may be incomplete")
                        SessionFiles.write(file, value)
                    }
                    if (dir != root && value.optBoolean("auto_archive")) archives.enqueue(dir)
                }
            }
            updateSessions()
        }
    }

    private fun updateSessions() {
        val sessions = base.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
            runCatching { val m = SessionFiles.json(File(dir, "manifest.json")); SessionSummary(dir.name, m.optString("site_name"), m.optString("status"), m.optLong("start_utc_ms",dir.lastModified())) }.getOrNull()
        }.sortedByDescending { it.takenAt }
        mutable.value = mutable.value.copy(sessions = sessions)
    }

    fun setCameraInfo(info: JSONObject) = synchronized(guard) {
        cameraInfo = info
        root?.let { if (mutable.value.recording) SessionFiles.write(File(it, "camera.json"), info) }
    }
    fun message(text: String) = synchronized(guard) { mutable.value = mutable.value.copy(message = text) }

    suspend fun start(mode: Mode, enableAudio: Boolean, output: Recorder?, stamp: Boolean) = withContext(Dispatchers.IO) {
        synchronized(guard) {
            check(!mutable.value.recording) { "Capture in progress" }
            check(!closing)
            val created = System.currentTimeMillis()
            val startNs = SystemClock.elapsedRealtimeNanos()
            val site = mode.name.lowercase().replaceFirstChar { it.uppercase() } + " · " +
                java.text.SimpleDateFormat("MMM d, HH:mm:ss", java.util.Locale.US).format(java.util.Date(created))
            interruptedReason = null
            check(base.usableSpace > 100L * 1024 * 1024) { "Free at least 100 MB to start recording" }
            val dir = File(base, UUID.randomUUID().toString()); check(dir.mkdirs())
            root = dir; photos = JSONArray(); landmarks = JSONArray(); closures = JSONArray(); stats.clear(); readings.clear(); nextReading = 0L
            val capabilities = JSONArray()
            sensorTypes.forEach { (type, name) ->
                val sensor = manager.getDefaultSensor(type)
                capabilities.put(JSONObject().put("sensor", name).put("available", sensor != null)
                    .put("name", sensor?.name ?: JSONObject.NULL).put("vendor", sensor?.vendor ?: JSONObject.NULL)
                    .put("min_delay_us", sensor?.minDelay ?: JSONObject.NULL).put("max_range", sensor?.maximumRange ?: JSONObject.NULL))
            }
            manifest = JSONObject().put("schema_version", "1.2").put("start_boot_ns", startNs)
                .put("start_utc_ms", created).put("mode", mode.name.lowercase()).put("session_id", dir.name).put("site_name", site.trim())
                .put("created_at", Instant.now().toString()).put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("auto_archive", true).put("gallery_copy", gallery.enabled).put("stamp", stamp)
                .put("android_sdk", Build.VERSION.SDK_INT).put("synthetic", false).put("clock", "elapsedRealtimeNanos")
                .put("coordinate_frame", "android_device").put("requested_imu_hz", 200).put("status", "recording")
                .put("capabilities", capabilities).put("sensors", JSONArray(sensorTypes.filterKeys { manager.getDefaultSensor(it) != null }.values.toList()))
                .put("audio_requested", enableAudio).put("depth", JSONObject().put("status", "not_implemented"))
                .put("recording_events", JSONArray()).put("warnings", JSONArray().put("No pose estimation, calibration or reconstruction has run")
                    .put("Foreground only: leaving the app stops the session as interrupted"))
            writer = File(dir, "imu.jsonl").bufferedWriter()
            SessionFiles.write(File(dir, "camera.json"), cameraInfo)
            mutable.value = RecorderState(sessionId = dir.name, recording = true, startNs = startNs, startUtc = created, mode = mode, sessions = mutable.value.sessions)
            event("start"); persist()
            sensorTypes.forEach { (type, name) ->
                val sensor = manager.getDefaultSensor(type)
                if (sensor == null || !manager.registerListener(this@AndroidCaptureRepository, sensor, 5000, 0, handler)) {
                    manifest.getJSONArray("warnings").put("Sensor unavailable or registration failed: $name")
                }
            }
            if (mode == Mode.VIDEO) {
                startVideo(dir, checkNotNull(output), enableAudio)
            }
            SessionFiles.write(File(dir, "manifest.json"), manifest)
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startVideo(dir: File, output: Recorder, audioEnabled: Boolean) {
        val file = FileOutputOptions.Builder(File(dir, "video.mp4")).build()
        var pending = output.prepareRecording(app, file)
        if (audioEnabled) pending = pending.withAudioEnabled()
        cameraClock = File(dir,"camera-clock.csv").bufferedWriter().apply { write("camera_ns,callback_boot_ns\n") }
        lastStatusNs = 0
        statusClock = File(dir,"recorder-clock.csv").bufferedWriter().apply {
            write("callback_boot_ns,recorded_duration_ns,audio_state\n")
        }
        video = JSONObject().put("path", "video.mp4").put("requested_ns", SystemClock.elapsedRealtimeNanos())
            .put("status", "pending").put("audio_requested", audioEnabled)
        SessionFiles.write(File(dir,"video.json"),video)
        val executor = Executor { action -> handler.post(action) }
        recording = pending.start(executor) { event ->
            val now = SystemClock.elapsedRealtimeNanos()
            synchronized(guard) {
                if (dir != root || recording == null) return@synchronized
                val stats = event.recordingStats
                val duration = stats.recordedDurationNanos
                val mic = stats.audioStats.audioState
                if (duration - lastStatusNs >= 500_000_000 || event !is VideoRecordEvent.Status) {
                    lastStatusNs = duration
                    runCatching { statusClock?.write("$now,$duration,$mic\n") }.onFailure {
                        interruptedReason = "Recorder timestamp log failed"
                    }
                }
                if (duration > 0) {
                    val estimate = now - duration
                    if (estimate < video.optLong("estimated_origin_ns",Long.MAX_VALUE))
                        video.put("estimated_origin_ns", estimate)
                }
                if (video.optInt("audio_state", -1) != mic) {
                    video.put("audio_state", mic)
                    this@AndroidCaptureRepository.event("audio_state_$mic")
                }
                if (event is VideoRecordEvent.Start) {
                    video.put("started_callback_ns", now).put("status", "recording")
                    runCatching { SessionFiles.write(File(dir,"video.json"),video) }.onFailure {
                        interruptedReason = "Video metadata failed"
                    }
                }
                if (duration - mutable.value.videoNs >= 200_000_000 || event is VideoRecordEvent.Start) {
                    mutable.value = mutable.value.copy(videoNs = duration, audioRecording = mic == AudioStats.AUDIO_STATE_ACTIVE)
                }
                if (event is VideoRecordEvent.Finalize) {
                    recording = null
                    video.put("finalized_ns",now).put("duration_ns",duration).put("error_code",event.error)
                        .put("status",if (event.hasError()) "interrupted" else "complete")
                    runCatching { SessionFiles.write(File(dir,"video.json"),video) }
                        .onFailure { interruptedReason = "Video metadata failed" }
                    if (event.hasError()) interruptedReason = "Video error ${event.error}"
                    try { finishInternal(interruptedReason != null, interruptedReason ?: "User stopped") }
                    finally { if (closing) { gallery.close(); thread.quitSafely() } }
                }
            }
        }
    }

    fun frame(timestamp: Long) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (!mutable.value.recording || mutable.value.mode != Mode.VIDEO) return
        handler.post {
            synchronized(guard) {
                try { cameraClock?.write("$timestamp,$now\n") }
                catch (_: Exception) { emergencyStop("Camera timestamp log failed") }
            }
        }
    }

    private fun event(type: String) { manifest.getJSONArray("recording_events").put(JSONObject().put("type", type).put("t_ns", SystemClock.elapsedRealtimeNanos())) }
    private fun persist() {
        val dir = root ?: return
        SessionFiles.write(File(dir, "landmarks.json"), landmarks)
        SessionFiles.write(File(dir, "photos.json"), photos)
        SessionFiles.write(File(dir, "loop_closures.json"), closures)
        SessionFiles.write(File(dir, "audio.json"), audioTracks)
        SessionFiles.write(File(dir, "manifest.json"), manifest)
    }

    private fun currentReadings() = listOfNotNull(
        readings[Sensor.TYPE_ACCELEROMETER]?.let { "%.1f m/s²".format(java.util.Locale.US,it) },
        readings[Sensor.TYPE_GYROSCOPE]?.let { "%.2f rad/s".format(java.util.Locale.US,it) },
        readings[Sensor.TYPE_PRESSURE]?.let { "%.1f hPa".format(java.util.Locale.US,it) }
    ).joinToString("   ·   ")

    override fun onSensorChanged(e: SensorEvent): Unit = synchronized(guard) {
        if (!mutable.value.recording || e.timestamp < mutable.value.startNs) return
        val name = sensorTypes[e.sensor.type] ?: return
        val record = stats.getOrPut(name) { SensorStats(first = e.timestamp) }
        if (record.count > 0 && e.timestamp <= record.last) { record.nonMonotonic++; return }
        try {
            // Only fixed sensor names and finite numbers reach this hot path.
            if (e.values.any { !it.isFinite() }) return
            row.setLength(0)
            row.append("{\"sensor\":\"").append(name).append("\",\"t_ns\":").append(e.timestamp)
                .append(",\"values\":[")
            for (i in e.values.indices) {
                if (i != 0) row.append(',')
                row.append(e.values[i])
            }
            row.append("],\"accuracy\":").append(e.accuracy).append('}')
            writer?.apply { write(row.toString()); newLine() }
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE -> {
                    val v = e.values
                    readings[e.sensor.type] = kotlin.math.sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
                }
                Sensor.TYPE_PRESSURE -> readings[e.sensor.type] = e.values[0]
            }
            if (manifest.optBoolean("stamp") && e.timestamp >= nextReading) {
                nextReading = e.timestamp + 500_000_000L
                mutable.value = mutable.value.copy(readings = currentReadings())
            }
            if (record.count > 0) record.maxGap = maxOf(record.maxGap, e.timestamp - record.last)
            record.last = e.timestamp; record.count++
            val now = SystemClock.elapsedRealtime()
            if (now - lastFlush >= 1000) {
                writer?.flush(); cameraClock?.flush(); statusClock?.flush(); lastFlush = now
                mutable.value = mutable.value.copy(sampleCount = stats.values.sumOf { it.count })
                if (base.usableSpace < 20L * 1024 * 1024) handler.post { emergencyStop("Less than 20 MB remaining") }
            }
        } catch (error: Exception) { handler.post { emergencyStop("Sensor write failed · ${error.message}") } }
        Unit
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { }

    private fun emergencyStop(reason: String) {
        // Separate from the callback so unregister/close can complete normally.
        runCatching { finishInternal(true, reason) }.onFailure { message("Could not stop · ${it.message}") }
    }

    suspend fun landmark(label: String, revisit: Boolean) = withContext(Dispatchers.IO) {
        synchronized(guard) {
            check(mutable.value.recording); require(label.isNotBlank()) { "Enter a label" }
            val t = SystemClock.elapsedRealtimeNanos()
            if (revisit) {
                val found = (0 until landmarks.length()).map { landmarks.getJSONObject(it) }.lastOrNull { it.getString("label") == label.trim() }
                    ?: error("Mark this label before revisiting it")
                closures.put(JSONObject().put("landmark_id", found.getString("id")).put("t_ns", t).put("source", "manual"))
            } else {
                landmarks.put(JSONObject().put("id", UUID.randomUUID().toString()).put("label", label.trim()).put("t_ns", t)
                    .put("related_photo_id", if (photos.length() > 0) photos.getJSONObject(photos.length()-1).getString("id") else JSONObject.NULL)
                    .put("association", "last_photo_reference_not_spatial_confirmation"))
            }
            val site = checkNotNull(root)
            if (revisit) SessionFiles.write(File(site, "loop_closures.json"), closures)
            else SessionFiles.write(File(site, "landmarks.json"), landmarks)
            mutable.value = mutable.value.copy(landmarkCount = landmarks.length(), message = if (revisit) "Revisit saved" else "Marker saved")
        }
    }

    fun beginPhoto(): Pair<String, Long> = synchronized(guard) {
        check(mutable.value.recording && !mutable.value.photoPending)
        mutable.value = mutable.value.copy(photoPending = true)
        (root ?: error("No session")).name to SystemClock.elapsedRealtimeNanos()
    }
    fun photoFailed(reason: String) = synchronized(guard) { mutable.value = mutable.value.copy(photoPending = false, message = "Photo failed · $reason") }
    fun savePhoto(sessionId: String, requested: Long, image: ImageProxy) {
        val returned = SystemClock.elapsedRealtimeNanos()
        val id = UUID.randomUUID().toString()
        // Keep large writes off the sensor lock and outside the active archive tree.
        val temp = File(base, "$id.new")
        try {
            check(image.format == android.graphics.ImageFormat.JPEG) { "Unsupported photo format · ${image.format}" }
            val label = synchronized(guard) { currentReadings() }
            val buffer = image.planes[0].buffer
            check(buffer.hasRemaining()) { "Empty image" }
            temp.outputStream().channel.use { out -> while (buffer.hasRemaining()) out.write(buffer) }
            synchronized(guard) {
                check(mutable.value.recording && root?.name == sessionId) { "Capture ended before photo arrived" }
                val dir = checkNotNull(root)
                val path = "images/$id.jpg"
                File(dir, "images").mkdirs()
                check(temp.renameTo(File(dir, path)))
                val realtime = cameraInfo.optBoolean("timestamp_realtime", false) && image.imageInfo.timestamp > 0
                val anchor = if (realtime) image.imageInfo.timestamp else requested
                photos.put(JSONObject().put("id", id).put("path", path).put("request_t_ns", requested)
                    .put("returned_t_ns", returned).put("camera_t_ns", image.imageInfo.timestamp)
                    .put("session_time_ns", anchor - mutable.value.startNs)
                    .put("estimated_utc_ms", manifest.getLong("start_utc_ms") + (anchor - mutable.value.startNs) / 1_000_000)
                    .put("camera_clock_id", if (realtime) "elapsedRealtimeNanos" else "camera:${cameraInfo.optString("camera_id", "unknown")}")
                    .put("timestamp_quality", if (realtime) "camera_image_timestamp_realtime" else "camera_clock_not_aligned")
                    .put("quality", "original_jpeg").put("width", image.width).put("height", image.height)
                    .put("rotation_degrees", image.imageInfo.rotationDegrees).put("crop_rect", image.cropRect.flattenToString())
                    .put("camera_metadata_path", "camera.json"))
                if (manifest.optBoolean("stamp")) {
                    val photo = photos.getJSONObject(photos.length() - 1)
                    photo.put("stamp", Stamp.time(photo.getLong("estimated_utc_ms"))).put("readings", label)
                }
                SessionFiles.write(File(dir, "photos.json"), photos)
                mutable.value = mutable.value.copy(photoCount = photos.length(), message = "Photo saved")
            }
        } catch (e: Exception) { message("Could not save photo · ${e.message}") }
        finally {
            temp.delete()
            image.close()
            synchronized(guard) {
                if (mutable.value.sessionId == sessionId) mutable.value = mutable.value.copy(photoPending = false)
            }
        }
    }

    suspend fun finish(interrupted: Boolean = false) = withContext(Dispatchers.IO) { finishInternal(interrupted, if (interrupted) "App left foreground" else "User stopped") }
    private fun finishInternal(interrupted: Boolean, reason: String) {
        synchronized(guard) {
            if (!mutable.value.recording) return
            val running = recording
            if (running != null) {
                if (interrupted) interruptedReason = reason
                if (!mutable.value.stopping) {
                    mutable.value = mutable.value.copy(stopping = true, message = "Saving video…")
                    video.put("stop_requested_ns", SystemClock.elapsedRealtimeNanos())
                    running.stop()
                }
                return
            }
            manager.unregisterListener(this)
            mutable.value = mutable.value.copy(recording = false, audioRecording = false, stopping = false)
            var failed = interrupted || (mutable.value.mode == Mode.PHOTO && photos.length() == 0)
            try { cameraClock?.close() } catch (_: Exception) { failed = true; manifest.getJSONArray("warnings").put("Incomplete camera clock") }
            cameraClock = null
            try { statusClock?.close() } catch (_: Exception) { failed = true; manifest.getJSONArray("warnings").put("Incomplete recorder clock") }
            statusClock = null
            try { writer?.flush(); writer?.close() } catch (e: Exception) { failed = true; manifest.getJSONArray("warnings").put("IMU close failed: ${e.message}") }
            writer = null; event(if (failed) "interrupted" else "stop")
            val summary = JSONObject()
            stats.forEach { (name, v) -> summary.put(name, JSONObject().put("count", v.count).put("first_t_ns", v.first).put("last_t_ns", v.last)
                .put("max_gap_ns", v.maxGap).put("nonmonotonic_discarded", v.nonMonotonic)
                .put("mean_hz", if (v.last > v.first) (v.count - 1) * 1e9 / (v.last - v.first) else JSONObject.NULL)) }
            manifest.put("end_boot_ns", SystemClock.elapsedRealtimeNanos()).put("sensor_summary", summary).put("status", if (failed) "interrupted" else "complete").put("stop_reason", reason)
                .put("finished_at", Instant.now().toString())
            SessionFiles.write(File(checkNotNull(root), "manifest.json"), manifest)
            mutable.value = mutable.value.copy(sampleCount = stats.values.sumOf { it.count }, message = if (failed) "Interrupted · $reason" else "Saved on device")
            val dir = checkNotNull(root)
            val session = SessionSummary(dir.name, manifest.getString("site_name"), manifest.getString("status"),
                manifest.getLong("start_utc_ms"))
            archives.enqueue(dir)
            mutable.value = mutable.value.copy(sessions = listOf(session) + mutable.value.sessions)
            root = null
        }
    }

    fun close() {
        handler.post {
            synchronized(guard) {
                closing = true
                runCatching { finishInternal(true, "Recorder closed") }
                if (recording == null) { gallery.close(); thread.quitSafely() }
            }
        }
    }
}
