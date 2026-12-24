package com.kevin.evcarhud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Picture
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.viewinterop.AndroidView
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

// Tách riêng để chỉ vùng ảnh recompose ở 30 fps, không kéo theo cả cột nút và thanh trượt
@Composable
internal fun FrameView(runner: Runner, modifier: Modifier, scale: ContentScale) {
    runner.frame?.let {
        Image(bitmap = it.asImageBitmap(), contentDescription = null, modifier = modifier, contentScale = scale)
    }
}

// Hình camera điện thoại qua GPU. Camera2 đẩy hình vào SurfaceTexture theo chiều dọc tự nhiên của máy;
// app khoá ngang nên xoay lại ±90° và bù tỉ lệ (khung View đã cùng tỉ lệ với ảnh camera)
@Composable
internal fun CameraTexture(runner: Runner, modifier: Modifier, rotate: Boolean = true) {
    AndroidView(modifier = modifier, factory = { c ->
        TextureView(c).apply {
            fun fix() {
                val vw = width.toFloat()
                val vh = height.toFloat()
                if (vw <= 0f || vh <= 0f) return
                // Webcam USB: thư viện vẽ đúng chiều, khung View đã cùng tỉ lệ ảnh nên không cần biến đổi
                if (!rotate) { setTransform(null); return }
                @Suppress("DEPRECATION")
                // App khoá ngang: máy báo dọc (0) thì coi như ngang chiều thường, giống CameraSource
                val rot = (display?.rotation ?: Surface.ROTATION_90).let { if (it == Surface.ROTATION_0) Surface.ROTATION_90 else it }
                val m = Matrix()
                val cx = vw / 2f
                val cy = vh / 2f
                if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                    m.setScale(vh / vw, vw / vh, cx, cy)
                    m.postRotate(90f * (rot - 2), cx, cy)
                } else if (rot == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
                setTransform(m)
            }
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { fix(); runner.onPreviewTexture(st) }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { fix() }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { runner.onPreviewTexture(null); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    })
}

// Lớp phủ HUD: phát lại Picture của khung mới nhất trên canvas phần cứng (GPU)
internal class HudOverlayView(c: Context) : View(c) {
    @Volatile private var pic: Picture? = null
    fun show(p: Picture?) { pic = p; postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        val p = pic ?: return
        val s = width / DW.toFloat()
        canvas.save()
        canvas.scale(s, s)
        canvas.drawPicture(p)
        canvas.restore()
    }
}

@Composable
internal fun HudOverlay(runner: Runner, modifier: Modifier) {
    val ctx = LocalContext.current
    val v = remember { HudOverlayView(ctx) }
    DisposableEffect(v) {
        runner.hudSink = v::show
        onDispose { if (runner.hudSink != null) runner.hudSink = null }
    }
    AndroidView(factory = { v }, modifier = modifier)
}

// Tên file hiển thị của video đã chọn (để hỏi xác nhận)
internal fun displayName(ctx: Context, uri: Uri): String = try {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "video"
} catch (_: Throwable) { uri.lastPathSegment ?: "video" }

// ---- Trang cài đặt: nhóm thẻ bo tròn nền tối, mỗi dòng gồm tiêu đề, giá trị bên phải, mô tả xám ----
private val CardBg = Color(0xFF1C1C1E)
private val DescGray = Color(0xFF9A9A9F)
private val LineGray = Color(0xFF2C2C2E)

@Composable
internal fun SectionTitle(text: String) {
    Text(text, color = DescGray, fontSize = 14.sp, modifier = Modifier.padding(start = 16.dp, top = 22.dp, bottom = 8.dp))
}

// Thẻ nhóm; các dòng bên trong ngăn bằng RowLine()
@Composable
internal fun SettingsCard(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardBg)
    ) { content() }
}

@Composable
internal fun RowLine() {
    Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(1.dp).background(LineGray))
}

