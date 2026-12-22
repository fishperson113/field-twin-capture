package dev.indoormap.capture

import android.media.MediaExtractor
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Offset from MP4 PTS zero to the sensor clock. No wall time enters this calculation. */
data class Alignment(val originNs: Long, val quality: String, val matches: Int = 0,
                     val residualNs: Long? = null)

object CaptureTiming {
    private const val TOLERANCE = 1_500_000L

    // Compare inter-frame timing patterns. At constant frame rate several shifts may
    // agree equally well. Never claim to know which exposure started such a clip.
    fun align(ptsUs: List<Long>, exposureNs: List<Long>, realtime: Boolean, estimateNs: Long): Alignment {
        val fallback = Alignment(estimateNs, "callback_estimate")
        if (!realtime || ptsUs.size < 8 || exposureNs.size < 8) return fallback
        val camera = exposureNs.sorted()
        val times = ptsUs.sorted().take(90)
        val ranked = camera.asSequence().take(180).map { first ->
            val offset = first - times.first() * 1000L
            var sum = 0L
            var count = 0
            for (pts in times) {
                val target = offset + pts * 1000L
                val i = camera.binarySearch(target)
                val j = if (i < 0) -i - 1 else i
                val delta = minOf(abs(camera[j.coerceAtMost(camera.lastIndex)] - target),
                    abs(camera[(j - 1).coerceAtLeast(0)] - target))
                if (delta <= TOLERANCE) { count++; sum += delta }
            }
            Alignment(offset, "camera_pts_candidate", count, if (count > 0) sum / count else Long.MAX_VALUE)
        }.sortedWith(compareByDescending<Alignment> { it.matches }.thenBy { it.residualNs }).toList()
        val best = ranked.first()
        if (best.matches < times.size * .9 || abs(best.originNs - estimateNs) > 2_000_000_000L) return fallback
        val ambiguous = ranked.drop(1).any {
            it.matches >= best.matches - 1 && it.residualNs!! <= best.residualNs!! + 40_000L
        }
        return if (ambiguous) fallback else best
    }

    // Recheck the inferred shift throughout a long take without retaining the
    // entire camera trace. A missing or drifting clock must downgrade the fit.
    fun checkCoverage(frames: File, camera: File, originNs: Long): Pair<Long, Long> {
        var tested = 0L
        var matched = 0L
        camera.bufferedReader().use { input ->
            input.readLine()
            fun next(): Long? = input.readLine()?.substringBefore(',')?.toLongOrNull()
            var sample = next()
            frames.bufferedReader().use { media ->
                media.readLine()
                while (true) {
                    val line = media.readLine() ?: break
                    val pts = line.substringAfter(',').substringBefore(',').toLong()
                    val expected = originNs + pts * 1000
                    if (tested == 0L || line.substringBefore(',').toLong() % 30L == 0L) {
                        tested++
                        while ((sample ?: Long.MAX_VALUE) < expected - TOLERANCE) sample = next()
                        if (sample?.let { abs(it - expected) <= TOLERANCE } == true) matched++
                    }
                }
            }
        }
        return matched to tested
    }

