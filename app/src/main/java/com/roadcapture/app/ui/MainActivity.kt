package com.roadcapture.app.ui

import android.Manifest
import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadcapture.app.BuildConfig
import com.roadcapture.app.RoadApp
import com.roadcapture.app.record.DriveRepository
import com.roadcapture.app.record.DriveSummary
import com.roadcapture.app.record.HudState
import com.roadcapture.app.record.RecordingController
import com.roadcapture.core.CheckResult
import com.roadcapture.core.checkSession
import com.roadcapture.core.formatBytes
import com.roadcapture.core.jsonInt
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = (application as RoadApp).controller
        setContent {
            MaterialTheme(colorScheme = colors) {
                RoadCaptureApp(controller)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as RoadApp).controller.setUiVisible(true)
    }

    override fun onStop() {
        (application as RoadApp).controller.setUiVisible(false)
        super.onStop()
    }
}

private val colors = darkColorScheme(
    background = Color(0xFF0E1116),
    surface = Color(0xFF1A1F27),
    primary = Color(0xFF1F8A4C),
    onPrimary = Color.White,
    error = Color(0xFFC62828),
    onBackground = Color.White,
    onSurface = Color.White,
)

private sealed interface Screen {
    data object Record : Screen
    data object Drives : Screen
    data class Report(val dir: File) : Screen
}