@Composable
internal fun RowTitle(title: String, value: String? = null, valueColor: Color = Color(0xFFD0D0D5)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
        if (value != null) Text(value, color = valueColor, fontSize = 17.sp, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
internal fun Desc(text: String, top: Int = 4) {
    Text(text, color = DescGray, fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = top.dp))
}

@Composable
internal fun SliderRow(
    title: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>,
    minLabel: String, maxLabel: String, desc: String?,
    onChange: (Float) -> Unit, onDone: () -> Unit = {}
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
        RowTitle(title, valueText)
        Slider(
            value = value, onValueChange = onChange, onValueChangeFinished = onDone, valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Color.White, activeTrackColor = Color.White,
                inactiveTrackColor = Color(0xFF48484A)
            ),
            modifier = Modifier.padding(top = 4.dp)
        )
        Row {
            Text(minLabel, color = DescGray, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(maxLabel, color = DescGray, fontSize = 13.sp)
        }
        if (desc != null) Desc(desc, top = 8)
    }
}

@Composable
internal fun SwitchRow(title: String, desc: String?, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onToggle(!checked) }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 17.sp)
            if (desc != null) Desc(desc, top = 2)
        }
        Switch(
            checked = checked, onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black, checkedTrackColor = Color.White, checkedBorderColor = Color.White,
                uncheckedThumbColor = Color(0xFF8E8E93), uncheckedTrackColor = Color(0xFF2C2C2E),
                uncheckedBorderColor = Color(0xFF48484A)
            ),
            modifier = Modifier.padding(start = 12.dp)
        )
    }
}

// Dòng bấm được: tiêu đề, giá trị/mô tả, mũi tên ›
@Composable
internal fun NavRow(title: String, value: String? = null, desc: String? = null, valueColor: Color = Color(0xFFD0D0D5), onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            RowTitle(title, value, valueColor)
            if (desc != null) Desc(desc, top = 2)
        }
        if (onClick != null) Text("›", color = DescGray, fontSize = 26.sp, modifier = Modifier.padding(start = 12.dp))
    }
}

// Nút phân đoạn (chọn một trong vài mục)
@Composable
internal fun Segmented(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF2C2C2E)).padding(3.dp)
    ) {
        for ((i, label) in labels.withIndex()) {
            val sel = i == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .background(if (sel) Color.White else Color.Transparent)
                    .clickable { onSelect(i) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = if (sel) Color.Black else Color.White, fontSize = 14.sp)
            }
        }
    }
}

// Chế độ đường: Trong phố / Cao tốc / Mưa
@Composable
internal fun RoadModePicker(runner: Runner) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
        RowTitle("Chế độ đường")
        Segmented(listOf("Trong phố", "Cao tốc", "Mưa"), runner.roadMode) {
            runner.roadMode = it; runner.savePrefs()
        }
        Desc(
            when (runner.roadMode) {
                HudRenderer.MODE_HIGHWAY ->
                    "Từ 60 km/h giữ khoảng cách tối thiểu: 60 km/h 35 m, đến 80 km/h 55 m, đến 100 km/h 70 m, trên 100 km/h 100 m. " +
                    "Gần hơn: viền vàng; gần hơn một nửa: viền đỏ và tiếng tít. Trời mưa thì chọn chế độ Mưa. Dưới 60 km/h báo như trong phố."
                HudRenderer.MODE_RAIN ->
                    "Đường ướt phanh dài hơn nên báo sớm hơn: thời gian tới va chạm 2,5 s (đỏ) / 4,5 s (vàng), giãn cách tối thiểu 1,5 s, " +
                    "từ 60 km/h khoảng cách luật tăng 30% (35→46, 55→72, 70→91, 100→130 m). Kẹt xe bò chậm vẫn không kêu."
                else -> "Báo theo thời gian tới va chạm và bám đuôi; kẹt xe, bò chậm sát nhau thì không kêu."
            },
            top = 6
        )
    }
}

