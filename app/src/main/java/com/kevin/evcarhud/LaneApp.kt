package com.kevin.evcarhud

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.min
import kotlin.math.roundToInt

// Việc phải nhờ Android làm. MainActivity viết phần thật; giao diện không đụng tới Android nên thử hình được trên máy tính.
internal interface LaneHost {
    val version: String
    var helloDone: Boolean
    val camPass: String
    val lastCam: String?                     // tên Wi-Fi cam đã nối lần trước
    fun askPermission(done: (Boolean) -> Unit)
    val lanBlocked: Boolean get() = false     // Android chưa cho LANE vào mạng nội bộ (camera Wi-Fi, box)
    fun fixLan() {}
    fun startCamera()                        // mở nguồn đang chọn, hỏi quyền nếu thiếu
    fun pickVideo()
    fun wifiNear(): List<String>
    fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit)
    fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit)
    fun wifiCancel()
    fun copyCamLog()
    fun shareThermal(): Boolean
    fun measured(): Float                    // khoảng cách LANE đang đo tới xe trước, NaN nếu không thấy
    fun events(): List<EventView>            // các hàm dưới đọc đĩa, gọi ngoài luồng giao diện
    fun thumb(e: EventView): ImageBitmap?
    fun shots(e: EventView): List<ImageBitmap>
    fun mark(e: EventView, ok: Boolean?)
}

private class Sheet(val body: @Composable ColumnScope.() -> Unit)

private const val ZOOM_MAX = 1.25f   // hình 16:9 phóng nhẹ cho kín màn dài; hình 4:3 thì vẫn chừa viền, không cắt mất đường

