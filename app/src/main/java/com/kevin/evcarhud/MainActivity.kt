package com.kevin.evcarhud

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kevin.evcarhud.ui.theme.EVCarHUDTheme

internal val LaneFont = FontFamily(
    Font(R.font.be_vietnam_regular, FontWeight(400)), Font(R.font.be_vietnam_medium, FontWeight(500)),
    Font(R.font.be_vietnam_bold, FontWeight(700)), Font(R.font.be_vietnam_extrabold, FontWeight(800)))

class MainActivity : ComponentActivity() {
    private var host: AndroidHost? = null
    override fun onDestroy() {
        if (isFinishing) RunnerHolder.get(applicationContext).gps.stop()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        fullScreen()
        host?.refreshLan()          // vừa cấp quyền trong Cài đặt Android rồi quay lại
        RunnerHolder.get(applicationContext).let { it.resumeIfNeeded(); it.gps.start() }   // quay lại từ nền: mở lại camera nếu đã dừng
    }

    // Ẩn thanh hệ thống (vuốt mép để gọi lại), hình chiếm toàn màn
    private fun fullScreen() = WindowInsetsControllerCompat(window, window.decorView).run {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE      // LANE chỉ có giao diện ngang
        setContent {
            EVCarHUDTheme {
                val ctx = LocalContext.current.applicationContext
                val runner = remember { RunnerHolder.get(ctx) }
                // Chọn video xong thì hỏi xác nhận: Chạy / Huỷ (Huỷ = quay lại như trước, camera chạy lại nếu đang chạy)
                var video by rememberSaveable { mutableStateOf<Uri?>(null) }
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) video = uri else runner.cancelPick()
                }
                val late = remember { arrayOfNulls<AndroidHost>(1) }
                val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { late[0]?.onAnswer() }
                val host = remember { AndroidHost(this@MainActivity, runner, { perms.launch(it) }, { picker.launch(arrayOf("video/*")) }).also { late[0] = it; this@MainActivity.host = it } }

                // Đứng yên lâu: hạ độ sáng màn hình (chỉ trong app, không đổi cài đặt máy)
                val dimScreen = runner.dimStill && runner.dimNow && runner.running
                LaunchedEffect(dimScreen) {
                    val a = window.attributes
                    a.screenBrightness = if (dimScreen) DIM_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = a
                }
                // Đã qua ba bước lần đầu: tự mở camera. Video chỉ để thử, chọn trong Nâng cao.
                LaunchedEffect(Unit) { if (host.helloDone && !runner.cameraRequested && !runner.running) host.startCamera() }

                val cut = WindowInsets.displayCutout.asPaddingValues()
                LaneApp(runner, host, LaneFont, video?.let { displayName(ctx, it) },
                    onVideo = { play -> val u = video; video = null; if (play && u != null) runner.playVideo(u) else runner.cancelPick() },
                    cutLeft = cut.calculateLeftPadding(LayoutDirection.Ltr), cutRight = cut.calculateRightPadding(LayoutDirection.Ltr),
                    splash = savedInstanceState == null,
                    back = { on, go -> BackHandler(on) { go() } }) { m ->
                    // Khung đúng tỉ lệ ảnh: hình camera (GPU hoặc bitmap) và lớp vẽ chồng khít lên nhau.
                    // Phản chiếu kính lái: lật gương cả khung để đọc đúng chiều trên kính
                    Box(m.then(if (runner.reflect) Modifier.graphicsLayer { scaleX = -1f } else Modifier)) {
                        // Camera điện thoại và webcam USB đều vẽ hình qua GPU; key: đổi nguồn thì tạo lại (cách xoay khác nhau)
                        if (runner.gpuPreview && (runner.camKind == CamKind.PHONE || runner.camKind == CamKind.USB))
                            key(runner.camKind) { CameraTexture(runner, Modifier.fillMaxSize(), rotate = runner.camKind == CamKind.PHONE) }
                        FrameView(runner, Modifier.fillMaxSize(), ContentScale.FillBounds)
                        HudOverlay(runner, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}
