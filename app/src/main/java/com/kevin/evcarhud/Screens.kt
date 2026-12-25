package com.kevin.evcarhud

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal val CAMS = listOf("Điện thoại", "USB", "Cam hành trình")
internal val ROADS = listOf("Trong phố", "Cao tốc", "Mưa")
private val TABS = listOf("Căn camera", "AI và làm mát", "Âm thanh, màn hình", "Nhật ký, thử máy")
private val HOODS = floatArrayOf(.05f, .15f, .25f, .35f)

// Một lần cảnh báo đã lưu, viết sẵn thành chữ để hiện
class EventView(val id: String, val name: String, val time: String, val note: String, val dist: String, val ok: Boolean?)

// "Mức 2 · TTC · Ô tô · 12 m · 40 km/h" -> tên dễ hiểu
internal fun eventName(info: String): String = when {
    "cắt đầu" in info -> "Xe cắt đầu"
    "Người" in info -> "Người phía trước"
    "bám đuôi" in info || "khoảng cách" in info -> "Quá gần xe trước"
    else -> "Sắp chạm xe trước"
}

@Composable
internal fun BackTitle(title: String, onBack: () -> Unit) {
    Row(Modifier.press(.96f, onBack).heightIn(min = 56.dp).padding(end = 20.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) { Glyph(BACK, 24f, 28.dp, stroke = 2.4f); T(title, 26, weight = 800, maxLines = 1) }
}

// Khung chung: đầu trang 70, dưới là nội dung
@Composable
private fun Page(title: String, onBack: () -> Unit, side: @Composable () -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(70.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            BackTitle(title, onBack); side()
        }
        body()
    }
}

internal class Go(val nav: (String) -> Unit, val source: (Int) -> Unit, val act: (String) -> Unit, val toast: (String) -> Unit)

private fun boxLine(b: BoxLink) = if (!b.on) "Đang tắt" else "${if (b.connected) "Đã nối" else "Chưa có box"}, mã ghép ${b.code.take(3)} ${b.code.drop(3)}"

/* ---------- Cài đặt: năm dòng ---------- */
@Composable
internal fun MainPage(r: Runner, dir: Int, go: Go) = Page("Cài đặt", { go.nav("") }) {
    @Composable fun row(i: Int, name: String, body: @Composable () -> Unit) {
        Column(Modifier.weight(1f).fillMaxWidth().page(dir, i)) {
            Line()
            Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { T(name, 20, Modifier.width(190.dp), 700); body() }
        }
    }
    row(0, "Âm báo") {
        Seg(listOf("Tắt", "Tiếng tít", "Giọng đọc"), if (r.mute) 0 else r.alertSound + 1) {
            r.mute = it == 0; if (it > 0) r.alertSound = it - 1
            r.savePrefs()
            if (it == 2 && !r.voice.ready) go.toast("Chưa đọc được: ${r.voice.note}. Tạm dùng tiếng tít") else if (it > 0) r.testSound()
        }
    }
    row(1, "Loại đường") { Seg(ROADS, r.roadMode) { r.roadMode = it; r.savePrefs() } }
    row(2, "Nguồn hình") { Seg(CAMS, r.camKind.ordinal) { go.source(it) } }
    Column(Modifier.weight(1f).fillMaxWidth().page(dir, 3)) {
        Line()
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).fillMaxHeight().clickable { go.nav("box") }, verticalAlignment = Alignment.CenterVertically) {
                T("Gửi sang box", 20, Modifier.width(190.dp), 700); T(boxLine(r.box), 16, color = Sub, maxLines = 1)
            }
            Box(Modifier.toggleable(r.box.on, role = Role.Switch) { r.box.switch(it) }.padding(vertical = 9.dp).semantics { contentDescription = "Gửi sang box" }) { Knob(r.box.on) }
        }
    }
    Column(Modifier.weight(1f).fillMaxWidth().page(dir, 4).clickable { go.nav("adv") }) {
        Line()
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            T("Nâng cao", 20, Modifier.width(190.dp), 700); T("Căn camera, làm mát, nhật ký", 16, Modifier.weight(1f), color = Sub); Glyph(NEXT, 24f, 28.dp, stroke = 2.4f)
        }
    }
}

