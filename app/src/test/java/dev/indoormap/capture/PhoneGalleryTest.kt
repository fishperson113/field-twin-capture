package dev.indoormap.capture

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class PhoneGalleryTest {
    @get:Rule val temp = TemporaryFolder()

    private class Store(val destination: File) : ContentProvider() {
        val actions = mutableListOf<String>()
        var fail = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "video/mp4"
        override fun query(uri: Uri, p: Array<out String>?, s: String?, args: Array<out String>?, order: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            actions.add("insert " + values!!.getAsInteger("is_pending"))
            return Uri.withAppendedPath(uri,"42")
        }
        override fun update(uri: Uri, values: ContentValues?, s: String?, args: Array<out String>?): Int {
            actions.add("publish " + values!!.getAsInteger("is_pending"))
            return if (fail) 0 else 1
        }
        override fun delete(uri: Uri, s: String?, args: Array<out String>?): Int {
            actions.add("delete")
            return 1
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(destination,ParcelFileDescriptor.parseMode(mode))
    }

    @Test fun mediaGoesToCameraAlbumWithCaptureTime() {
        for ((path,mime) in listOf("images/photo.jpg" to "image/jpeg","session/video.mp4" to "video/mp4")) {
            val values = PhoneGallery.metadata(File(temp.root,path),1234)
            assertEquals("DCIM/Field Twin/",values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
            assertEquals(1234L,values.getAsLong(MediaStore.Images.Media.DATE_TAKEN).toLong())
            assertEquals(mime,values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
            assertEquals(1,values.getAsInteger(MediaStore.MediaColumns.IS_PENDING).toInt())
        }
    }

    @Test fun galleryReceivesReadOnlyContentUri() {
        val item = GalleryItem(Uri.parse("content://media/external/video/media/42"),"video/mp4")
        val intent = item.viewIntent()
        assertEquals(Intent.ACTION_VIEW,intent.action)
        assertEquals(item.uri,intent.data)
        assertEquals(item.mime,intent.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,intent.flags)
    }

    @Test fun pendingCopiesPublishOnlyAfterWriteAndCleanupOnFailure() {
        val destination = temp.newFile()
        val store = Store(destination)
        val context = RuntimeEnvironment.getApplication()
        store.attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, store)
        val gallery = PhoneGallery(context)
        val input = temp.newFile("video.mp4").apply { writeText("test bytes") }
        try {
            val item = gallery.write(input,500,0)
            assertEquals("video/mp4",item.mime)
            assertEquals(listOf("insert 1","publish 0"),store.actions)
            assertEquals("test bytes",destination.readText())
            store.fail = true
            assertTrue(runCatching { gallery.write(input,500,0) }.isFailure)
            assertEquals("delete", store.actions.last())
            assertEquals("test bytes",input.readText())
            store.actions.clear()
            assertTrue(runCatching { gallery.write(temp.newFile("imu.jsonl").apply { writeText("{}") },100,0) }.isFailure)
            assertTrue(store.actions.isEmpty())
        } finally { gallery.close() }
    }
}