@Composable
internal fun LaneApp(r: Runner, host: LaneHost, font: FontFamily, video: String?, onVideo: (Boolean) -> Unit,
                     cutLeft: Dp = 0.dp, cutRight: Dp = 0.dp, splash: Boolean = true, start: String? = null,
                     back: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> }, camera: @Composable (Modifier) -> Unit) {
    var page by remember { mutableStateOf(start ?: if (host.helloDone) "" else "hi") }
    var dir by remember { mutableStateOf(1) }
    var tab by remember { mutableStateOf(0) }
    var step by remember { mutableStateOf(0) }
    var denied by remember { mutableStateOf(0) }
    var fitFrom by remember { mutableStateOf("adv") }
    var event by remember { mutableStateOf<EventView?>(null) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    var boot by remember { mutableStateOf(splash) }
    val order = listOf("", "main", "adv", "box", "review", "event")

    fun nav(p: String) {
        dir = if (order.indexOf(p) < order.indexOf(page)) -1 else 1
        if (p == "fit") fitFrom = if (page == "hi") "hi" else "adv"
        if (p == "hi") step = 0
        sheet = null; page = p
    }
    fun say(s: String) { toast = s }
    fun close() { host.wifiCancel(); sheet = null }
    fun endHello() { host.helloDone = true; nav(""); if (!r.running) host.startCamera() }
    fun fitDone() { if (fitFrom == "hi") { endHello(); say("Xong, LANE đã sẵn sàng") } else { tab = 0; nav("adv"); dir = -1 } }

    fun source(i: Int) {
        val k = CamKind.values()[i]
        if (k == CamKind.WIFI) sheet = Sheet { WifiSheet(r, host, ::close) { say(it); sheet = null } }
        else if (k != r.camKind) { r.selectCamKind(k); say(if (k == CamKind.USB) "Đang mở webcam USB" else "Đang dùng camera điện thoại") }
    }
    val go = Go(::nav, ::source, { a ->
        when (a) {
            "run" -> if (r.running) { r.stop(); say("Đã dừng camera") } else { nav(""); host.startCamera() }
            "video" -> host.pickVideo()
            "camlog" -> { host.copyCamLog(); say("Đã sao chép, dán vào tin nhắn để gửi") }
            "thermal" -> if (!host.shareThermal()) say("Chưa có file nhật ký nhiệt")
            "real" -> sheet = Sheet { RealSheet(host.measured(), ::close) { m -> sheet = Sheet { NoteSheet(r.calibrate(m), ::close) } } }
            "about" -> sheet = Sheet { AboutSheet(host.version, ::close) }
        }
    }, ::say)

    back(sheet != null || page != "") {
        when {
            video != null -> onVideo(false)
            sheet != null -> close()
            page == "fit" -> fitDone()
            page == "hi" -> if (step > 0) { dir = -1; step-- } else if (host.helloDone) nav("adv")
            else -> nav(when (page) { "adv", "box" -> "main"; "review" -> "adv"; "event" -> "review"; else -> "" })
        }
    }
    LaunchedEffect(toast) { if (toast != null) { delay(2600); toast = null } }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val pxW = constraints.maxWidth.toFloat(); val pxH = constraints.maxHeight.toFloat()
        val old = LocalDensity.current
        val u = min(pxH / 400f, pxW / 700f).coerceAtLeast(.1f)     // một đơn vị sân khấu = u pixel
        val left = (cutLeft.value * old.density / u).dp; val right = (cutRight.value * old.density / u).dp

        // Hình camera: giữ nguyên cỡ khung, chỉ phóng lúc vẽ, để bề mặt camera không bị đổi cỡ giữa chừng
        val fitW = min(pxW, pxH * r.frameAspect); val fitH = fitW / r.frameAspect
        val zoom by animateFloatAsState(if (page == "fit") 1f else maxOf(pxW / fitW, pxH / fitH).coerceAtMost(ZOOM_MAX), tween(350, easing = Out), label = "zoom")
        val veil = page != "" && page != "fit"
        Box(Modifier.fillMaxSize().then(if (veil && !r.reflect) Modifier.blur(16.dp) else Modifier), contentAlignment = Alignment.Center) {
            camera(Modifier.aspectRatio(r.frameAspect).graphicsLayer { scaleX = zoom; scaleY = zoom })
        }

        CompositionLocalProvider(LocalDensity provides Density(u, 1f), LocalLaneFont provides font) {
            // Mở trang khác thì giấu số và thông báo của màn lái, không để chữ lộ dưới lớp nền mờ
            val under by animateFloatAsState(if (veil) 0f else 1f, tween(180), label = "under")
            if (page != "fit") Box(Modifier.fillMaxSize().graphicsLayer { alpha = under }.then(if (r.reflect && page == "") Modifier.graphicsLayer { scaleX = -1f } else Modifier)) { Drive(r, host, left, right, page == "") }
            if (page == "") GearButton(Modifier.align(Alignment.TopEnd).padding(top = 14.dp, end = 14.dp + right)) { nav("main") }
            if (veil) Box(Modifier.fillMaxSize().fade().background(if (page == "hi") Panel else Color(0xE0141414))
                .clickable(remember { MutableInteractionSource() }, null) {}.padding(start = 28.dp + left, end = 28.dp + right)) {
                key(page) {
                    when (page) {
                        "main" -> MainPage(r, dir, go)
                        "adv" -> AdvPage(r, tab, { tab = it }, dir, go)
                        "box" -> BoxPage(r, dir, go)
                        "review" -> ReviewPage(host, dir, go) { event = it; nav("event") }
                        "event" -> event?.let { EventPage(host, it, dir, go) }
                        "hi" -> HelloPage(r, step, denied, dir, ::source,
                            { host.askPermission { ok -> if (ok) { dir = 1; step = 1 } else { denied++; say("Không có camera thì LANE không chạy được") } } },
                            { dir = 1; step++ }, { host.startCamera(); nav("fit") }, ::endHello)
                    }
                }
            }
            if (page == "fit") FitPage(r, (pxH - fitH) / 2 / u, fitH / u, left, right, false, ::fitDone)

            val ask = video?.let { name -> Sheet { VideoSheet(name, onVideo) { nav("") } } }
            (ask ?: sheet)?.let { s ->
                key(ask?.let { "video" } ?: s) {
                    Box(Modifier.fillMaxSize().fade(ms = 200).background(Color(0x99000000)).clickable(remember { MutableInteractionSource() }, null) {}, contentAlignment = Alignment.Center) {
                        Column(Modifier.pop(ms = 360, ease = Slip).padding(vertical = 14.dp).width(500.dp).heightIn(max = 368.dp).clip(RoundedCornerShape(26.dp)).background(Card)
                            .verticalScroll(rememberScrollState()).padding(24.dp), content = s.body)
                    }
                }
            }
            toast?.let { t -> Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp).rise(t, 400, ease = Zo).clip(RoundedCornerShape(24.dp)).background(Color.White)
                .semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 22.dp, vertical = 12.dp)) { T(t, 17, Modifier.widthIn(max = 600.dp), 500, Ink) } }
            if (boot) Boot { boot = false }
        }
    }
}