/* ---------- Nâng cao ---------- */
@Composable
internal fun AdvPage(r: Runner, tab: Int, onTab: (Int) -> Unit, dir: Int, go: Go) = Page("Nâng cao", { go.nav("main") }) {
    Column(Modifier.weight(1f).page(dir, 1)) {
        Line()
        Row(horizontalArrangement = Arrangement.spacedBy(26.dp)) {
            Box(Modifier.width(210.dp).padding(vertical = 12.dp)) {
                val y by animateDpAsState((tab * 60).dp, tween(400, easing = Slip), label = "tab")
                Box(Modifier.offset(y = y).fillMaxWidth().height(54.dp).clip(RoundedCornerShape(12.dp)).background(Color.White))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TABS.forEachIndexed { i, t ->
                        Box(Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(12.dp)).selectable(i == tab, role = Role.Tab) { onTab(i) }.padding(horizontal = 16.dp),
                            contentAlignment = Alignment.CenterStart) { T(t, 18, weight = if (i == tab) 700 else 500, color = if (i == tab) Ink else Color.White, maxLines = 1) }
                    }
                }
            }
            key(tab) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).rise(ms = 340).padding(bottom = 20.dp)) {
                    when (tab) { 0 -> FitTab(r, go); 1 -> AiTab(r); 2 -> SoundTab(r); else -> LogTab(r, go) }
                }
            }
        }
    }
}

@Composable
private fun FitTab(r: Runner, go: Go) {
    NavRow("Căn vạch trên hình", "Kéo mép capo và chân trời ngay trên hình camera.", bold = true) { go.nav("fit") }
    SegRow("Che vùng capo", "Phần đáy khung bị capo hoặc taplo che thì không nhận diện. Đang che ${(r.hoodCut * 100).roundToInt()}%.",
        listOf("Tự động", "5%", "15%", "25%", "35%"),
        if (r.hoodAuto) 0 else 1 + (HOODS.indices.minByOrNull { abs(HOODS[it] - r.hoodCut) } ?: 1)) {
        r.hoodAuto = it == 0; if (it > 0) r.hoodCut = HOODS[it - 1]
        r.savePrefs()
    }
    SlideRow("FOV ngang camera", "${r.hfov.roundToInt()}°", r.hfov, 20f..140f, "Cam 70mai tự đặt 98°. Chỉ chỉnh khi số mét bị sai.", r::saveFov) { r.hfov = it }
    SlideRow("Đường chân trời", "${(r.horizon * 100).roundToInt()}%", r.horizon, HOR_MIN..HOR_MAX, "Tính từ mép trên khung hình.", r::savePrefs) { r.horizon = it }
    SwitchRow("Tự hiệu chỉnh", "Xe chạy thẳng trên 20 km/h thì tự chỉnh chân trời và độ lệch ngang.", r.autoCal) { r.autoCal = it; r.savePrefs() }
    SlideRow("Chiều cao camera", "%.2f m".format(r.camH).replace('.', ','), r.camH, .6f..2.2f, "Từ mặt đường tới ống kính.", r::savePrefs) { r.camH = it }
    NavRow("Hiệu chỉnh bằng khoảng cách thật", "Dừng sau một xe, đo khoảng cách thật rồi nhập.") { go.act("real") }
}

