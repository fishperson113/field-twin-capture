package dev.indoormap

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.os.Bundle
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
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.Preview
import dev.indoormap.capture.VideoStamp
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
private val Chip = Color(0xB6000000)

class MainActivity : ComponentActivity() {
    private lateinit var currentModel: SurveyViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val model: SurveyViewModel = viewModel()
            currentModel = model
            MaterialTheme(colorScheme = darkColorScheme(primary = Mint, background = Color.Black)) { CameraScreen(model) }
        }
    }
    override fun onResume() {
        super.onResume()
        if (::currentModel.isInitialized) currentModel.gallery.refresh()
    }
    override fun onStop() {
        if (::currentModel.isInitialized && !isChangingConfigurations) currentModel.leaveForeground()
        super.onStop()
    }
}

private data class CameraTools(val photo: ImageCapture?, val video: Recorder?, val canFlip: Boolean = false)

@Composable
private fun GalleryShortcut(model: SurveyViewModel, enabled: Boolean) {
    val context = LocalContext.current
    val latest by model.gallery.latest.collectAsStateWithLifecycle()
    val pending by model.archives.saving.collectAsStateWithLifecycle()
    val saving = pending.size
    val thumbnail by produceState<android.graphics.Bitmap?>(null, latest) {
        value = null
        val item = latest
        if (item != null) value = withContext(Dispatchers.IO) { model.gallery.thumbnail(item) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,context.contentResolver.getType(uri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { model.message("No viewer installed for this file") }
    }
    Box(Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .12f))
        .semantics { contentDescription = "Open phone gallery" }
        .clickable(enabled = enabled && saving == 0, role = Role.Button) {
            val opened = latest?.let { runCatching { context.startActivity(it.viewIntent()) }.isSuccess } == true
            if (!opened) runCatching {
                context.startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN,Intent.CATEGORY_APP_GALLERY))
            }.onFailure {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            }
        }, contentAlignment = Alignment.Center) {
        val bitmap = thumbnail
        if (saving > 0) CircularProgressIndicator(Modifier.size(20.dp),color = Color.White,strokeWidth = 2.dp)
        else if (bitmap != null) Image(bitmap.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale = ContentScale.Crop)
        else Icon(painterResource(R.drawable.ic_gallery),null,tint = Color.White)
    }
}