// Vùng capo che đáy khung: tự động hoặc 4 mức tay (máy đặt thấp sau taplo có thể che tới ~35%)
private val HOOD_STEPS = floatArrayOf(0.05f, 0.15f, 0.25f, 0.35f)

@Composable
internal fun HoodPicker(runner: Runner) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
        RowTitle("Che vùng capo")
        val sel = if (runner.hoodAuto) 0 else 1 + (HOOD_STEPS.indices.minByOrNull { abs(HOOD_STEPS[it] - runner.hoodCut) } ?: 1)
        Segmented(listOf("Tự động", "5%", "15%", "25%", "35%"), sel) {
            if (it == 0) runner.hoodAuto = true else { runner.hoodAuto = false; runner.hoodCut = HOOD_STEPS[it - 1] }
            runner.savePrefs()
        }
        Desc("Phần đáy khung bị capo / taplo / hốc HUD che: không nhận diện, không cảnh báo. Tự động: chạy xe khoảng 20 giây " +
            "(từ 15 km/h) là app tự đặt vạch trắng sát mép capo (hiện ${(runner.hoodCut * 100).roundToInt()}%).", top = 6)
    }
}

// Ô chọn nguồn camera (dạng nút phân đoạn)
@Composable
internal fun SourcePicker(runner: Runner) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
        RowTitle("Nguồn camera")
        val kinds = CamKind.values()
        Segmented(kinds.map { it.label }, runner.camKind.ordinal) { runner.selectCamKind(kinds[it]) }
        if (runner.camKind == CamKind.WIFI) {
            OutlinedTextField(
                value = runner.streamUrl,
                onValueChange = { runner.streamUrl = it; runner.savePrefs() },
                singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                label = { Text("Địa chỉ luồng", fontSize = 13.sp) },
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
            DashcamFinder(runner)
            Desc("rtsp://… hoặc http://… (MJPEG). Bấm \"Tìm cam & dò luồng\": app tự nối Wi‑Fi cam (4G vẫn dùng bình thường) và tự điền địa chỉ.", top = 6)
        }
    }
}