@Composable
private fun AiTab(r: Runner) {
    SwitchRow("Nhận diện vật thể (YOLO)", "Ô tô, xe máy, người, đèn giao thông, biển STOP." +
        if (r.yoloError.isNotEmpty()) " Không chạy được: ${r.yoloError}" else "", r.yoloOn) { r.yoloOn = it }
    SwitchRow("Tiết kiệm nhiệt", "AI nhìn đường 10 lần/giây, nhanh hơn khi có nguy cơ.", r.ecoMode) { r.ecoMode = it; r.savePrefs() }
    SwitchRow("Dùng comma.ai", "Dải đường, vạch làn và đoán xe phía trước." +
        (if (r.commaOn && r.commaOnWhat.isNotEmpty()) " Đang chạy trên ${r.commaOnWhat}." else "") +
        (if (r.commaOn && r.commaError.isNotEmpty()) " Không chạy được: ${r.commaError}. Tắt rồi bật lại để thử lại." else ""), r.commaOn) { r.setComma(it) }
    SwitchRow("comma.ai bản nhẹ", "61 MB thay bản lớn 756 MB. Đổi xong phải tải và nạp lại, mất vài phút.", r.commaSmall) { r.useSmallComma(it) }
    SwitchRow("Tự giảm tải khi nóng", "Giãn nhịp YOLO và NPU theo nhiệt độ máy.", r.thermalAuto) { r.thermalAuto = it }
    SwitchRow("Có sò lạnh", "Bật khi gắn quạt làm lạnh sau lưng máy.", r.cooler) { r.cooler = it; r.savePrefs() }
    SlideRow("Nhiệt độ mục tiêu", "${r.coolTarget.roundToInt()}°C", r.coolTarget, 35f..45f, "Pin gần tới mức này thì app giảm nhịp AI.", r::savePrefs) { r.coolTarget = it }
    SwitchRow("Hình camera qua GPU", "Tắt nếu hình bị xoay sai hoặc đen.", r.gpuPreview) { r.gpuPreview = it; r.savePrefs(); r.restartCamera() }
}

@Composable
private fun SoundTab(r: Runner) {
    SlideRow("Âm lượng cảnh báo", "${r.beepVolume.roundToInt()}%", r.beepVolume, 10f..100f, "Tương đối so với âm lượng phương tiện của máy.",
        { r.applyBeepVolume(); r.savePrefs(); r.testSound() }) { r.beepVolume = it }
    NavRow("Thử âm báo") { r.testSound() }
    SwitchRow("Phản chiếu kính lái", "Nền đen, chỉ chữ số và cảnh báo, lật gương.", r.reflect) { r.reflect = it; r.savePrefs() }
    SwitchRow("Giảm sáng khi đứng yên", "Xe dừng quá 20 giây thì màn hình tối bớt.", r.dimStill) { r.dimStill = it; r.savePrefs() }
}

@Composable
private fun LogTab(r: Runner, go: Go) {
    NavRow(if (r.running) "Dừng camera" else "Chạy camera", if (r.running) "Đang chạy" else "Mở ${CAMS[r.camKind.ordinal].lowercase()}") { go.act("run") }
    NavRow("Chạy video test", "Chọn video, xác nhận rồi chạy") { go.act("video") }
    if (r.box.on) NavRow("Đổi mã ghép", "Box đang nối sẽ phải nhập lại mã mới.") { r.box.changeCode(); go.nav("box") }
    NavRow("Xem lại cảnh báo", "Ảnh 2 giây trước và sau mỗi lần cảnh báo; đánh dấu đúng hoặc nhầm.") { go.nav("review") }
    NavRow("Sao chép nhật ký kết nối", "Nhật ký cam Wi-Fi, có số đo độ trễ. Dán vào tin nhắn để gửi.") { go.act("camlog") }
    SwitchRow("Giữ nhịp video", "Phát video test đúng tốc độ thật.", r.capFps) { r.capFps = it }
    SwitchRow("Nhật ký cảnh báo", if (r.logOn) r.logInfo() else "Ghi mỗi lần cảnh báo ra file để xem lại.", r.logOn) { r.logOn = it; r.savePrefs() }
    SwitchRow("Thu ảnh huấn luyện", "1 ảnh mỗi 5 giây khi xe chạy.", r.collectData) { r.collectData = it; r.savePrefs() }
    InfoRow("Trạng thái hoạt động", r.status)
    if (r.thermalLine.isNotEmpty()) InfoRow("Nhiệt độ", r.thermalLine)
    NavRow("Nhật ký nhiệt", "Bấm để gửi file qua Zalo, Gmail, Drive.") { go.act("thermal") }
    NavRow("Lưu tất cả vào Download", "Nhật ký, ảnh cảnh báo và ảnh huấn luyện.") { r.saveAllToDownloads() }
    InfoRow("GPS", r.gps.statusText().removePrefix("GPS: "))
    if (r.lastExit.isNotEmpty()) InfoRow("Lần thoát trước", r.lastExit)
    NavRow("Xem lại hướng dẫn lần đầu", "Ba bước cấp quyền, chọn nguồn hình, căn vạch.") { go.nav("hi") }
    NavRow("Về LANE", "Phiên bản, bản quyền") { go.act("about") }
}

