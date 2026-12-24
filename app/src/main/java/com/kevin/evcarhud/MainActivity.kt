package com.kevin.evcarhud

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.layout.aspectRatio
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kevin.evcarhud.ui.theme.EVCarHUDTheme

class MainActivity : ComponentActivity() {
    override fun onDestroy() {
        if (isFinishing) RunnerHolder.get(applicationContext).gps.stop()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        RunnerHolder.get(applicationContext).let { it.resumeIfNeeded(); it.gps.start() }   // quay lại từ nền: mở lại camera nếu đã dừng
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            EVCarHUDTheme {
                val ctx = LocalContext.current.applicationContext
                val runner = remember { RunnerHolder.get(ctx) }
                // Chọn video xong thì hỏi xác nhận: Chạy / Huỷ (Huỷ = quay lại như trước, camera chạy lại nếu đang chạy)
                var pendingVideo by rememberSaveable { mutableStateOf<Uri?>(null) }
                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri -> if (uri != null) pendingVideo = uri else runner.cancelPick() }
                val land = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

                // Đứng yên lâu: hạ độ sáng màn hình (chỉ trong app, không đổi cài đặt máy)
                val dimScreen = runner.dimStill && runner.dimNow && runner.running
                LaunchedEffect(dimScreen) {
                    val a = window.attributes
                    a.screenBrightness = if (dimScreen) DIM_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = a
                }

                // Xoay ngang: ẩn thanh hệ thống (vuốt mép để gọi lại), video chiếm toàn màn hình
                SideEffect {
                    val c = WindowInsetsControllerCompat(window, window.decorView)
                    if (land) {
                        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        c.hide(WindowInsetsCompat.Type.systemBars())
                    } else {
                        c.show(WindowInsetsCompat.Type.systemBars())
                    }
                }

                var showSettings by remember { mutableStateOf(false) }
                var showReview by remember { mutableStateOf(false) }
                var showCalib by remember { mutableStateOf(false) }
                var calibText by remember { mutableStateOf("") }
                var calibMsg by remember { mutableStateOf<String?>(null) }
                val camPerm = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { ok -> if (ok) runner.startCamera() else runner.status = "Chưa cấp quyền camera" }
                // Mặc định: tự mở camera (khoá xoay ngang). Video chỉ để test trong cài đặt.
                val startPerm = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { res ->
                    if (res[Manifest.permission.CAMERA] == true && !runner.cameraRequested) runner.startCamera()
                    if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true) runner.gps.start()
                }
                LaunchedEffect(Unit) {
                    if (!runner.cameraRequested && !runner.running) {
                        this@MainActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        val needCam = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                        val needLoc = !runner.gps.hasPermission()
                        if (!needCam) runner.startCamera()
                        if (!needLoc) runner.gps.start()
                        val ask = ArrayList<String>()
                        if (needCam) ask.add(Manifest.permission.CAMERA)
                        if (needLoc) ask.add(Manifest.permission.ACCESS_FINE_LOCATION)
                        if (ask.isNotEmpty()) startPerm.launch(ask.toTypedArray())
                    }
                }
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        // Khung đúng tỉ lệ ảnh: hình camera (GPU hoặc bitmap) và lớp HUD chồng khít lên nhau.
                        // Phản chiếu kính lái: lật gương cả khung để chữ đọc đúng chiều trên kính
                        Box(
                            Modifier.aspectRatio(runner.frameAspect)
                                .then(if (runner.reflect) Modifier.graphicsLayer { scaleX = -1f } else Modifier)
                        ) {
                            // Camera điện thoại và webcam USB đều vẽ hình qua GPU; key: đổi nguồn thì tạo lại (cách xoay khác nhau)
                            if (runner.gpuPreview && (runner.camKind == CamKind.PHONE || runner.camKind == CamKind.USB))
                                key(runner.camKind) { CameraTexture(runner, Modifier.fillMaxSize(), rotate = runner.camKind == CamKind.PHONE) }
                            FrameView(runner, Modifier.fillMaxSize(), ContentScale.FillBounds)
                            HudOverlay(runner, Modifier.fillMaxSize())
                        }
                        if (runner.frame == null && !runner.previewing) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(horizontal = 24.dp)
                            ) {
                                Text(runner.status, color = Color.White, fontSize = 16.sp)
                                Text(
                                    "Bấm ⚙ để chọn video hoặc chạy camera",
                                    color = Color(0xAAFFFFFF), fontSize = 14.sp,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                        }
                    }

                    // Tạm nghỉ làm mát: che khung hình, nói rõ đang dừng cảnh báo
                    if (runner.coolPause) {
                        Box(Modifier.fillMaxSize().background(Color(0xE6000000)), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                                Text("Máy quá nóng", color = Color(0xFFFF8A65), fontSize = 26.sp)
                                Text("Tạm dừng nhận diện và cảnh báo để làm mát, tự chạy lại khi pin nguội.",
                                    color = Color.White, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
                                Text(runner.coolNote, color = Color(0xAAFFFFFF), fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                    }

                    // Model đang bật mà không chạy được: nói rõ, vì cảnh báo thiếu một phần (hoặc thiếu hết)
                    val fault = listOfNotNull(
                        if (runner.commaOn && runner.commaError.isNotEmpty()) "comma.ai không chạy: không có vạch làn" else null,
                        if (runner.yoloError.isNotEmpty()) "YOLOX không chạy: không nhận được người, xe cắt đầu" else null
                    )
                    if (runner.running && !showSettings && fault.isNotEmpty()) {
                        Text(fault.joinToString("\n"), color = Color.White, fontSize = 15.sp,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                                .clip(RoundedCornerShape(12.dp)).background(Color(0xE65A3B00)).padding(horizontal = 12.dp, vertical = 8.dp))
                    }

                    if (showSettings && showReview) {
                        AlertReviewPanel(runner, land) { showReview = false }
                    } else if (showSettings) {
                        SettingsPanel(
                            runner = runner,
                            land = land,
                            onReview = { showReview = true },
                            onCalibrate = { calibText = ""; showCalib = true },
                            onPick = { runner.pauseForPick(); picker.launch(arrayOf("video/*")) },
                            onCamera = {
                                if (runner.running) {
                                    runner.stop()
                                    this@MainActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                } else {
                                    // Camera cần máy nằm ngang: tự khoá xoay ngang (theo cảm biến) khi chạy
                                    this@MainActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                    showSettings = false
                                    // Camera Wi‑Fi không cần quyền CAMERA; điện thoại và USB (Android 9+) thì cần
                                    if (runner.camKind == CamKind.WIFI ||
                                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) runner.startCamera()
                                    else camPerm.launch(Manifest.permission.CAMERA)
                                }
                            }
                        )
                    }

                    // Nút cài đặt (góc phải trên), vẽ sau trang cài đặt để luôn bấm được nút ✕
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(10.dp)
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0x66000000))
                            .clickable {
                                showSettings = !showSettings
                                showReview = false
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (showSettings) "✕" else "⚙", color = Color.White, fontSize = 22.sp)
                    }
                    if (showCalib) {
                        AlertDialog(
                            onDismissRequest = { showCalib = false },
                            title = { Text("Khoảng cách thật tới xe phía trước") },
                            text = {
                                Column {
                                    Text("Dừng sau một xe, đo từ đầu xe mình tới đuôi xe đó (mét).")
                                    OutlinedTextField(
                                        value = calibText, onValueChange = { calibText = it }, singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        label = { Text("Ví dụ 5,5") },
                                        modifier = Modifier.padding(top = 8.dp)
                                    )
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val v = calibText.replace(',', '.').toFloatOrNull()
                                    showCalib = false
                                    calibMsg = if (v == null || v < 1f || v > 60f) "Nhập số từ 1 đến 60 m." else runner.calibrate(v)
                                }) { Text("Chỉnh") }
                            },
                            dismissButton = { TextButton(onClick = { showCalib = false }) { Text("Huỷ") } }
                        )
                    }
                    calibMsg?.let { m ->
                        AlertDialog(
                            onDismissRequest = { calibMsg = null },
                            text = { Text(m) },
                            confirmButton = { TextButton(onClick = { calibMsg = null }) { Text("OK") } }
                        )
                    }

                    pendingVideo?.let { uri ->
                        AlertDialog(
                            onDismissRequest = { pendingVideo = null; runner.cancelPick() },
                            title = { Text("Chạy video test?") },
                            text = { Text(displayName(ctx, uri)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    pendingVideo = null
                                    showSettings = false
                                    runner.playVideo(uri)
                                }) { Text("Chạy") }
                            },
                            dismissButton = {
                                TextButton(onClick = { pendingVideo = null; runner.cancelPick() }) { Text("Huỷ") }
                            }
                        )
                    }
                }
            }
        }
    }
}
