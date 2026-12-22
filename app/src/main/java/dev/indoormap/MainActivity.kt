package dev.indoormap

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.indoormap.capture.Mode
import dev.indoormap.capture.SurveyViewModel
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private val Mint = Color(0xFF9AE7C8)
private val Red = Color(0xFFFF584F)
private val Ink = Color(0xFF101615)
private val Chip = Color(0xB6000000)

class MainActivity : ComponentActivity() {
    private lateinit var currentModel: SurveyViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val model: SurveyViewModel = viewModel()
            currentModel = model
            MaterialTheme(colorScheme = darkColorScheme(primary = Mint, background = Ink)) { CameraScreen(model) }
        }
    }
    override fun onStop() {
        if (::currentModel.isInitialized && !isChangingConfigurations) currentModel.leaveForeground()
        super.onStop()
    }
}

private data class CameraTools(val photo: ImageCapture?, val video: Recorder?)

@Composable
private fun CameraScreen(model: SurveyViewModel) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val name by model.landmarkName.collectAsStateWithLifecycle()
    val active = state.recording
    val free = !busy && !state.photoPending && !state.stopping
    var mode by rememberSaveable { mutableStateOf(Mode.VIDEO) }
    var tools by remember { mutableStateOf(CameraTools(null,null)) }
    var library by rememberSaveable { mutableStateOf(false) }
    var marker by remember { mutableStateOf(false) }
    var mic by rememberSaveable { mutableStateOf(true) }
    fun granted(key: String) = ContextCompat.checkSelfPermission(context, key) == PackageManager.PERMISSION_GRANTED
    var camera by remember { mutableStateOf(granted(Manifest.permission.CAMERA)) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }
    LaunchedEffect(Unit) { if (!camera) askCamera.launch(Manifest.permission.CAMERA) }
    var startAfterPermission by remember { mutableStateOf(false) }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        mic = it
        if (startAfterPermission && !active && (mode == Mode.SENSORS || tools.video != null)) {
            model.start(mode,it,tools.video,tools.photo)
        }
        startAfterPermission = false
        if (!it) model.message("Microphone off · video will be silent")
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { model.writeExport(it) }
    fun export(id: String) {
        library = false
        model.prepareExport(id) { exporter.launch(it) }
    }
    DisposableEffect(active) {
        val window = (context as? Activity)?.window
        if (active) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val ready = when(mode) {
        Mode.PHOTO -> tools.photo != null
        Mode.VIDEO -> tools.video != null
        Mode.SENSORS -> true
    }
    val canShoot = free && (if (active) state.mode != Mode.PHOTO else ready)
    Column(Modifier.fillMaxSize().background(Ink).systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(54.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Field Twin", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
            Text("  Capture", color = Mint, fontSize = 19.sp)
            Spacer(Modifier.weight(1f))
            if (mode != Mode.PHOTO) {
                TextButton(enabled = !active && free, onClick = {
                    if (mic) mic = false
                    else if (granted(Manifest.permission.RECORD_AUDIO)) mic = true
                    else askMic.launch(Manifest.permission.RECORD_AUDIO)
                }) {
                    val liveMic = if (active) state.audioRecording else mic
                    Text(if (liveMic) "Mic on" else "Mic off", color = if (liveMic) Mint else Color.LightGray)
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
            if (mode == Mode.SENSORS) {
                Text("Motion & pressure", Modifier.align(Alignment.Center), color = Mint, fontSize = 24.sp)
            } else if (camera) {
                CameraPanel(model, mode, { tools = it }, Modifier.fillMaxSize())
            } else {
                Button(onClick = { askCamera.launch(Manifest.permission.CAMERA) }, modifier = Modifier.align(Alignment.Center)) {
                    Text("Allow camera")
                }
            }
            if (active) {
                Row(Modifier.align(Alignment.TopCenter).padding(12.dp).background(Chip,CircleShape)
                    .padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(9.dp).background(Red,CircleShape))
                    val seconds = (if (mode == Mode.VIDEO) state.videoNs else SystemClock.elapsedRealtimeNanos() - state.startNs) / 1_000_000_000L
                    Text("  %02d:%02d".format(seconds / 60,seconds % 60),color = Color.White,fontWeight = FontWeight.Bold)
                }
            }
            Column(Modifier.align(Alignment.BottomStart).padding(12.dp).background(Chip,RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp,vertical = 8.dp)) {
                ClockLabel()
                Text(when {
                    active -> "Sensors · ${state.sampleCount} samples   /   ${state.photoCount} photos"
                    mode == Mode.PHOTO -> "Original JPEG + sensors"
                    !mic -> "Sensors · microphone off"
                    else -> "Sensors · microphone enabled on permission"
                },color = Mint,fontSize = 12.sp)
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.message.isNotBlank()) Text(state.message,Modifier.padding(start = 18.dp,top = 6.dp,end = 18.dp),
            color = Color.LightGray,fontSize = 12.sp, maxLines = 2)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            for (choice in listOf(Mode.PHOTO,Mode.VIDEO,Mode.SENSORS)) {
                TextButton(enabled = !active && free, onClick = { mode = choice }) {
                    Text(choice.name, color = if (mode == choice) Mint else Color.Gray, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 16.dp),verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (active) TextButton(enabled = free && mode != Mode.PHOTO, onClick = { marker = true }) { Text("Mark") }
                else TextButton(enabled = free, onClick = { library = true }) { Text("Library") }
            }
            Box(Modifier.size(80.dp).clip(CircleShape)
                .border(3.dp, if (canShoot) Color.White else Color.Gray, CircleShape)
                .semantics { contentDescription = if (active) "Stop and save" else if (mode == Mode.PHOTO) "Take photo" else "Start recording" }
                .clickable(enabled = canShoot, role = Role.Button) {
                    if (active) model.finish()
                    else if (mode != Mode.PHOTO && mic && !granted(Manifest.permission.RECORD_AUDIO)) {
                        startAfterPermission = true
                        askMic.launch(Manifest.permission.RECORD_AUDIO)
                    } else model.start(mode, mic, tools.video, tools.photo)
                }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(if (active) 32.dp else 66.dp).background(
                    if (!canShoot) Color.DarkGray else if (mode == Mode.PHOTO) Color.White else Red,
                    if (active) RoundedCornerShape(7.dp) else CircleShape))
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (active && mode == Mode.VIDEO && tools.photo != null) {
                    TextButton(enabled = free, onClick = { tools.photo?.let { model.photo(it) } }) { Text("Photo") }
                } else if (!active) {
                    val last = state.sessions.firstOrNull()
                    TextButton(enabled = free && last != null, onClick = { last?.let { export(it.id) } }) { Text("Export") }
                }
            }
        }
    }
    if (library) AlertDialog(onDismissRequest = { library = false },
        title = { Text("Saved captures") }, text = {
            if (state.sessions.isEmpty()) Text("Your photos and recordings will appear here.")
            else LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(state.sessions,key = { it.id }) { session ->
                    TextButton(enabled = free, onClick = { export(session.id) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) { Text(session.site); Text(session.status,color = Color.LightGray,fontSize = 12.sp) }
                        Text("ZIP")
                    }
                }
            }
        },confirmButton = { TextButton(onClick = { library = false }) { Text("Close") } })
    if (marker && active) AlertDialog(onDismissRequest = { marker = false },
        title = { Text("Mark a place") }, text = { OutlinedTextField(name,{ model.landmarkName.value = it },label = { Text("Label") }) },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { model.landmark(false); marker = false }) { Text("Mark") } },
        dismissButton = { TextButton(enabled = name.isNotBlank(), onClick = { model.landmark(true); marker = false }) { Text("Revisit") } })
}