/* ---------- Ghép với box ---------- */
@Composable
internal fun BoxPage(r: Runner, dir: Int, go: Go) = Page("Ghép với box", { go.nav("main") }) {
    val b = r.box
    Row(Modifier.weight(1f).padding(bottom = 20.dp).page(dir, 1), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
        Column(Modifier.weight(1f)) {
            T("Nhập mã này trong ô LANE trên EVLauncher, chỉ một lần. Box dùng chung Wi-Fi với điện thoại, hoặc bắt điểm phát của điện thoại.", 18, color = Soft)
            Row(Modifier.padding(top = 8.dp, bottom = 14.dp).semantics { contentDescription = "Mã ghép ${b.code}" }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                b.code.forEachIndexed { i, c ->
                    Box(Modifier.padding(start = if (i == 3) 12.dp else 0.dp).pop(b.code, 400, i * 50).size(54.dp, 76.dp).clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF2D2D2C)), contentAlignment = Alignment.Center) { T("$c", 42, weight = 800, maxLines = 1) }
                }
            }
            Pill("Đổi mã") { b.changeCode() }
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            val ok = b.on && b.connected
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph2(PHONE_ART); Beam(ok, Modifier.weight(1f, fill = false).width(150.dp)); Glyph2(BOX_ART)
            }
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (b.on) Dot(if (ok) Lock else Amber)
                T(if (!b.on) "Đang tắt gửi sang box" else if (b.error.isNotEmpty()) b.error else if (ok) "Đã nối, box đang nhận hình" else "Đang chờ box nhập mã", 20, weight = 700)
            }
            if (!b.on) Pill("Bật gửi sang box", Modifier.padding(top = 12.dp), Blue) { b.switch(true) }
        }
    }
}

// Dây nối: tia sáng chạy từ điện thoại sang box khi đã nối
@Composable
private fun Beam(ok: Boolean, modifier: Modifier) {
    val p = if (ok) { val v by rememberInfiniteTransition(label = "rn").animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "rn"); v } else 0f
    Canvas(modifier.height(6.dp).clip(RoundedCornerShape(3.dp))) {
        drawRect(if (ok) Green else Color(0xFF5B5B58))
        if (ok) { val w = 46.dp.toPx(); val x = -w + (size.width + w) * p
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.White, Color.Transparent), x, x + w), Offset(x, 0f), Size(w, size.height)) }
    }
}
private const val PHONE_ART = 0
private const val BOX_ART = 1
@Composable
private fun Glyph2(kind: Int) = Canvas(Modifier.size(104.dp)) {
    val k = size.width / 100f
    fun rr(x: Float, y: Float, w: Float, h: Float, r: Float, c: Color, line: Boolean = false) = drawRoundRect(c, Offset(x * k, y * k), Size(w * k, h * k),
        androidx.compose.ui.geometry.CornerRadius(r * k), if (line) Stroke(3 * k) else androidx.compose.ui.graphics.drawscope.Fill)
    if (kind == PHONE_ART) {
        rr(8f, 28f, 84f, 44f, 9f, Color(0xFF2D2D2C)); rr(8f, 28f, 84f, 44f, 9f, Color.White, true)
        drawPath(androidx.compose.ui.graphics.Path().apply { moveTo(42 * k, 72 * k); lineTo(48 * k, 44 * k); lineTo(52 * k, 44 * k); lineTo(58 * k, 72 * k); close() }, Blue)
    } else {
        rr(8f, 20f, 84f, 56f, 7f, Color(0xFF2D2D2C)); rr(8f, 20f, 84f, 56f, 7f, Color.White, true)
        rr(16f, 28f, 26f, 40f, 3f, Blue); rr(46f, 28f, 38f, 40f, 3f, Color(0xFF565653))
    }
}

