package dev.indoormap.capture

import android.app.Application
import android.content.Intent
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.video.Recorder
import java.util.concurrent.Executors
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

class SurveyViewModel(application: Application) : AndroidViewModel(application) {
    private val recorder = AndroidCaptureRepository(application)
    val state = recorder.state
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val photos = Executors.newSingleThreadExecutor()
    val landmarkName = MutableStateFlow("")
    val archives = recorder.archives
    private val settings = application.getSharedPreferences("camera", Application.MODE_PRIVATE)
    var stamp: Boolean
        get() = settings.getBoolean("stamp", true)
        set(value) { settings.edit().putBoolean("stamp", value).apply() }
    init { viewModelScope.launch { recorder.refresh() } }
    private fun task(action: suspend () -> Unit) {
        if (mutableBusy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try { action() } catch (e: Exception) { recorder.message("Error · ${e.message}") }
            finally { mutableBusy.value = false }
        }
    }
    fun start(mode: Mode, audio: Boolean, video: Recorder?, camera: ImageCapture?) = task {
        try {
            recorder.start(mode, audio && mode != Mode.PHOTO, video, stamp)
            if (mode == Mode.PHOTO) photo(checkNotNull(camera))
        }
        catch (e: Exception) { runCatching { recorder.finish(true) }; throw e }
    }
    fun landmark(revisit: Boolean) = task { recorder.landmark(landmarkName.value, revisit) }
    fun finish() = task { recorder.finish() }
    fun leaveForeground() {
        viewModelScope.launch { runCatching { recorder.finish(true) }.onFailure { recorder.message("Could not stop capture · ${it.message}") } }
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
    fun preview(id: String, launch: (Intent) -> Unit) = task { launch(archives.preview(id).viewIntent()) }
    fun share(ids: List<String>, launch: (Intent) -> Unit) = task {
        launch(Intent.createChooser(archives.share(ids), "Share capture"))
    }
    override fun onCleared() { recorder.close(); photos.shutdown() }
}