    private fun inspectVideo(root: File, video: JSONObject, realtime: Boolean): Pair<JSONObject, Alignment> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(File(root, "video.mp4").absolutePath)
            val tracks = JSONObject()
            val pts = mutableListOf<Long>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val name = mime.substringBefore("/")
                if (name !in setOf("video","audio")) continue
                val path = if (name == "video") "frames.csv" else "audio-packets.csv"
                extractor.selectTrack(index)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var first = Long.MAX_VALUE
                var last = Long.MIN_VALUE
                var count = 0L
                File(root, path).bufferedWriter().use { out ->
                    out.write("sample,pts_us,keyframe,Time (s)\n")
                    while (extractor.sampleTrackIndex >= 0) {
                        val t = extractor.sampleTime
                        first = minOf(first, t); last = maxOf(last, t)
                        if (name == "video" && pts.size < 90) pts.add(t)
                        out.write("$count,$t,${extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC},${t / 1e6}\n")
                        count++
                        if (!extractor.advance()) break
                    }
                }
                extractor.unselectTrack(index)
                if (count > 0) tracks.put(name, JSONObject().put("index", index).put("mime", mime)
                    .put("samples", count).put("first_pts_us", first).put("last_pts_us", last).put("table", path))
            }
            check(tracks.has("video")) { "No video samples" }
            val log = File(root, "camera-clock.csv")
            val exposures = if (!log.isFile) emptyList() else log.useLines { lines ->
                lines.drop(1).take(600).mapNotNull { it.substringBefore(',').toLongOrNull() }.toList()
            }
            val estimate = video.optLong("estimated_origin_ns", video.getLong("requested_ns"))
            val alignment = align(pts, exposures, realtime, estimate)
            if (alignment.quality == "camera_pts_candidate") {
                val (matched, tested) = checkCoverage(File(root, "frames.csv"), log, alignment.originNs)
                tracks.getJSONObject("video").put("coverage_checked", tested).put("coverage_matched", matched)
                if (matched < .9 * tested) return tracks to Alignment(estimate, "callback_estimate")
            }
            return tracks to alignment
        } finally { extractor.release() }
    }

    private val columns = mapOf(
        "accelerometer" to listOf("Acceleration x (m/s^2)", "Acceleration y (m/s^2)", "Acceleration z (m/s^2)"),
        "gyroscope" to listOf("Gyroscope x (rad/s)", "Gyroscope y (rad/s)", "Gyroscope z (rad/s)"),
        "magnetometer" to listOf("Magnetic field x (uT)", "Magnetic field y (uT)", "Magnetic field z (uT)"),
        "rotation_vector" to listOf("x","y","z","w","heading_accuracy_rad"),
        "pressure" to listOf("Pressure (hPa)")
    )

    internal fun seconds(ns: Long): String {
        val fraction = abs(ns % 1_000_000_000L).toString().padStart(9, '0')
        val sign = if (ns < 0L) "-" else ""
        return "$sign${abs(ns / 1_000_000_000L)}.$fraction"
    }

    fun export(root: File, manifest: JSONObject): JSONObject {
        val startNs = manifest.getLong("start_boot_ns")
        var alignment = Alignment(startNs, "session_start")
        val sync = JSONObject().put("schema", "field-twin-time/1").put("clock", "elapsedRealtimeNanos")
            .put("start_boot_ns", startNs).put("start_utc_ms", manifest.getLong("start_utc_ms"))
        val warnings = JSONArray()
        if (manifest.optString("status") == "interrupted") warnings.put("Interrupted capture. Check stream coverage")
        if (manifest.optString("mode") == "video") {
            try {
                val video = SessionFiles.json(File(root, "video.json"))
                val real = SessionFiles.json(File(root, "camera.json")).optBoolean("timestamp_realtime")
                val (tracks, result) = inspectVideo(root, video, real)
                alignment = result
                sync.put("tracks", tracks).put("video_path","video.mp4")
                if (manifest.optBoolean("audio_requested") && !tracks.has("audio")) warnings.put("No encoded audio track")
                val events = manifest.optJSONArray("recording_events") ?: JSONArray()
                if ((0 until events.length()).any { events.getJSONObject(it).optString("type") in
                    setOf("audio_state_2", "audio_state_3", "audio_state_4", "audio_state_5") }) {
                    warnings.put("Audio silenced or interrupted. Check microphone events before ASR")
                }
                if (result.quality == "callback_estimate") warnings.put("Exposure alignment unresolved. IMU offset is approximate")
            } catch (e: Exception) {
                warnings.put("Unreadable or interrupted MP4. No media alignment: ${e.message}")
            }
        }
        sync.put("origin_boot_ns", alignment.originNs).put("alignment", alignment.quality)
            .put("matched_samples", alignment.matches).put("mean_residual_ns", alignment.residualNs ?: JSONObject.NULL)
            .put("uncertainty_ns", JSONObject.NULL).put("warnings", warnings)
        val photosFile = File(root,"photos.json")
        val photos = if (photosFile.exists()) JSONArray(photosFile.readText()) else JSONArray()
        val stills = JSONArray()
        for (i in 0 until photos.length()) {
            val photo = photos.getJSONObject(i)
            val sensor = photo.optString("camera_clock_id") == "elapsedRealtimeNanos"
            val ns = if (sensor) photo.getLong("camera_t_ns") else photo.getLong("request_t_ns")
            stills.put(JSONObject().put("path",photo.getString("path"))
                .put("time_ns",ns - alignment.originNs)
                .put("source",if (sensor) "sensor_timestamp" else "request_estimate"))
            if (!sensor && i == 0) warnings.put("Photo timing uses the shutter request on this camera")
        }
        sync.put("photos",stills)
        val directory = File(root, "sensors").also { it.mkdirs() }
        val streams = mutableMapOf<String, java.io.BufferedWriter>()
        try {
            File(root, "imu.jsonl").forEachLine { line ->
                val row = runCatching { JSONObject(line) }.getOrNull()
                if (row == null) { warnings.put("Incomplete IMU row"); return@forEachLine }
                val name = row.getString("sensor")
                val headings = columns[name] ?: return@forEachLine
                val out = streams.getOrPut(name) {
                    File(directory, "$name.csv").bufferedWriter().apply {
                        write("Time (s),${headings.joinToString(",")},t_ns,accuracy\n")
                    }
                }
                val bootNs = row.getLong("t_ns")
                val values = row.getJSONArray("values")
                val fields = headings.indices.joinToString(",") { if (it < values.length()) values.getDouble(it).toString() else "" }
                val t = seconds(bootNs - alignment.originNs)
                out.write("$t,$fields,$bootNs,${row.optInt("accuracy")}\n")
            }
        } finally { streams.values.forEach { it.close() } }
        if (streams.isEmpty()) warnings.put("No sensor samples")
        sync.put("sensor_files", JSONArray(streams.keys.map { "sensors/$it.csv" }))
        SessionFiles.write(File(root, "sync.json"), sync)
        return sync
    }
}