/* ---------- Xem lại cảnh báo ---------- */
@Composable
internal fun ReviewPage(host: LaneHost, dir: Int, go: Go, onOpen: (EventView) -> Unit) {
    val list by produceState<List<EventView>?>(null) { value = withContext(Dispatchers.IO) { host.events() } }
    Page("Xem lại cảnh báo", { go.nav("adv") }, { list?.let { if (it.isNotEmpty()) T("${it.size} lần gần nhất, vuốt ngang để xem", 16, color = Sub) } }) {
        val l = list ?: return@Page
        if (l.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 50.dp), contentAlignment = Alignment.Center) {
            Column(Modifier.pop(), horizontalAlignment = Alignment.CenterHorizontally) {
                T("Chưa có lần cảnh báo nào", 26, weight = 700); T("Lần tới LANE báo nguy hiểm thì ảnh sẽ nằm ở đây.", 18, Modifier.padding(top = 6.dp), color = Soft)
            }
        } else LazyRow(Modifier.weight(1f).padding(top = 4.dp, bottom = 22.dp).page(dir, 1), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(l, key = { _, e -> e.id }) { _, e ->
                val pic by produceState<ImageBitmap?>(null, e.id) { value = withContext(Dispatchers.IO) { host.thumb(e) } }
                Column(Modifier.width(340.dp).fillMaxHeight().press(.96f) { onOpen(e) }.clip(RoundedCornerShape(20.dp)).background(Card)) {
                    Box(Modifier.fillMaxWidth().height(191.dp).background(Color(0xFF1B1B1B))) {
                        pic?.let { Image(it, null, Modifier.fillMaxSize().fade(), contentScale = ContentScale.Crop) }
                    }
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Column(Modifier.weight(1f)) { T(e.name, 18, weight = 700, line = 1.25f); T(e.time, 15, Modifier.padding(top = 3.dp), color = Sub) }
                        e.ok?.let { Tag(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Tag(ok: Boolean) = Box(Modifier.clip(RoundedCornerShape(12.dp)).background(if (ok) Green else Red).padding(horizontal = 10.dp, vertical = 3.dp)) {
    T(if (ok) "Đúng" else "Nhầm", 14, weight = 700) }

@Composable
internal fun EventPage(host: LaneHost, e: EventView, dir: Int, go: Go) = Page(e.name, { go.nav("review") }) {
    val shots by produceState<List<ImageBitmap>>(emptyList()) { value = withContext(Dispatchers.IO) { host.shots(e) } }
    var at by remember { mutableStateOf(0) }
    var ok by remember { mutableStateOf(e.ok) }
    LaunchedEffect(shots.size) { while (shots.size > 1) { delay(250); at = (at + 1) % shots.size } }
    Row(Modifier.weight(1f).padding(bottom = 20.dp).page(dir, 1), horizontalArrangement = Arrangement.spacedBy(26.dp)) {
        Box(Modifier.fillMaxHeight().aspectRatio(16f / 9f, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(18.dp)).background(Color(0xFF1B1B1B))) {
            shots.getOrNull(at)?.let { Image(it, "2 giây trước và sau cảnh báo", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            if (shots.size > 1) Canvas(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(12.dp)) {
                val y = 4.dp.toPx()
                drawRect(Color(0x55FFFFFF), Offset(0f, y)); drawRect(Color.White, Offset(0f, y), Size(size.width * (at + 1) / shots.size, size.height))
                drawRect(Color(0xFFFF4B5C), Offset(size.width / 2 - 2.dp.toPx(), 0f), Size(4.dp.toPx(), size.height))
            }
        }
        Column(Modifier.weight(1f)) {
            T(e.dist.ifEmpty { e.name }, 26, weight = 700, line = 1.15f)
            T("${e.time}. Đang chiếu lại 2 giây trước và sau lúc báo.", 17, Modifier.padding(top = 6.dp), color = Soft)
            if (e.note.isNotEmpty()) T(e.note, 15, Modifier.padding(top = 4.dp), color = Sub)
            for ((label, v) in listOf("Báo đúng" to true, "Báo nhầm" to false)) {
                val on = ok == v
                key(label, on) {
                    Pill(label, Modifier.padding(top = 12.dp).then(if (on) Modifier.pop(ms = 350) else Modifier).fillMaxWidth(), if (on) (if (v) Green else Red) else Chip) {
                        ok = if (on) null else v
                        host.mark(e, ok)
                        go.toast(when (ok) { null -> "Đã bỏ đánh dấu"; true -> "Đã đánh dấu báo đúng"; else -> "Đã đánh dấu báo nhầm" })
                    }
                }
            }
        }
    }
}

/* ---------- Lần đầu mở app ---------- */
@Composable
internal fun HelloPage(r: Runner, step: Int, denied: Int, dir: Int, onSource: (Int) -> Unit, onPerm: () -> Unit, onNext: () -> Unit, onFit: () -> Unit, onEnd: () -> Unit) {
    key(step) {
        Column(Modifier.fillMaxHeight().widthIn(max = 640.dp).page(dir, 0), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
            T(listOf("Cho LANE xem đường", "Lấy hình từ đâu?", "Gắn máy cho thẳng")[step], 38, weight = 700, line = 1.1f)
            T(listOf("Android sẽ hỏi lần lượt: camera để đo khoảng cách, vị trí để biết xe chạy hay dừng, thiết bị ở gần để nối camera hành trình và box, và thông báo.", "Đổi lại lúc nào cũng được trong Cài đặt.",
                "Gắn sau kính lái, nằm ngang, thấy rõ vạch đường. Bước cuối là kéo hai vạch cho khớp với hình.")[step], 19, color = Soft)
            if (step == 1) Seg(CAMS, r.camKind.ordinal, onSelect = onSource)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (step) {
                    0 -> { Pill("Cho phép các quyền", Modifier.shake(denied), Blue, onClick = onPerm); if (denied > 0) Pill("Để sau", onClick = onNext) }
                    1 -> Pill("Tiếp tục", color = Blue, onClick = onNext)
                    else -> { Pill("Căn vạch", color = Blue, onClick = onFit); Pill("Để sau", onClick = onEnd) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (i in 0..2) Box(Modifier.size(44.dp, 5.dp).clip(RoundedCornerShape(3.dp)).background(if (i <= step) Blue else Color(0x33FFFFFF)))
            }
        }
    }
}

@Composable
private fun Modifier.shake(n: Int): Modifier {
    if (n == 0) return this
    val a = remember(n) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(n) { a.animateTo(1f, tween(300)) }
    return graphicsLayer { translationX = kotlin.math.sin(a.value * 6.283f) * -7.dp.toPx() }
}

@Composable
internal fun Boot(onEnd: () -> Unit) {
    var out by remember { mutableStateOf(false) }
    val a by animateFloatAsState(if (out) 0f else 1f, tween(345), label = "bo") { if (out) onEnd() }
    LaunchedEffect(Unit) { delay(805); out = true }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = a }.background(Color(0xFF0D0D0D)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Logo(Modifier.pop(ms = 500)); T("LANE", 30, Modifier.rise(ms = 400, delay = 120), 800)
        }
    }
}