@Composable
private fun CameraScreen(model: SurveyViewModel) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val galleryError by model.gallery.error.collectAsStateWithLifecycle()
    val archiveError by model.archives.error.collectAsStateWithLifecycle()
    val saving by model.archives.saving.collectAsStateWithLifecycle()
    val name by model.landmarkName.collectAsStateWithLifecycle()
    val active = state.recording
    val free = !busy && !state.photoPending && !state.stopping
    var mode by rememberSaveable { mutableStateOf(Mode.VIDEO) }
    var front by rememberSaveable { mutableStateOf(false) }
    var tools by remember { mutableStateOf(CameraTools(null,null)) }
    var menu by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var marker by remember { mutableStateOf(false) }
    var mic by rememberSaveable { mutableStateOf(true) }
    var showTime by remember { mutableStateOf(model.stamp) }
    var saveMedia by remember { mutableStateOf(model.gallery.enabled) }
    fun granted(key: String) = ContextCompat.checkSelfPermission(context, key) == PackageManager.PERMISSION_GRANTED
    var camera by remember { mutableStateOf(granted(Manifest.permission.CAMERA)) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }
    LaunchedEffect(Unit) { if (!camera) askCamera.launch(Manifest.permission.CAMERA) }
    val ready = when(mode) {
        Mode.PHOTO -> tools.photo != null
        Mode.VIDEO -> tools.video != null
    }
    fun capture(sound: Boolean) {
        if (ready && !active && free) model.start(mode,sound,tools.video,tools.photo)
    }
    var startAfterPermission by remember { mutableStateOf(false) }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        mic = it
        if (startAfterPermission) capture(it)
        startAfterPermission = false
        if (!it) model.message("Microphone off")
    }
    fun begin() {
        if (mode != Mode.PHOTO && mic && !granted(Manifest.permission.RECORD_AUDIO)) {
            startAfterPermission = true
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        } else capture(mic)
    }
    val askStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        saveMedia = it
        model.gallery.enable(it)
        if (!it) model.message("Private ZIP only · use Share to send it")
        begin()
    }
    fun share(ids: List<String>) {
        menu = false
        sharing = false
        model.share(ids) { context.startActivity(it) }
    }
    DisposableEffect(active) {
        val window = (context as? Activity)?.window
        if (active) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val canShoot = free && (if (active) state.mode != Mode.PHOTO else ready)
    val inVideo = active && state.mode == Mode.VIDEO
    var notice by remember { mutableStateOf("") }
    LaunchedEffect(state.message,galleryError,archiveError) {
        notice = archiveError ?: galleryError ?: state.message.takeUnless { it == "Saved on device" || it == "Photo saved" }.orEmpty()
        if (notice.isNotEmpty()) { delay(3800); notice = "" }
    }
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (camera) {
                CameraPanel(model,mode,front,showTime,{ tools = it },Modifier.fillMaxSize())
            } else {
                Button(onClick = { askCamera.launch(Manifest.permission.CAMERA) }, modifier = Modifier.align(Alignment.Center)) {
                    Text("Allow camera")
                }
            }
            Box(Modifier.fillMaxWidth().padding(14.dp)) {
                if (mode != Mode.PHOTO) {
                    val liveMic = if (active) state.audioRecording else mic
                    IconButton(modifier = Modifier.background(Chip,CircleShape),enabled = !active && free,onClick = {
                        if (mic) mic = false
                        else if (granted(Manifest.permission.RECORD_AUDIO)) mic = true
                        else askMic.launch(Manifest.permission.RECORD_AUDIO)
                    }) {
                        Icon(painterResource(if (liveMic) R.drawable.ic_mic else R.drawable.ic_muted),
                            if (liveMic) "Microphone on" else "Microphone off",tint = if (liveMic) Color.White else Red)
                    }
                }
                if (active && mode != Mode.PHOTO) {
                    Row(Modifier.align(Alignment.Center).background(Chip,CircleShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(9.dp).background(Red,CircleShape))
                        val seconds = state.videoNs / 1_000_000_000L
                        Text("  %02d:%02d".format(seconds / 60,seconds % 60),color = Color.White,fontWeight = FontWeight.Bold)
                    }
                }
                Box(Modifier.align(Alignment.CenterEnd)) {
                    if (!active) {
                        IconButton(modifier = Modifier.background(Chip,CircleShape), enabled = free, onClick = { menu = true }) {
                            Icon(painterResource(R.drawable.ic_more),"Camera options",tint = Color.White)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Share captures…") }, enabled = state.sessions.isNotEmpty(),
                                onClick = { menu = false; selected = emptySet(); sharing = true })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Save to gallery") },
                                trailingIcon = { Switch(checked = saveMedia, onCheckedChange = null) },
                                onClick = { saveMedia = !saveMedia; model.gallery.enable(saveMedia) })
                            DropdownMenuItem(text = { Text("Stamp photos & videos") },
                                trailingIcon = { Switch(checked = showTime, onCheckedChange = null) },
                                onClick = { showTime = !showTime; model.stamp = showTime; menu = false })
                        }
                    } else if (mode != Mode.PHOTO) IconButton(modifier = Modifier.background(Chip,CircleShape),
                        enabled = free, onClick = { marker = true }) {
                        Icon(painterResource(R.drawable.ic_marker),"Mark a place",tint = Color.White)
                    }
                }
            }
            if (!active) {
                val latest = state.sessions.firstOrNull()
                if (latest != null) Box(Modifier.align(Alignment.BottomEnd).padding(14.dp)) {
                    IconButton(modifier = Modifier.background(Chip, CircleShape),
                        enabled = free && latest.id !in saving, onClick = { share(listOf(latest.id)) }) {
                        if (latest.id in saving) CircularProgressIndicator(Modifier.size(22.dp), color = Mint, strokeWidth = 2.dp)
                        else Icon(painterResource(R.drawable.ic_share), "Share latest ZIP", tint = Color.White)
                    }
                }
            }
            if (showTime) Box(Modifier.align(Alignment.BottomStart).padding(14.dp)
                .background(Chip,RoundedCornerShape(8.dp)).padding(horizontal = 10.dp,vertical = 5.dp)) {
                Column {
                    ClockLabel()
                    if (active && state.readings.isNotEmpty()) Text(state.readings, fontSize = 11.sp, color = Mint)
                }
            }
            if (notice.isNotEmpty()) Text(notice,Modifier.align(Alignment.BottomCenter).padding(horizontal = 18.dp,vertical = 62.dp)
                .background(Chip,RoundedCornerShape(12.dp)).padding(12.dp),color = Color.White,fontSize = 14.sp)
            if (busy) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
        Row(Modifier.fillMaxWidth().height(54.dp), horizontalArrangement = Arrangement.Center) {
            for (choice in Mode.entries) {
                if (!active || mode == choice) TextButton(enabled = !active && free, onClick = { mode = choice }) {
                    Text(choice.name,color = if (mode == choice) Mint else Color.LightGray, fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp, fontSize = 13.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 22.dp),verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f),contentAlignment = Alignment.Center) {
                if (!active) GalleryShortcut(model,free)
            }
            Box(Modifier.size(80.dp).clip(CircleShape)
                .border(3.dp, if (canShoot) Color.White else Color.Gray, CircleShape)
                .semantics { contentDescription = if (active) "Stop and save" else if (mode == Mode.PHOTO) "Take photo" else "Start recording" }
                .clickable(enabled = canShoot, role = Role.Button) {
                    if (active) model.finish()
                    else if (Build.VERSION.SDK_INT < 29 &&
                        !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    else begin()
                },contentAlignment = Alignment.Center) {
                Box(Modifier.size(if (active) 32.dp else 66.dp).background(
                    if (!canShoot) Color.DarkGray else if (mode == Mode.PHOTO) Color.White else Red,
                    if (active) RoundedCornerShape(7.dp) else CircleShape))
            }
            Box(Modifier.weight(1f),contentAlignment = Alignment.Center) {
                if (inVideo && tools.photo != null) {
                    IconButton(enabled = free, onClick = { tools.photo?.let { model.photo(it) } }) {
                        Box(Modifier.size(40.dp).background(if (free) Color.White else Color.Gray,CircleShape)
                            .semantics { contentDescription = "Take photo during video" })
                    }
                } else if (!active && tools.canFlip) {
                    IconButton(modifier = Modifier.size(52.dp).background(Color.White.copy(alpha = .12f),CircleShape),
                        enabled = free, onClick = { front = !front }) {
                        Icon(painterResource(R.drawable.ic_flip),"Switch camera",tint = Color.White, modifier = Modifier.size(28.dp))
                    }
                }
            }
        }
    }
    if (sharing) AlertDialog(onDismissRequest = { sharing = false },
        title = { Text("Share captures") }, text = {
            Column {
                Text("One ZIP per capture, including sound and sensor logs when recorded.", fontSize = 13.sp)
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(state.sessions, key = { it.id }) { session ->
                        val checked = session.id in selected
                        Row(Modifier.fillMaxWidth().clickable(enabled = session.id !in saving) {
                            selected = if (checked) selected - session.id else selected + session.id
                        }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, onCheckedChange = null, enabled = session.id !in saving)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(session.site)
                                Text(if (session.id in saving) "Saving ZIP…" else session.status, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            TextButton(enabled = free && selected.isNotEmpty(), onClick = { share(selected.toList()) }) {
                Text("Share (${selected.size})")
            }
        }, dismissButton = { TextButton(onClick = { sharing = false }) { Text("Cancel") } })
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
    Text(format.format(time),fontSize = 14.sp,color = Color.White,fontWeight = FontWeight.Medium)
}

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
@Composable
private fun CameraPanel(model: SurveyViewModel, mode: Mode, front: Boolean, stamp: Boolean, onReady: (CameraTools) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    DisposableEffect(owner,mode,front,stamp) {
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
        val recorder = if (mode == Mode.VIDEO) Recorder.Builder().setQualitySelector(
            QualitySelector.fromOrderedList(listOf(Quality.FHD,Quality.HD,Quality.SD),FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))).build() else null
        val video = recorder?.let { VideoCapture.withOutput(it) }
        val overlay = if (video != null && stamp) VideoStamp({ model.state.value }) {
            model.message("Video stamp unavailable · turn off stamps and retry")
        } else null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!disposed) try {
                val system = future.get()
                provider = system
                val hasBack = system.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                val hasFront = system.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                val selector = if (hasBack && (!front || !hasFront)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                preview.setSurfaceProvider(view.surfaceProvider)
                var supportsPhoto = true
                fun bind(includePhoto: Boolean): androidx.camera.core.Camera {
                    val group = UseCaseGroup.Builder().addUseCase(preview)
                    if (includePhoto) group.addUseCase(photo)
                    if (video != null) group.addUseCase(video)
                    if (overlay != null) group.addEffect(overlay.effect)
                    return system.bindToLifecycle(owner, selector, group.build())
                }
                val bound = try { bind(true) }
                catch (error: IllegalArgumentException) {
                    if (video == null) throw error
                    supportsPhoto = false
                    system.unbind(preview,video,photo)
                    bind(false)
                }
                val info = Camera2CameraInfo.from(bound.cameraInfo)
                val source = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                overlay?.realtime = source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                val meta = JSONObject().put("available", true).put("camera_id", info.cameraId)
                    .put("timestamp_realtime", source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                    .put("timestamp_source", source ?: JSONObject.NULL)
                    .put("intrinsics_status", "hardware_metadata_only_not_calibrated_for_output")
                    .put("camera_to_device_extrinsics", JSONObject.NULL)
                info.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.let { values -> meta.put("hardware_intrinsics", JSONArray(values.map { it.toDouble() })) }
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { meta.put("active_array_rect", it.flattenToString()) }
                model.cameraInfo(meta)
                onReady(CameraTools(if (supportsPhoto) photo else null, recorder, hasFront && hasBack))
            } catch (error: Exception) {
                model.message("Camera unavailable: ${error.message}")
                onReady(CameraTools(null,null))
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { disposed = true; onReady(CameraTools(null,null)); provider?.unbind(*listOfNotNull(preview, photo, video).toTypedArray()); overlay?.close() }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