// Nút tự tìm cam: chọn Wi‑Fi cam (mật khẩu mặc định 12345678) -> app tự nối -> dò IP / cổng / đường dẫn hay gặp
@Composable
internal fun DashcamFinder(runner: Runner) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE) }
    var picking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var ssids by remember { mutableStateOf(emptyList<String>()) }
    var pass by remember { mutableStateOf(prefs.getString("camPass", DashcamWifi.DEFAULT_PASS) ?: DashcamWifi.DEFAULT_PASS) }
    val main = remember { Handler(Looper.getMainLooper()) }

    fun probe(net: android.net.Network?) {
        val wasRunning = runner.running
        if (wasRunning) runner.stop()   // cam thường chỉ cho 1 máy xem: dừng luồng đang chạy để dò
        busy = true
        scope.launch {
            val url = withContext(Dispatchers.IO) {
                if (wasRunning) delay(1500)
                DashcamProbe.find(ctx, net, { true }) { m -> DashcamLog.add(m); main.post { status = m } }
            }
            busy = false
            if (url != null) {
                runner.streamUrl = url
                runner.savePrefs()
                status = "Đã tìm thấy luồng: $url"
                runner.startCamera()
            } else {
                status = "Không tìm thấy luồng nào. Cam có thể đã khoá luồng video, hoặc chưa nối đúng Wi‑Fi cam."
                if (wasRunning) runner.startCamera()
            }
        }
    }

    Button(
        onClick = {
            ssids = DashcamWifi.nearby(ctx)
            picking = true
        },
        enabled = !busy,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2C2C2E), contentColor = Color.White),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
    ) { Text(if (busy) "Đang dò…" else "Tìm cam & dò luồng", fontSize = 15.sp) }
    status?.let { Desc(it, top = 6) }
    // Nhật ký kết nối: sao chép rồi dán gửi cho nhà phát triển khi không nối được cam
    TextButton(onClick = {
        val txt = "LANE nhật ký cam (Android ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MODEL})\n" +
            "URL: ${runner.streamUrl}\nMạng lúc này: ${DashcamLog.networks(ctx)}\n" + DashcamLog.text()
        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cb.setPrimaryClip(android.content.ClipData.newPlainText("LANE log", txt))
        status = "Đã sao chép nhật ký, dán vào tin nhắn gửi nhà phát triển."
    }) { Text("Sao chép nhật ký kết nối", fontSize = 14.sp) }

    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Chọn Wi‑Fi của camera") },
            text = {
                Column {
                    OutlinedTextField(
                        value = pass, onValueChange = { pass = it }, singleLine = true,
                        label = { Text("Mật khẩu Wi‑Fi cam") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column(Modifier.padding(top = 8.dp).heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        Text(
                            "Máy đã nối Wi‑Fi cam rồi, chỉ dò luồng",
                            modifier = Modifier.fillMaxWidth().clickable {
                                picking = false
                                status = "Đang dò luồng…"
                                probe(DashcamWifi.network)
                            }.padding(vertical = 12.dp)
                        )
                        Text("Đang dùng Android Auto không dây: nối Wi‑Fi cam trong Cài đặt Android trước (chọn vẫn giữ kết nối), rồi bấm dòng trên.", fontSize = 13.sp, color = DescGray)
                        if (ssids.isEmpty()) Text("Không thấy Wi‑Fi nào. Bật Wi‑Fi trên cam, bật vị trí của máy rồi thử lại.", fontSize = 14.sp)
                        for (s in ssids) {
                            Text(
                                (if (DashcamWifi.looksLikeCam(s)) "📷 " else "") + s,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    picking = false
                                    busy = true
                                    status = "Đang nối $s… (Android sẽ hỏi xác nhận)"
                                    prefs.edit().putString("camSsid", s).putString("camPass", pass).apply()
                                    DashcamWifi.connect(ctx, s, pass) { n ->
                                        main.post {
                                            if (n == null) {
                                                busy = false
                                                status = "Không nối được $s: sai mật khẩu hoặc đã huỷ."
                                            } else {
                                                status = "Đã nối $s, đang dò luồng…"
                                                probe(n)
                                            }
                                        }
                                    }
                                }.padding(vertical = 12.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Đóng") } }
        )
    }
}

// Trang cài đặt: nằm dưới nút ⚙. Máy xoay ngang thì chiếm nửa phải màn hình để vẫn thấy hình (căn vùng capo, chân trời)
@Composable
internal fun BoxScope.SettingsPanel(runner: Runner, land: Boolean, onPick: () -> Unit, onCamera: () -> Unit,
                                   onReview: () -> Unit, onCalibrate: () -> Unit) {
    val white = Color.White
    Column(
        Modifier
            .align(Alignment.TopEnd)
            .then(if (land) Modifier.widthIn(max = 480.dp).fillMaxHeight() else Modifier.fillMaxSize())
            .background(Color(0xF2000000))
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)
    ) {
        var about by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Cài đặt", color = white, fontSize = 30.sp, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 6.dp, end = 12.dp))
            // ⓘ: thông tin sản phẩm (tính năng, bản quyền); đặt cạnh tiêu đề vì góc phải là nút ⚙/✕
            Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFF1C222A)).clickable { about = true },
                contentAlignment = Alignment.Center) { Text("i", color = white, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        }
        if (about) AboutDialog { about = false }

        SectionTitle("Nguồn hình")
        SettingsCard {
            SourcePicker(runner)
            RowLine(); NavRow(if (runner.running) "Dừng" else "Chạy camera",
                desc = if (runner.running) "Đang chạy" else "Mở ${runner.camKind.label}",
                onClick = onCamera)
            RowLine(); NavRow("Chạy video test", desc = "Chọn video, xác nhận rồi chạy", onClick = onPick)
        }

        SectionTitle("Box trên xe")
        SettingsCard {
            SwitchRow("Gửi sang EVLauncher", "Box và điện thoại phải chung một Wi‑Fi, dễ nhất là box bắt điểm phát sóng của điện thoại.", runner.box.on) { runner.box.switch(it) }
            if (runner.box.on) {
                RowLine(); NavRow("Mã ghép", runner.box.code, "Nhập mã này trong ô LANE trên box, chỉ một lần.")
                RowLine(); NavRow("Kết nối", if (runner.box.connected) "Đã nối" else "Chưa có box", runner.box.error.ifEmpty { null })
                RowLine(); NavRow("Đổi mã ghép", desc = "Box đang nối sẽ phải nhập lại mã mới.") { runner.box.changeCode() }
            }
        }

        SectionTitle("Cảnh báo")
        SettingsCard {
            SwitchRow("Cảnh báo va chạm", "Âm báo và viền đỏ khi sắp va chạm; viền vàng khi cần chú ý.", runner.warnOn) { runner.warnOn = it }
            RowLine(); Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                RowTitle("Âm báo")
                Segmented(listOf("Tiếng tít", "Giọng đọc"), runner.alertSound) { runner.alertSound = it; runner.savePrefs() }
                Desc(
                    if (runner.alertSound == 1)
                        "Đọc câu ngắn: \"Phanh! Xe phía trước\", \"Giữ khoảng cách\", \"Xe cắt đầu bên phải\", \"Xe trước đã chạy\". " +
                        "Trạng thái: ${runner.voice.note}."
                    else "Tít liên tục khi nguy hiểm; hai tiếng nhẹ khi xe trước đã chạy.",
                    top = 6
                )
            }
            RowLine(); SliderRow("Âm lượng cảnh báo", "${runner.beepVolume.roundToInt()}%", runner.beepVolume, 10f..100f,
                "10%", "100%", "Tương đối so với âm lượng phương tiện của máy.",
                onChange = { runner.beepVolume = it }, onDone = { runner.applyBeepVolume(); runner.testSound() })
            RowLine(); NavRow("Thử âm báo", onClick = { runner.testSound() })
            RowLine(); NavRow("Xem lại cảnh báo", desc = "Ảnh 2 s trước và sau mỗi lần cảnh báo; đánh dấu đúng / nhầm để chỉnh ngưỡng.", onClick = onReview)
            RowLine(); RoadModePicker(runner)
            RowLine(); HoodPicker(runner)
        }

        SectionTitle("Camera và hiệu chỉnh")
        SettingsCard {
            SliderRow("FOV ngang camera", "${runner.hfov.roundToInt()}°", runner.hfov, 20f..140f,
                "20°", "140°", "Góc nhìn ngang của ống kính. Camera hành trình thường 120–130°.",
                onChange = { runner.hfov = it })
            RowLine(); SliderRow("Đường chân trời", "${(runner.horizon * 100).roundToInt()}%", runner.horizon, 0.3f..0.8f,
                "30%", "80%", "Tính từ mép trên khung hình. Tự hiệu chỉnh sẽ chỉnh dần khi xe chạy thẳng.",
                onChange = { runner.horizon = it }, onDone = { runner.savePrefs() })
            RowLine(); SwitchRow("Tự hiệu chỉnh", "Bật mặc định. Khi xe chạy thẳng trên ~20 km/h, cứ 15 giây chỉnh chân trời và độ lệch ngang một lần, nhớ cho lần sau.", runner.autoCal) { runner.autoCal = it; runner.savePrefs() }
            RowLine(); SwitchRow("Nhận diện vật thể (YOLO)", "Ô tô, xe máy, người, đèn giao thông, biển STOP.", runner.yoloOn) { runner.yoloOn = it }
            RowLine(); SliderRow("Chiều cao camera", "%.2f m".format(runner.camH), runner.camH, 0.6f..2.2f,
                "0,6 m", "2,2 m", "Từ mặt đường tới ống kính. Dùng để đo khoảng cách theo hộp nhận diện.",
                onChange = { runner.camH = it; HudRenderer.camH = it }, onDone = { runner.savePrefs() })
            RowLine(); NavRow("Hiệu chỉnh bằng khoảng cách thật", desc = "Dừng sau một xe, đo (hoặc ước) khoảng cách thật rồi nhập; app tự chỉnh chiều cao camera.", onClick = onCalibrate)
        }

        SectionTitle("Hiển thị")
        SettingsCard {
            SwitchRow("Phản chiếu kính lái", "Nền đen, chỉ chữ số và viền cảnh báo, lật gương để đặt điện thoại dưới kính lái. Màn OLED gần như tắt nên mát máy và đỡ pin.", runner.reflect) {
                runner.reflect = it; runner.savePrefs()
            }
        }

        SectionTitle("Hiệu năng")
        SettingsCard {
            SwitchRow("Tiết kiệm nhiệt", "Chạy mát khi không có sò lạnh: AI nhìn đường 10 lần/giây (nhanh hơn khi chạy cao tốc hoặc có nguy cơ va chạm), " +
                "tắt màn hình điện thoại hoặc mở app khác thì điện thoại không vẽ hình. Tắt: AI chạy tối đa, máy nóng nhanh hơn.", runner.ecoMode) {
                runner.ecoMode = it; runner.savePrefs()
            }
            RowLine(); SwitchRow("Dùng comma.ai", "Vẽ dải đường xanh, vạch làn và đoán xe phía trước bằng model comma.ai (nặng, nóng máy). " +
                "Tắt: chỉ dùng YOLO, máy mát hơn nhiều, vẫn báo xe phía trước và người đi bộ." +
                (if (runner.commaOn && runner.commaOnWhat.isNotEmpty()) " Đang chạy trên ${runner.commaOnWhat}." else "") +
                (if (runner.commaOn && runner.commaError.isNotEmpty()) " Không chạy được: ${runner.commaError}. Tắt rồi bật lại để thử lại." else ""), runner.commaOn) {
                runner.setComma(it)
            }
            RowLine(); SwitchRow("comma.ai bản nhẹ", "Model openpilot thường (61MB) thay bản lớn (756MB): mát máy hơn nhiều, độ chính xác hơi thấp hơn. " +
                "Đổi xong camera tự mở lại (lần đầu tải và nạp model mới mất vài phút).", runner.commaSmall) {
                runner.useSmallComma(it)
            }
            RowLine(); SwitchRow("Tự giảm tải khi nóng", "Giãn nhịp YOLO và NPU theo nhiệt độ máy.", runner.thermalAuto) { runner.thermalAuto = it }
            RowLine(); SwitchRow("Có sò lạnh", "Bật khi gắn sò lạnh (quạt Peltier) sau lưng máy. App nhắc khi pin xuống dưới 25°C (dễ đọng hơi nước) " +
                "và khi pin vẫn ấm lên (sò mất nguồn hoặc không áp sát). Tắt: nhắc bật điều hoà hướng vào máy như cũ.", runner.cooler) {
                runner.cooler = it; runner.savePrefs()
            }
            RowLine(); SwitchRow("Giảm sáng khi đứng yên", "Xe dừng quá 20 giây thì màn hình tối bớt cho mát máy. Xe chạy hoặc có cảnh báo là sáng lại ngay.",
                runner.dimStill) { runner.dimStill = it; runner.savePrefs() }
            RowLine(); SliderRow("Nhiệt độ mục tiêu", "${runner.coolTarget.roundToInt()}°C", runner.coolTarget, 35f..45f,
                "35°C", "45°C",
                "Pin gần tới mức này thì app giãn nhịp YOLO trước, vượt quá thì hạ NPU còn 10 Hz. Đặt thấp thì máy mát hơn nhưng hộp nhận diện cập nhật chậm hơn. " +
                    (if (runner.thermalLine.isNotEmpty()) runner.thermalLine else ""),
                onChange = { runner.coolTarget = it }, onDone = { runner.savePrefs() })
            RowLine(); SwitchRow("Hình camera qua GPU (mát máy)", "Bật mặc định. Camera điện thoại hiện thẳng bằng GPU, CPU không phải đổi màu từng khung nên máy mát hơn nhiều. Tắt nếu hình bị xoay sai hoặc đen.", runner.gpuPreview) {
                runner.gpuPreview = it; runner.savePrefs(); runner.restartCamera()
            }
            RowLine(); SwitchRow("Giữ nhịp video", "Phát video test đúng tốc độ thật.", runner.capFps) { runner.capFps = it }
        }

        SectionTitle("Chẩn đoán")
        SettingsCard {
            SwitchRow("Nhật ký cảnh báo", if (runner.logOn) runner.logInfo() else "Ghi mỗi lần cảnh báo ra file CSV để xem lại.", runner.logOn) {
                runner.logOn = it; runner.savePrefs()
            }
            RowLine(); SwitchRow("Thu ảnh huấn luyện",
                "1 ảnh mỗi 5 s khi xe chạy, để gán nhãn và huấn luyện YOLO cho đường Việt Nam. Lưu ở ${runner.clips.datasetDir.absolutePath}" +
                    (if (runner.clips.datasetCount >= 0) " (${runner.clips.datasetCount} ảnh)" else ""),
                runner.collectData) { runner.collectData = it; runner.savePrefs() }
        }

        SectionTitle("Thông tin")
        SettingsCard {
            NavRow("Trạng thái hoạt động", desc = runner.status)
            if (runner.thermalLine.isNotEmpty()) { RowLine(); NavRow("Nhiệt độ", desc = runner.thermalLine) }
            val shareCtx = LocalContext.current
            RowLine(); NavRow("Nhật ký nhiệt", desc = (runner.thermalLog.file?.let { "${runner.thermalLog.rows} dòng (10 s/dòng): ${it.name}" }
                ?: "Ghi mỗi 10 s khi app chạy.") + " Bấm để gửi file qua Zalo, Gmail, Drive...") {
                if (!runner.thermalLog.share(shareCtx)) runner.status = "Chưa có file nhật ký nhiệt"
            }
            RowLine(); NavRow("Lưu tất cả vào Download", desc = "Chép nhật ký nhiệt, nhật ký cảnh báo, ảnh cảnh báo và ảnh huấn luyện vào Download/LANE " +
                "(thư mục con thermal, alerts, alerts/clips, dataset). File đã chép rồi thì bỏ qua.") { runner.saveAllToDownloads() }
            if (runner.lastExit.isNotEmpty()) { RowLine(); NavRow("Lần thoát trước", desc = runner.lastExit) }
            RowLine(); NavRow("GPS", desc = runner.gps.statusText())
        }
    }
}