@Composable
private fun RoadCaptureApp(controller: RecordingController) {
    val context = LocalContext.current
    val hud by controller.hud.collectAsStateWithLifecycle()
    val prompts by controller.prompts.collectAsStateWithLifecycle()
    var screen by remember { mutableStateOf<Screen>(Screen.Record) }
    var granted by remember { mutableStateOf(controller.hasRequiredPermissions()) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        granted = controller.hasRequiredPermissions()
        if (granted) controller.onPermissionsReady()
    }
    val needed = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }
    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(needed) else controller.onPermissionsReady()
    }
    BackHandler(enabled = screen !is Screen.Record) { screen = Screen.Record }
    Box(Modifier.fillMaxSize().background(Color(0xFF0E1116))) {
        when (val current = screen) {
            Screen.Record -> RecordScreen(
                controller = controller,
                hud = hud,
                granted = granted,
                onRequestPermissions = { permissionLauncher.launch(needed) },
                onOpenDrives = { screen = Screen.Drives },
            )
            Screen.Drives -> DrivesScreen(
                activeName = controller.activeSessionName(),
                onBack = { screen = Screen.Record },
                onOpen = { screen = Screen.Report(it) },
            )
            is Screen.Report -> ReportScreen(dir = current.dir, onBack = { screen = Screen.Drives })
        }
    }
    if (prompts.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = controller::dismissWarnings,
            title = { Text("Check before you start") },
            text = { Text(prompts.joinToString("\n\n")) },
            confirmButton = {
                TextButton(onClick = {
                    controller.dismissWarnings()
                    controller.startFromUser(ignoreWarnings = true)
                }) { Text("Start anyway") }
            },
            dismissButton = {
                TextButton(onClick = controller::dismissWarnings) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RecordScreen(
    controller: RecordingController,
    hud: HudState,
    granted: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenDrives: () -> Unit,
) {
    val view = LocalView.current
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("ROAD CAPTURE", color = Color(0xFFF5B942), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(
            if (hud.recording) hud.modeLabel.ifBlank { "Starting" } else "Ready",
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(12.dp))
        if (!hud.recording) {
            PreviewPane(controller)
            Spacer(Modifier.height(12.dp))
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            if (maxWidth > 640.dp) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatsGrid(hud, Modifier.weight(1f))
                    Controls(controller, hud, granted, onRequestPermissions, onOpenDrives, Modifier.weight(1f)) {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    StatsGrid(hud, Modifier.fillMaxWidth())
                    Spacer(Modifier.height(12.dp))
                    Controls(controller, hud, granted, onRequestPermissions, onOpenDrives, Modifier.fillMaxWidth()) {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
            }
        }
        Text(
            "v${BuildConfig.VERSION_NAME}  ·  stays on this phone",
            color = Color(0xFF6C7684),
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun PreviewPane(controller: RecordingController) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        controller.setPreviewTexture(st)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        controller.clearPreviewTexture(st)
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
    )
}

@Composable
private fun StatsGrid(hud: HudState, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat(
                "GPS",
                when {
                    !hud.locationEnabled -> "OFF"
                    !hud.hasFix || hud.gpsAccuracyM == null -> "NO FIX"
                    else -> String.format(Locale.US, "%.1f m", hud.gpsAccuracyM)
                },
                if (hud.hasFix && (hud.gpsAccuracyM ?: 99.0) <= 5.0) Color(0xFF7DDEA0) else Color(0xFFFF8A80),
                Modifier.weight(1f),
            )
            Stat(
                "SPEED",
                if (hud.speedMps == null) "—" else String.format(Locale.US, "%.0f km/h", hud.speedMps * 3.6),
                Color.White,
                Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("TIME", RecordingController.formatElapsed(hud.elapsedSec), Color.White, Modifier.weight(1f))
            Stat("FREE", formatBytes(hud.freeBytes), Color.White, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat(
                "BATTERY",
                if (hud.batteryPct < 0) "—" else "${hud.batteryPct}%",
                Color.White,
                Modifier.weight(1f),
            )
            Stat(
                "TEMP",
                if (hud.tempC == null) "—" else String.format(Locale.US, "%.1f °C", hud.tempC),
                if ((hud.tempC ?: 0f) >= 42f) Color(0xFFFF8A80) else Color.White,
                Modifier.weight(1f),
            )
        }
        if (hud.thermal.isNotBlank() && hud.thermal != "none") {
            Text("Thermal ${hud.thermal}", color = Color(0xFF9AA4B2), fontSize = 13.sp)
        }
        hud.error?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 16.sp) }
        hud.info?.let { Text(it, color = Color(0xFF7DDEA0), fontSize = 16.sp) }
    }
}

@Composable
private fun Stat(label: String, value: String, valueColor: Color, modifier: Modifier) {
    Column(
        modifier.background(Color(0xFF1A1F27), RoundedCornerShape(12.dp)).padding(12.dp),
    ) {
        Text(label, color = Color(0xFF9AA4B2), fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text(value, color = valueColor, fontSize = 28.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Controls(
    controller: RecordingController,
    hud: HudState,
    granted: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenDrives: () -> Unit,
    modifier: Modifier,
    haptic: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!granted) {
            Text("Camera and precise location are required. Nothing is uploaded.", color = Color.White)
            Button(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text("Grant permissions")
            }
            TextButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                )
            }) { Text("Open settings") }
        }
        Button(
            onClick = {
                haptic()
                if (hud.recording && !hud.saving) controller.requestStop("user")
                else controller.startFromUser(ignoreWarnings = false)
            },
            enabled = granted && !hud.saving,
            modifier = Modifier.fillMaxWidth().height(104.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (hud.recording) Color(0xFFC62828) else Color(0xFF1F8A4C),
            ),
        ) {
            Text(
                when {
                    hud.saving -> "SAVING"
                    hud.recording -> "STOP"
                    else -> "START"
                },
                fontSize = 34.sp,
                fontWeight = FontWeight.Black,
            )
        }
        Button(
            onClick = {
                haptic()
                controller.mark()
            },
            enabled = hud.recording && !hud.saving,
            modifier = Modifier.fillMaxWidth().height(88.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF5B942), contentColor = Color(0xFF1A1404)),
        ) {
            Text("MARK  ${hud.markCount}", fontSize = 30.sp, fontWeight = FontWeight.Black)
        }
        TextButton(onClick = onOpenDrives, modifier = Modifier.fillMaxWidth()) {
            Text("Drives", fontSize = 18.sp)
        }
    }
}

