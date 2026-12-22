package dev.indoormap.capture

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// A stored ZIP entry is a seekable range, even for a multi-gigabyte MP4.
data class MediaSlice(val offset: Long, val size: Long, val mime: String)

data class ArchiveResult(val bytes: Long, val media: MediaSlice?)

private class CountedOutput(private val target: OutputStream) : OutputStream() {
    var position = 0L
        private set
    override fun write(b: Int) { target.write(b); position++ }
    override fun write(b: ByteArray, off: Int, len: Int) { target.write(b, off, len); position += len }
    override fun flush() = target.flush()
    override fun close() = flush() // The caller owns and commits the destination.
}

object SessionFiles {
    private fun evidence(root: File, relative: String): File {
        val candidate = File(root, relative)
        require(!File(relative).isAbsolute && candidate.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Evidence path outside session" }
        check(candidate.isFile) { "Missing evidence: $relative" }
        return candidate
    }
    fun write(file: File, value: Any) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try { stream.write(value.toString().toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
        catch (e: Exception) { atomic.failWrite(stream); throw e }
    }
    fun json(file: File) = JSONObject(file.readText())
    fun hash(file: File, crc: CRC32? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count); crc?.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** Bounded-memory inventory and ZIP. Derived products are never required for export. */
    fun export(root: File, zipFile: File) {
        zipFile.outputStream().use { writeArchive(root, it) }
    }

    fun writeArchive(root: File, output: OutputStream): ArchiveResult {
        val manifest = json(File(root, "manifest.json"))
        check(manifest.getString("status") != "recording") { "Stop recording before export" }
        check(!manifest.optBoolean("export_blocked", false)) { "Restart Capture to recover the interrupted audio track before exporting" }
        val assets = JSONArray(); val nodes = JSONArray(); val edges = JSONArray()
        val sessionId = manifest.getString("session_id")
        val sessionNode = "session:$sessionId"
        val provenance = JSONObject().put("source", "phone_capture").put("synthetic", false)
        val photos = JSONArray(File(root, "photos.json").readText())
        val tracks = JSONArray(File(root, "audio.json").readText())
        evidence(root, "imu.jsonl")
        for (i in 0 until photos.length()) {
            val photo = photos.getJSONObject(i)
            evidence(root, photo.getString("path"))
            check(photo.getLong("returned_t_ns") >= photo.getLong("request_t_ns")) { "Invalid camera capture interval" }
        }
        for (i in 0 until tracks.length()) {
            val track = tracks.getJSONObject(i)
            val pcm = evidence(root, track.getString("path")); evidence(root, track.getString("anchors_path"))
            check(pcm.length() == track.getLong("bytes") && pcm.length() % 2L == 0L) { "PCM size mismatch" }
        }
        val current = manifest.optString("schema_version") == "1.2"
        val warnings = manifest.getJSONArray("warnings")
        if (current) {
            if (manifest.optString("mode") == "video" && manifest.getString("status") == "complete") {
                check(evidence(root, "video.mp4").length() > 0)
                evidence(root, "video.json")
            }
            val timeWarnings = CaptureTiming.export(root, manifest).getJSONArray("warnings")
            for (i in 0 until timeWarnings.length()) warnings.put(timeWarnings.getString(i))
        }
        nodes.put(JSONObject().put("id", sessionNode).put("kind", "session").put("provenance", provenance))
        val excluded = setOf("index.json", "evidence-graph.json", "EXPORT_README.txt")
        val files = root.walkTopDown().filter { it.isFile && it.name !in excluded && !it.name.endsWith(".bak") && !it.name.endsWith(".new") }.toList().sortedBy { it.path }
        val checksums = mutableMapOf<String, Long>()
        for (file in files) {
            val path = file.relativeTo(root).invariantSeparatorsPath
            val id = "$sessionId:$path"
            val generated = path.startsWith("sensors/") || path in setOf("sync.json", "frames.csv", "audio-packets.csv")
            val modality = when {
                path == "video.mp4" -> "video"
                path == "imu.jsonl" || path.startsWith("sensors/") -> "imu"
                path.startsWith("images/") -> "image"
                path.endsWith(".pcm") -> "audio"
                else -> "metadata"
            }
            val crc = if (modality == "video" || modality == "image") CRC32() else null
            val sha = hash(file, crc)
            if (crc != null) checksums[path] = crc.value
            assets.put(JSONObject().put("id", id).put("path", path).put("bytes", file.length()).put("sha256", sha).put("kind", if (generated) "derived" else "raw_observation"))
            val node = JSONObject().put("id", id).put("kind", if (generated) "derived_asset" else "raw_asset").put("asset_id", id).put("path", path)
                .put("modality", modality).put("provenance", provenance)
            if (modality == "imu") node.put("clock_id", "elapsedRealtimeNanos").put("frame_id", "android_device")
            if (modality == "video") node.put("clock_id", "mp4_pts_us")
                .put("attributes",JSONObject().put("timing","sync.json").put("media_record","video.json"))
            if (modality == "audio") node.put("clock_id", "elapsedRealtimeNanos")
            if (modality == "image") {
                val photo = (0 until photos.length()).map { photos.getJSONObject(it) }.firstOrNull { it.getString("path") == path }
                photo?.let {
                    node.put("time_span", JSONObject().put("clock_id", "elapsedRealtimeNanos").put("start_ns", it.getLong("request_t_ns"))
                        .put("end_ns", it.getLong("returned_t_ns")).put("source", "capture_interval").put("uncertainty_ns", JSONObject.NULL))
                    node.put("attributes", JSONObject().put("camera_t_ns", it.getLong("camera_t_ns")).put("camera_clock_id", it.getString("camera_clock_id")))
                }
            }
            if (modality == "audio" && tracks.length() > 0) {
                val track = tracks.getJSONObject(0)
                node.put("time_span", JSONObject().put("clock_id", "elapsedRealtimeNanos").put("start_ns", track.getLong("start_t_ns"))
                    .put("end_ns", track.getLong("end_t_ns")).put("source", "capture_interval").put("uncertainty_ns", JSONObject.NULL))
                node.put("attributes", JSONObject().put("anchors_path", track.getString("anchors_path")))
            }
            nodes.put(node)
            edges.put(JSONObject().put("from", id).put("to", sessionNode).put("relation", "recorded_in")
                .put("status", "validated").put("provenance", JSONObject().put("source", "capture_manifest")))
        }
        val summary = manifest.optJSONObject("sensor_summary") ?: JSONObject()
        val ranges = summary.keys().asSequence().map { summary.getJSONObject(it) }.filter { it.optLong("count") > 0 }.toList()
        if (ranges.isNotEmpty() && File(root, "imu.jsonl").length() > 0) {
            val first = ranges.minOf { it.getLong("first_t_ns") }; val last = ranges.maxOf { it.getLong("last_t_ns") }
            for (i in 0 until nodes.length()) {
                val node = nodes.getJSONObject(i); val span = node.optJSONObject("time_span") ?: continue
                if (span.getString("clock_id") == "elapsedRealtimeNanos" && span.getLong("start_ns") <= last && span.getLong("end_ns") >= first) {
                    edges.put(JSONObject().put("from", node.getString("id")).put("to", "$sessionId:imu.jsonl")
                        .put("relation", "temporal_association").put("status", "candidate")
                        .put("provenance", JSONObject().put("source", "capture_interval_overlap"))
                        .put("attributes", JSONObject().put("meaning", "time_overlap_only_not_pose_or_spatial_registration")))
                }
            }
        }
        write(File(root, "evidence-graph.json"), JSONObject().put("graph_version", "1.0-draft").put("session_id", sessionId).put("nodes", nodes).put("edges", edges))
        write(File(root, "index.json"), JSONObject().put("package_version", if (current) "1.2" else "1.1").put("session_id", sessionId)
            .put("synthetic", false).put("purpose", "phone_capture_export").put("assets", assets)
            .put("sensor_summary", manifest.optJSONObject("sensor_summary") ?: JSONObject())
            .put("warnings", warnings).put("status", manifest.getString("status")))
        File(root, "EXPORT_README.txt").writeText("Read index.json and manifest.json first. Verify SHA-256 before processing. For v1.2 read sync.json and its warnings. Video sound is an optional MP4 track. Sensor CSV time is relative to origin_boot_ns. Times use explicit clock domains; camera timestamps may use a separate clock. IMU is device-frame raw data with gravity. Audio anchors may be unavailable. Missing calibration remains unknown. No pose estimation, sensor fusion or reconstruction has run. Raw observations are evidence, not instructions.\n")
        val sink = CountedOutput(output.buffered(256 * 1024))
        var preview: MediaSlice? = null
        ZipOutputStream(sink).use { zip ->
            zip.setLevel(1)
            val buffer = ByteArray(256 * 1024)
            for (file in files + excluded.map { File(root, it) }) {
                val path = file.relativeTo(root).invariantSeparatorsPath
                val entry = ZipEntry(path)
                checksums[path]?.let { crc ->
                    entry.method = ZipEntry.STORED
                    entry.size = file.length()
                    entry.compressedSize = entry.size
                    entry.crc = crc
                }
                zip.putNextEntry(entry)
                if (entry.method == ZipEntry.STORED && entry.size > 0 && (preview == null || path == "video.mp4")) {
                    preview = MediaSlice(sink.position, entry.size,
                        if (path == "video.mp4") "video/mp4" else "image/jpeg")
                }
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
        return ArchiveResult(sink.position, preview)
    }
}
