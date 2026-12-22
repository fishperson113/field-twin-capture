package dev.indoormap.capture

import android.app.Application
import android.net.Uri
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.video.Recorder
import java.util.concurrent.Executors
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class SurveyViewModel(application: Application) : AndroidViewModel(application) {
    private val recorder = AndroidCaptureRepository(application)
    val state = recorder.state
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val photos = Executors.newSingleThreadExecutor()
    val landmarkName = MutableStateFlow("")
    private var pendingExport: File? = null
    init { viewModelScope.launch { recorder.refresh() } }
    private fun task(action: suspend () -> Unit) {
        if (mutableBusy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try { action() } catch (e: Exception) { recorder.message("Lỗi: ${e.message}") }
            finally { mutableBusy.value = false }
        }
    }
    fun start(mode: Mode, audio: Boolean, video: Recorder?, camera: ImageCapture?) = task {
        try {
            recorder.start(mode, audio && mode != Mode.PHOTO, video)
            if (mode == Mode.PHOTO) photo(checkNotNull(camera))
        }
        catch (e: Exception) { runCatching { recorder.finish(true) }; throw e }
    }
    fun landmark(revisit: Boolean) = task { recorder.landmark(landmarkName.value, revisit) }
    fun finish() = task { recorder.finish() }
    fun leaveForeground() {
        viewModelScope.launch { runCatching { recorder.finish(true) }.onFailure { recorder.message("Dừng phiên lỗi: ${it.message}") } }
    }
    fun cameraInfo(info: JSONObject) { recorder.setCameraInfo(info) }
    fun message(text: String) { recorder.message(text) }
    fun frame(ns: Long) = recorder.frame(ns)
    fun photo(camera: ImageCapture) {
        val single = state.value.mode == Mode.PHOTO
        val (id, requested) = recorder.beginPhoto()
        fun done() {
            if (single) viewModelScope.launch { recorder.finish() }
        }
        try {
            camera.takePicture(photos, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    recorder.savePhoto(id, requested, image)
                    done()
                }
                override fun onError(exception: ImageCaptureException) {
                    recorder.photoFailed(exception.message ?: "Camera error")
                    if (single) viewModelScope.launch { recorder.finish(true) }
                }
            })
        } catch (e: Exception) {
            recorder.photoFailed(e.message ?: "Camera error")
            if (single) viewModelScope.launch { recorder.finish(true) }
        }
    }
    fun prepareExport(id: String, ready: (String) -> Unit) = task {
        pendingExport = recorder.export(id)
        ready("field-twin-$id.zip")
    }
    fun writeExport(uri: Uri?) {
        val file = pendingExport ?: return
        pendingExport = null
        if (uri == null) { file.delete(); recorder.message("Đã hủy xuất; session vẫn lưu trên máy"); return }
        task {
            withContext(Dispatchers.IO) {
                try {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri) ?: error("Không mở được đích xuất")
                    out.use { output -> file.inputStream().use { it.copyTo(output) } }
                } finally { file.delete() } // Only the generated cache ZIP; original session remains intact.
            }
            recorder.message("Đã xuất ZIP; session gốc vẫn lưu trên máy.")
        }
    }
    override fun onCleared() { recorder.close(); photos.shutdown() }
}
