package dev.indoormap.capture

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

data class GalleryItem(val uri: Uri, val mime: String) {
    fun viewIntent() = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/** A public media copy is separate from the immutable, app-private session. */
class PhoneGallery(private val context: Context) {
    private val prefs = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val queue = Executors.newSingleThreadExecutor()
    private val mutableLatest = MutableStateFlow<GalleryItem?>(null)
    val latest = mutableLatest.asStateFlow()
    private val mutableSaving = MutableStateFlow(0)
    val saving = mutableSaving.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    val enabled get() = prefs.getBoolean("enabled", true)

    init { refresh() }

    fun enable(value: Boolean) {
        prefs.edit().putBoolean("enabled",value).apply()
        mutableError.value = null
    }

    fun refresh() {
        queue.execute {
            val uri = prefs.getString("last", null)?.let(Uri::parse)
            mutableLatest.value = uri?.let {
                runCatching {
                    resolver.openFileDescriptor(it, "r")?.use { _ ->
                        GalleryItem(it, prefs.getString("mime",null) ?: "image/jpeg")
                    }
                }.getOrNull()
            }
        }
    }

    fun thumbnail(item: GalleryItem): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 29) resolver.loadThumbnail(item.uri, Size(164,164), null)
        else {
            @Suppress("DEPRECATION")
            if (item.mime.startsWith("video/")) MediaStore.Video.Thumbnails.getThumbnail(
                resolver, item.uri.lastPathSegment!!.toLong(), MediaStore.Video.Thumbnails.MICRO_KIND, null)
            else MediaStore.Images.Thumbnails.getThumbnail(
                resolver, item.uri.lastPathSegment!!.toLong(), MediaStore.Images.Thumbnails.MICRO_KIND, null)
        }
    }.getOrNull()

    fun publish(file: File, takenMillis: Long, rotation: Int = 0) {
        if (!enabled) return
        if (Build.VERSION.SDK_INT < 29 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            mutableError.value = "Private copy saved. Allow storage access to save to Gallery."
            return
        }
        synchronized(mutableSaving) { mutableSaving.value++ }
        queue.execute {
            try {
                val item = write(file,takenMillis,rotation)
                prefs.edit().putString("last", item.uri.toString()).putString("mime",item.mime).apply()
                mutableLatest.value = item
                mutableError.value = null
            } catch (_: Exception) {
                mutableError.value = "Saved privately. Gallery copy failed. Export the original from the menu."
            } finally {
                synchronized(mutableSaving) { mutableSaving.value-- }
            }
        }
    }

    internal fun write(file: File, takenMillis: Long, rotation: Int): GalleryItem {
        check(file.isFile && file.length() > 0)
        val video = file.name == "video.mp4"
        require(video || (file.extension == "jpg" && file.parentFile?.name == "images"))
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = metadata(file,takenMillis)
        val mime = values.getAsString(MediaStore.MediaColumns.MIME_TYPE)
        val uri = checkNotNull(resolver.insert(collection, values))
        try {
            checkNotNull(resolver.openOutputStream(uri,"w")).use { output ->
                file.inputStream().use { check(it.copyTo(output,128 * 1024) == file.length()) }
            }
            if (!video && rotation != 0) {
                // CameraX in-memory JPEGs may carry rotation only on ImageProxy.
                resolver.openFileDescriptor(uri,"rw")?.use {
                    val exif = ExifInterface(it.fileDescriptor)
                    if (exif.rotationDegrees != rotation) {
                        exif.resetOrientation()
                        exif.rotate(rotation)
                        exif.saveAttributes()
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) }
                check(resolver.update(uri,ready,null,null) == 1)
            } else resolver.notifyChange(uri,null)
            return GalleryItem(uri,mime)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri,null,null) }
            throw error
        }
    }

    fun close() { queue.shutdown() }

    companion object {
        internal fun metadata(file: File, takenMillis: Long): ContentValues {
            val video = file.name == "video.mp4"
            val id = if (video) file.parentFile!!.name else file.nameWithoutExtension
            val name = "FT_${takenMillis}_${id.take(8)}.${if (video) "mp4" else "jpg"}"
            val folder = Environment.DIRECTORY_DCIM + "/Field Twin"
            return ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,name)
                put(MediaStore.MediaColumns.MIME_TYPE,if (video) "video/mp4" else "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN,takenMillis)
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH,"$folder/")
                    put(MediaStore.MediaColumns.IS_PENDING,1)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStorageDirectory(), folder)
                    check(dir.isDirectory || dir.mkdirs())
                    @Suppress("DEPRECATION")
                    put(MediaStore.MediaColumns.DATA, File(dir,name).absolutePath)
                }
            }
        }
    }
}