// Màn lái: hoặc một thông báo che cả hình (LANE không canh được đường), hoặc dải số và ghi chú nhỏ
@Composable
private fun Drive(r: Runner, host: LaneHost, left: Dp, right: Dp, top: Boolean) {
    when {
        r.coolPause -> BigNote("Máy quá nóng", "LANE đang nghỉ và không cảnh báo. Tự chạy lại khi máy nguội.", Color(0xFFFF6B3D))
        r.onAir && !r.lost -> {
            DriveHud(r.view, left, right)
            if (top) Box(Modifier.fillMaxSize()) {
                val broken = listOfNotNull(if (r.commaOn && r.commaError.isNotEmpty()) "comma.ai không chạy, không có vạch làn" else null,
                    if (r.yoloError.isNotEmpty()) "YOLOX không chạy, không nhận được người và xe cắt đầu" else null)
                when {
                    r.videoOn -> SmallNote("Đang chạy video thử", left, false, "Dừng") { r.backToCamera() }
                    r.view.ai == DriveView.AI_OFF -> SmallNote("LANE không cảnh báo khi AI tắt", left)
                    broken.isNotEmpty() -> SmallNote(broken.joinToString(". "), left)
                    r.box.on && host.lanBlocked -> SmallNote("Android đang chặn gửi sang box", left, false, "Cho phép") { host.fixLan() }
                    r.box.on && r.box.dropped -> SmallNote("Mất kết nối box, đang nối lại", left)
                }
            }
        }
        !r.running && !r.wanted -> BigNote(if (r.videoOn) "Video đã hết" else "Camera đang dừng", "LANE không cảnh báo.", button = "Chạy camera") { host.startCamera() }
        host.lanBlocked && r.camKind == CamKind.WIFI && !r.videoOn -> BigNote("Chưa được vào Wi-Fi camera", "Android cần anh cho phép LANE tìm thiết bị ở gần, thì mới lấy được hình.", Amber, "Cho phép") { host.fixLan() }
        r.onAir || r.hadLive -> BigNote("Mất hình camera", "LANE không cảnh báo. Đang tự nối lại.", Amber)
        r.camKind == CamKind.WIFI && !r.videoOn && r.status.startsWith("Lỗi") -> {
            var copied by remember { mutableStateOf(false) }
            BigNote("Chưa lấy được hình camera", r.status.removePrefix("Lỗi: ").substringBefore(" | ") + " LANE đang tự thử lại.", Amber,
                if (copied) "Đã sao chép" else "Sao chép nhật ký") { host.copyCamLog(); copied = true }
        }
        else -> BigNote("Đang mở camera", r.status, Amber)
    }
}

/* ---------- Hộp thoại ---------- */
@Composable private fun Head(t: String) = T(t, 24, Modifier.padding(bottom = 8.dp), 700, line = 1.2f)
@Composable private fun Body(t: String) = T(t, 17, Modifier.padding(bottom = 18.dp), color = Soft, line = 1.35f)
@Composable private fun Buttons(body: @Composable () -> Unit) = Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.spacedBy(10.dp, Alignment.End)) { body() }

@Composable
private fun Option(title: String, side: String = "", onClick: () -> Unit) {
    Line()
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        T(title, 18, Modifier.weight(1f), maxLines = 1); if (side.isNotEmpty()) T(side, 15, Modifier.padding(start = 14.dp), color = Color(0xFFB5B5B0), maxLines = 1)
    }
}

@Composable
private fun Field(label: String, value: String, type: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    T(label, 15, color = Sub)
    BasicTextField(value, onChange, singleLine = true, cursorBrush = SolidColor(Sky),
        keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = ImeAction.Done),
        textStyle = TextStyle(color = Color.White, fontSize = 18.sp, fontFamily = LocalLaneFont.current),
        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF343432)).padding(horizontal = 14.dp, vertical = 14.dp))
}