// Xem lại các lần cảnh báo: ảnh có HUD lúc cảnh báo + mô tả, đánh dấu Đúng / Nhầm
@Composable
internal fun BoxScope.AlertReviewPanel(runner: Runner, land: Boolean, onClose: () -> Unit) {
    var version by remember { mutableStateOf(0) }
    val events by produceState(initialValue = emptyList<AlertClips.Event>(), version) {
        value = withContext(Dispatchers.IO) { runner.clips.list() }
    }
    Column(
        Modifier
            .align(Alignment.TopEnd)
            .then(if (land) Modifier.widthIn(max = 560.dp).fillMaxHeight() else Modifier.fillMaxSize())
            .background(Color(0xF7000000))
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) {
            Text("‹", color = Color.White, fontSize = 30.sp, modifier = Modifier.clickable { onClose() }.padding(end = 12.dp))
            Text("Xem lại cảnh báo", color = Color.White, fontSize = 26.sp)
        }
        Desc(if (events.isEmpty()) "Chưa có lần cảnh báo nào được lưu." else "${events.size} lần gần nhất, mới nhất ở trên. Ảnh gốc nằm trong thư mục alerts/clips.", top = 0)
        LazyColumn(Modifier.fillMaxSize().padding(top = 10.dp)) {
            items(events, key = { it.dir.name }) { e ->
                val thumb by produceState<Bitmap?>(initialValue = null, e.dir.name) {
                    value = withContext(Dispatchers.IO) { runner.clips.thumb(e) }
                }
                var verdict by remember(e.dir.name) { mutableStateOf(e.verdict) }
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp)).background(CardBg).padding(12.dp)) {
                    thumb?.let {
                        Image(it.asImageBitmap(), contentDescription = null,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.FillWidth)
                    }
                    Text(e.title, color = Color.White, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
                    Desc(e.info, top = 2)
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for ((label, v) in listOf("Đúng" to "dung", "Nhầm" to "nham")) {
                            val sel = verdict == v
                            Box(
                                Modifier.clip(RoundedCornerShape(10.dp))
                                    .background(if (sel) (if (v == "dung") Color(0xFF00C853) else Color(0xFFFF5252)) else Color(0xFF2C2C2E))
                                    .clickable { verdict = v; runner.clips.mark(e, v == "dung") }
                                    .padding(horizontal = 22.dp, vertical = 9.dp)
                            ) { Text(label, color = Color.White, fontSize = 15.sp) }
                        }
                    }
                }
            }
        }
    }
}

