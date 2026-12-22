package dev.indoormap.capture

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

internal fun shareIntent(uris: List<Uri>): Intent {
    require(uris.isNotEmpty() && uris.all { it.scheme == "content" })
    return Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
        type = "application/zip"
        if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        clipData = ClipData.newRawUri("Field Twin", uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

/** Serialize storage work across Activity recreations. Never hold the recorder lock here. */
class ArchiveStore(private val app: Context) {
    companion object {
        private val io = Executors.newSingleThreadExecutor { job ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                job.run()
            }, "field-archive")
        }.asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + io)
        private val pending = MutableStateFlow<Set<String>>(emptySet())
    }
    val saving = pending.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private fun receipt(id: String) = File(app.filesDir, "receipts/$id.json")

    fun enqueue(dir: File) {
        if (receipt(dir.name).isFile) return
        synchronized(pending) {
            if (dir.name in pending.value) return
            pending.update { it + dir.name }
        }
        scope.launch {
            try { ensure(dir) }
            catch (_: Exception) { mutableError.value = "ZIP not saved · capture kept. Free space and retry with Share." }
            finally { pending.update { it - dir.name } }
        }
    }

    suspend fun share(ids: List<String>): Intent = withContext(io) {
        shareIntent(ids.distinct().map { id ->
            require(id.matches(Regex("[a-fA-F0-9-]{36}")))
            ensure(File(app.filesDir, "sessions/$id"))
        })
    }

    suspend fun preview(id: String): GalleryItem = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[a-fA-F0-9-]{36}")))
        val file = receipt(id)
        check(file.isFile) { "ZIP not ready" }
        val info = SessionFiles.json(file)
        check(info.has("mime")) { "No media preview available" }
        ArchivePreview.item(id, info.getString("mime"))
    }

    private fun ensure(dir: File): Uri {
        val record = receipt(dir.name)
        val resolver = app.contentResolver
        if (record.isFile) {
            val uri = Uri.parse(SessionFiles.json(record).getString("uri"))
            check(runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize > 0 } }.getOrNull() == true) {
                "ZIP moved or deleted · check Downloads"
            }
            return uri
        }
        val manifest = SessionFiles.json(File(dir, "manifest.json"))
        val time = manifest.optLong("start_utc_ms", dir.lastModified())
        val name = "FT_${time}_${dir.name.take(8)}.zip"
        val auto = manifest.optBoolean("auto_archive")
        // A pre-upgrade private capture must never be silently published to shared storage.
        if (auto && manifest.optBoolean("stamp")) Stamp.photos(dir)
        val (uri, media) = if (auto && Build.VERSION.SDK_INT >= 29) publish(dir, name)
            else local(dir, name, auto && app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED)
        val value = JSONObject().put("uri", uri.toString())
        if (media != null) value.put("mime", media.mime).put("offset", media.offset).put("size", media.size)
        SessionFiles.write(record, value)
        if (auto) {
            // Only remove this capture's staged payload after publication and a durable receipt.
            dir.listFiles().orEmpty().filter { it.name != "manifest.json" }.forEach { it.deleteRecursively() }
        }
        mutableError.value = null
        return uri
    }

    @androidx.annotation.RequiresApi(29)
    internal fun publish(dir: File, name: String): Pair<Uri, MediaSlice?> {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Field Twin/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            val result = checkNotNull(resolver.openOutputStream(uri, "w")).use { SessionFiles.writeArchive(dir, it) }
            check(resolver.openFileDescriptor(uri, "r")?.use { it.statSize } == result.bytes) {
                "Incomplete ZIP"
            }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            return uri to result.media
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun local(dir: File, name: String, external: Boolean): Pair<Uri, MediaSlice?> {
        val folder = if (external) File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Field Twin")
            else File(app.filesDir, "archives")
        check(folder.isDirectory || folder.mkdirs())
        val output = File(folder, name)
        val temp = File.createTempFile("pending-", ".tmp", folder)
        try {
            val result = temp.outputStream().use { SessionFiles.writeArchive(dir, it) }
            check(temp.length() == result.bytes)
            check(!output.exists() && temp.renameTo(output))
            return FileProvider.getUriForFile(app, "dev.indoormap.archives", output) to result.media
        } finally { temp.delete() }
    }
}
