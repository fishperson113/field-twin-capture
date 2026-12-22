package dev.indoormap.capture

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import android.os.*
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class GalleryItem(val uri: Uri, val mime: String) {
    fun viewIntent() = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun thumbnail(resolver: ContentResolver): Bitmap? =
        resolver.openFileDescriptor(uri, "r")?.use { fd ->
            if (mime == "video/mp4") {
                val video = MediaMetadataRetriever()
                try {
                    video.setDataSource(fd.fileDescriptor)
                    if (Build.VERSION.SDK_INT < 27) video.getFrameAtTime()
                    else video.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 164, 164)
                } finally { video.release() }
            } else {
                val rotation = ExifInterface(fd.fileDescriptor).rotationDegrees
                val image = BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null,
                    BitmapFactory.Options().apply { inSampleSize = 8 }) ?: return@use null
                if (rotation == 0) image else Bitmap.createBitmap(image, 0, 0, image.width, image.height,
                    Matrix().apply { postRotate(rotation.toFloat()) }, true)
            }
        }
}

/** Expose only the media range, never the adjacent ZIP entries, to the selected viewer. */
internal class SliceReader(private val source: FileChannel, private val start: Long, private val length: Long) {
    init {
        require(start >= 0 && length > 0 && start <= source.size() - length)
    }
    fun read(offset: Long, size: Int, data: ByteArray): Int {
        if (offset !in 0 until length) return 0
        val count = minOf(size.toLong(), length - offset, data.size.toLong()).toInt()
        return source.read(ByteBuffer.wrap(data, 0, count), start + offset).coerceAtLeast(0)
    }
}

class ArchivePreview : ContentProvider() {
    companion object {
        const val AUTHORITY = "dev.indoormap.preview"
        private val handler by lazy {
            Handler(HandlerThread("zip-view").apply { start() }.looper)
        }
        fun item(id: String, mime: String) = GalleryItem(Uri.parse("content://$AUTHORITY/$id"), mime)
    }
    private fun record(uri: Uri): org.json.JSONObject {
        val id = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (!id.matches(Regex("[a-fA-F0-9-]{36}"))) throw FileNotFoundException()
        return SessionFiles.json(File(requireNotNull(context).filesDir, "receipts/$id.json"))
    }
    override fun onCreate() = true
    override fun getType(uri: Uri) = record(uri).getString("mime")
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val info = record(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val ext = if (info.getString("mime") == "video/mp4") "mp4" else "jpg"
        return MatrixCursor(columns).apply {
            val row = newRow()
            for (column in columns) row.add(when (column) {
                OpenableColumns.SIZE -> info.getLong("size")
                OpenableColumns.DISPLAY_NAME -> "FT_${uri.lastPathSegment}.$ext"
                else -> null
            })
        }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        val app = requireNotNull(context)
        val info = record(uri)
        val fd = app.contentResolver.openFileDescriptor(Uri.parse(info.getString("uri")), "r")
            ?: throw FileNotFoundException()
        val input = ParcelFileDescriptor.AutoCloseInputStream(fd)
        try {
            val size = info.getLong("size")
            val reader = SliceReader(input.channel, info.getLong("offset"), size)
            return requireNotNull(app.getSystemService(StorageManager::class.java)).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
                    override fun onGetSize() = size
                    override fun onRead(offset: Long, size: Int, data: ByteArray) = reader.read(offset, size, data)
                    override fun onRelease() = input.close()
                }, handler)
        } catch (error: Exception) {
            input.close()
            throw error
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