// Thông tin sản phẩm: tính năng + bản quyền các thành phần bên thứ ba (model AI, thư viện)
@Composable
internal fun AboutDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ver = remember { try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { null } ?: "" }
    val feats = listOf(
        "Cảnh báo va chạm bằng camera: khoảng cách xe phía trước, xe cắt đầu, xe trước đã chạy, người đi bộ",
        "Dải đường dự đoán và vạch làn (comma.ai), đổi màu khi chuyển làn",
        "Camera điện thoại, webcam USB hoặc camera hành trình Wi-Fi",
        "Tiết kiệm nhiệt, tự tìm vùng capo và chân trời",
    )
    val lic = listOf(
        "comma.ai openpilot (model supercombo)" to "MIT License, © comma.ai",
        "YOLOX (model nhận diện vật thể)" to "Apache License 2.0, © Megvii",
        "ONNX Runtime" to "MIT License, © Microsoft",
        "Qualcomm AI Engine Direct (QNN)" to "Giấy phép Qualcomm, © Qualcomm Technologies",
        "UVCAndroid (webcam USB)" to "Apache License 2.0; libuvc BSD, libusb LGPL 2.1",
        "AndroidX, Jetpack Compose, CameraX, Kotlin" to "Apache License 2.0, © Google / JetBrains",
    )
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("LANE" + if (ver.isNotBlank()) " $ver" else "") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                Text("Tính năng", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                for (f in feats) Text("• $f", fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
                Text("Bản quyền", fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.padding(top = 14.dp))
                for ((n, l) in lic) {
                    Text(n, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 6.dp))
                    Text(l, fontSize = 13.sp, color = Color(0xFF8B96A3))
                }
                Text("Ứng dụng chỉ hỗ trợ người lái, không thay thế việc quan sát. Người lái luôn chịu trách nhiệm điều khiển xe.",
                    fontSize = 13.sp, color = Color(0xFF8B96A3), modifier = Modifier.padding(top = 14.dp))
                Text("© 2026 LANE", fontSize = 13.sp, color = Color(0xFF8B96A3), modifier = Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Đóng") } }
    )
}