@Composable
private fun ClockLabel() {
    val format = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm:ss") }
    var time by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(Unit) { while (true) { time = LocalDateTime.now(); delay(500) } }
    Text(format.format(time),fontSize = 18.sp,color = Color.White,fontWeight = FontWeight.Medium)
}

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
@Composable
private fun CameraPanel(model: SurveyViewModel, mode: Mode, onReady: (CameraTools) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    DisposableEffect(owner,mode) {
        var disposed = false
        var provider: ProcessCameraProvider? = null
        val builder = Preview.Builder()
        Camera2Interop.Extender(builder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { model.frame(it) }
            }
        })
        val preview = builder.build()
        val photo = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
        val recorder = Recorder.Builder().setQualitySelector(
            QualitySelector.fromOrderedList(listOf(Quality.FHD,Quality.HD,Quality.SD),FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))).build()
        val video = VideoCapture.withOutput(recorder)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!disposed) try {
                val system = future.get()
                provider = system
                val selector = if (system.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                preview.setSurfaceProvider(view.surfaceProvider)
                var supportsPhoto = true
                val bound = if (mode == Mode.PHOTO) system.bindToLifecycle(owner, selector, preview, photo)
                else try { system.bindToLifecycle(owner, selector, preview, video, photo) }
                catch (_: IllegalArgumentException) {
                    supportsPhoto = false
                    system.unbind(preview,video,photo)
                    system.bindToLifecycle(owner, selector, preview, video)
                }
                val info = Camera2CameraInfo.from(bound.cameraInfo)
                val source = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                val meta = JSONObject().put("available", true).put("camera_id", info.cameraId)
                    .put("timestamp_realtime", source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                    .put("timestamp_source", source ?: JSONObject.NULL)
                    .put("intrinsics_status", "hardware_metadata_only_not_calibrated_for_output")
                    .put("camera_to_device_extrinsics", JSONObject.NULL)
                info.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.let { values -> meta.put("hardware_intrinsics", JSONArray(values.map { it.toDouble() })) }
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { meta.put("active_array_rect", it.flattenToString()) }
                model.cameraInfo(meta)
                onReady(CameraTools(if (supportsPhoto) photo else null, if (mode == Mode.VIDEO) recorder else null))
            } catch (error: Exception) {
                model.message("Camera unavailable: ${error.message}")
                onReady(CameraTools(null,null))
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { disposed = true; onReady(CameraTools(null,null)); provider?.unbind(preview, photo, video) }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