@Composable
private fun DrivesScreen(activeName: String?, onBack: () -> Unit, onOpen: (File) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var drives by remember { mutableStateOf<List<DriveSummary>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<File?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val dir = pending
        if (uri != null && dir != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { DriveRepository.export(context, dir, uri) }
                }
                message = result.fold(
                    { "Copied $it files from ${dir.name}" },
                    { "Export failed: ${it.message}" },
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        drives = withContext(Dispatchers.IO) { DriveRepository.list(context) }
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Text("Drives", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        message?.let { Text(it, color = Color(0xFF7DDEA0), modifier = Modifier.padding(vertical = 8.dp)) }
        if (drives.isEmpty()) {
            Text("No drives yet. A folder is created each time you press Start.", color = Color(0xFF9AA4B2))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(drives, key = { it.name }) { drive ->
                Column(
                    Modifier.fillMaxWidth().background(Color(0xFF1A1F27), RoundedCornerShape(12.dp)).padding(14.dp),
                ) {
                    Text(drive.name, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 16.sp)
                    Text(
                        buildString {
                            append(formatBytes(drive.bytes))
                            drive.frameCount?.let { append("   frames $it") }
                            drive.droppedFrames?.let { append("   dropped $it") }
                            drive.gpsPoints?.let { append("   gps $it") }
                            drive.imuRateHz?.let { append("   imu ${String.format(Locale.US, "%.0f", it)} Hz") }
                            if (drive.name == activeName) append("   RECORDING")
                            drive.status?.let { append("   $it") }
                        },
                        color = Color(0xFF9AA4B2),
                        fontSize = 13.sp,
                    )
                    Row {
                        TextButton(onClick = { onOpen(drive.dir) }) { Text("Check") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(
                            onClick = {
                                pending = drive.dir
                                exporter.launch(null)
                            },
                            enabled = drive.name != activeName,
                        ) { Text("Export") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportScreen(dir: File, onBack: () -> Unit) {
    var result by remember { mutableStateOf<CheckResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(dir) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val meta = File(dir, "metadata.json").takeIf { it.isFile }?.readText()
                val fps = meta?.let { jsonInt(it, "fps") } ?: 30
                checkSession(dir, fps)
            }
        }
        loaded.fold({ result = it }, { error = it.message })
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = onBack) { Text("Back") }
        Text(dir.name, color = Color.White, fontSize = 20.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(12.dp))
        when {
            error != null -> Text(error ?: "", color = Color(0xFFFF8A80))
            result == null -> Text("Checking the files…", color = Color.White)
            else -> {
                val report = result!!
                CheckLine("Frames", report.frameCount.toString())
                CheckLine("Dropped frames", report.droppedFrames.toString())
                CheckLine("Frame gaps", report.frameGapCount.toString())
                CheckLine("Max frame gap", "${report.maxFrameGapNs / 1_000_000} ms")
                CheckLine("Encoded frames", if (report.encodedFrames < 0) "—" else report.encodedFrames.toString())
                CheckLine("GPS points", report.gpsPoints.toString())
                CheckLine("GPS gaps > 2 s", report.gpsGapCount.toString())
                CheckLine("Accel samples", report.imuSamples.toString())
                CheckLine("Accel rate", String.format(Locale.US, "%.1f Hz", report.imuRateHz))
                CheckLine("Accel gaps > 100 ms", report.imuGapCount.toString())
                CheckLine("Barometer", report.baroSamples.toString())
                CheckLine("Magnetometer", report.magSamples.toString())
                CheckLine("GNSS raw rows", report.gnssRawRows.toString())
                CheckLine("Markers", report.markers.toString())
                CheckLine("Video files", if (report.videoFiles.isEmpty()) "none" else report.videoFiles.joinToString { "${it.name} (${formatBytes(it.bytes)})" })
                if (report.warnings.isEmpty()) {
                    Text("No gaps flagged.", color = Color(0xFF7DDEA0), modifier = Modifier.padding(top = 12.dp))
                } else {
                    Text("Notes", color = Color(0xFFF5B942), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                    report.warnings.forEach { note ->
                        Text("• $note", color = Color.White, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Color(0xFF9AA4B2))
        Text(value, color = Color.White, fontFamily = FontFamily.Monospace)
    }
}