@Composable
private fun Bar(p: Float) {
    val w by animateFloatAsState(p, tween(900), label = "ld")
    Box(Modifier.padding(top = 12.dp, bottom = 16.dp).fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x22FFFFFF))) {
        Box(Modifier.fillMaxWidth(w).height(5.dp).background(Blue)) }
}

@Composable private fun NoteSheet(text: String, close: () -> Unit) { Body(text); Buttons { Pill("Đóng", color = Blue, onClick = close) } }

@Composable
private fun VideoSheet(name: String, onVideo: (Boolean) -> Unit, home: () -> Unit) {
    Head("Chạy video thử?"); Body(name)
    Buttons { Pill("Huỷ") { onVideo(false) }; Pill("Chạy", color = Blue) { home(); onVideo(true) } }
}

// Hiệu chỉnh bằng khoảng cách thật: bấm từng nửa mét, khỏi gõ số lúc đang ngồi trên xe
@Composable
private fun RealSheet(now: Float, close: () -> Unit, ok: (Float) -> Unit) {
    if (now.isNaN()) { Head("Chưa thấy xe phía trước"); Body("Dừng sau một xe, để camera thấy rõ đuôi xe đó rồi mở lại."); Buttons { Pill("Đóng", color = Blue, onClick = close) }; return }
    var half by remember { mutableStateOf((now * 2).roundToInt().coerceIn(2, 120)) }
    fun txt(v: Float) = "%.1f m".format(v).replace('.', ',')
    Head("Xe trước cách bao nhiêu mét?")
    Body("Dừng sau một xe, đo từ đầu xe mình tới đuôi xe đó. LANE đang đo được ${txt(now)}.")
    Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Pill("−", Modifier.size(64.dp)) { half = (half - 1).coerceAtLeast(2) }
        Box(Modifier.width(170.dp).pop(half, 250), contentAlignment = Alignment.Center) { T(txt(half / 2f), 50, weight = 800, maxLines = 1, align = TextAlign.Center, tnum = true) }
        Pill("+", Modifier.size(64.dp)) { half = (half + 1).coerceAtMost(120) }
    }
    Buttons { Pill("Huỷ", onClick = close); Pill("Chỉnh", color = Blue) { ok(half / 2f) } }
}

// Nối cam hành trình: tìm Wi-Fi, chọn, rồi nối và dò luồng theo từng bước thật
@Composable
private fun WifiSheet(r: Runner, host: LaneHost, close: () -> Unit, done: (String) -> Unit) {
    var near by remember { mutableStateOf<List<String>?>(null) }
    var pass by remember { mutableStateOf(host.camPass) }
    var url by remember { mutableStateOf(r.streamUrl) }
    var hand by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var at by remember { mutableStateOf(-1) }        // -1 chưa nối, 0 Wi-Fi, 1 dò luồng, 2 mở hình, 3 xong
    var note by remember { mutableStateOf("") }
    var fail by remember { mutableStateOf("") }
    LaunchedEffect(near == null) { if (near == null) { host.wifiNear(); delay(1300); near = host.wifiNear() } }
    LaunchedEffect(at) { if (at == 3) { delay(500); done("Đã có hình từ camera hành trình") } }

    fun probe() { at = 1; host.wifiProbe({ note = it }) { u ->
        if (u == null) { at = -1; fail = if (host.lanBlocked) "Android chưa cho LANE vào mạng nội bộ. Bấm Thử lại rồi chọn Cho phép." else "Không thấy luồng hình. Kiểm tra lại Wi-Fi của camera, hoặc camera đã khoá luồng." }
        else { r.streamUrl = u; r.savePrefs(); at = 2; note = u; if (r.camKind != CamKind.WIFI) r.selectCamKind(CamKind.WIFI); host.startCamera(); at = 3 } } }
    fun join(s: String) { fail = ""; name = s; at = 0; note = "Android sẽ hỏi xác nhận, chọn Kết nối"
        host.wifiJoin(s, pass) { ok -> if (ok) probe() else { at = -1; fail = "Không nối được $s: sai mật khẩu hoặc đã huỷ." } } }
    fun use() { if (r.camKind != CamKind.WIFI) r.selectCamKind(CamKind.WIFI); host.startCamera(); done("Đang mở camera hành trình") }

    when {
        at >= 0 -> {
            Head(if (name.isEmpty()) "Nối camera hành trình" else "Nối $name")
            listOf("Nối Wi-Fi camera", "Dò luồng hình", "Mở hình").forEachIndexed { i, t -> Tick(t, if (i < at) 2 else if (i == at) 1 else 0) }
            if (note.isNotEmpty()) T(note, 15, Modifier.padding(top = 6.dp), color = Sub)
            Bar((at + 1) / 4f); Buttons { Pill("Huỷ", onClick = close) }
        }
        fail.isNotEmpty() -> {
            Head("Chưa nối được camera"); Body(fail)
            Buttons { Pill("Sao chép nhật ký") { host.copyCamLog() }; Pill("Thử lại", color = Blue) { fail = ""; near = null } }
        }
        hand -> {
            Head("Nhập tay"); Field("Mật khẩu Wi-Fi của camera", pass) { pass = it }; Field("Địa chỉ luồng hình", url, KeyboardType.Uri) { url = it }
            Buttons { Pill("Quay lại") { hand = false }; Pill("Mở địa chỉ này", color = Blue) { r.streamUrl = url.trim(); r.savePrefs(); use() } }
        }
        near == null -> { Head("Tìm camera quanh xe"); Bar(1f); Body("Bật Wi-Fi trên camera trước nhé."); Buttons { Pill("Huỷ", onClick = close) } }
        else -> {
            Head("Chọn camera"); T("Mật khẩu mặc định 12345678, LANE tự điền.", 17, Modifier.padding(bottom = 10.dp), color = Soft)
            host.lastCam?.let { Option("Mở lại $it", "Lần trước") { use() } }
            near!!.forEach { s -> Option(s, if (DashcamWifi.looksLikeCam(s)) "Camera hành trình" else "Wi-Fi") { join(s) } }
            if (near!!.isEmpty()) T("Không thấy Wi-Fi nào. Bật Wi-Fi trên camera, bật vị trí của máy rồi thử lại.", 17, Modifier.padding(vertical = 10.dp), color = Soft)
            Option("Máy đã nối Wi-Fi camera rồi", "Chỉ dò luồng") { name = ""; probe() }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), Arrangement.spacedBy(10.dp, Alignment.End)) {
                Pill("Nhập tay") { hand = true }; Pill("Tìm lại") { near = null }; Pill("Huỷ", onClick = close) }
        }
    }
}

@Composable
private fun AboutSheet(version: String, close: () -> Unit) {
    Head("LANE $version")
    Body("Cảnh báo va chạm bằng camera: khoảng cách xe trước, xe cắt đầu, người đi bộ, xe trước đã chạy.")
    for ((n, l) in listOf(
        "comma.ai openpilot (model supercombo)" to "MIT License, © comma.ai",
        "YOLOX (model nhận diện vật thể)" to "Apache License 2.0, © Megvii",
        "ONNX Runtime" to "MIT License, © Microsoft",
        "Qualcomm AI Engine Direct (QNN)" to "Giấy phép Qualcomm, © Qualcomm Technologies",
        "UVCAndroid (webcam USB)" to "Apache License 2.0; libuvc BSD, libusb LGPL 2.1",
        "AndroidX, Jetpack Compose, CameraX, Kotlin" to "Apache License 2.0, © Google / JetBrains",
        "Phông chữ Be Vietnam Pro" to "SIL Open Font License 1.1, © The Be Vietnam Pro Project Authors")) {
        T(n, 15, weight = 500); T(l, 14, Modifier.padding(bottom = 8.dp), color = Sub)
    }
    T("LANE chỉ hỗ trợ, không thay người lái quan sát. Người lái luôn chịu trách nhiệm điều khiển xe.", 15, Modifier.padding(vertical = 10.dp), color = Soft)
    Buttons { Pill("Đóng", color = Blue, onClick = close) }
}
