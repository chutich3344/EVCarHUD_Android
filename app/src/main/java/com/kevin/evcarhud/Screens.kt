package com.kevin.evcarhud

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal val CAMS = listOf("Điện thoại", "USB", "Cam hành trình")
internal val ROADS = listOf("Trong phố", "Cao tốc", "Mưa")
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

/* ---------- Cài đặt: một trang, chỉ những thứ người lái cần đổi. Phần còn lại app tự lo ---------- */
@Composable
internal fun MainPage(r: Runner, version: String, dir: Int, go: Go) = Page("Cài đặt", { go.nav("") },
    { Box(Modifier.press(.96f) { go.act("about") }.heightIn(min = 56.dp), contentAlignment = Alignment.CenterEnd) { T("LANE $version", 16, color = Sub, maxLines = 1) } }) {
    @Composable fun row(i: Int, name: String, body: @Composable RowScope.() -> Unit) {
        Column(Modifier.weight(1f).fillMaxWidth().page(dir, i)) {
            Line()
            Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { T(name, 20, Modifier.width(190.dp), 700); body() }
        }
    }
    @Composable fun link(i: Int, name: String, note: String, onClick: () -> Unit) {
        Column(Modifier.weight(1f).fillMaxWidth().page(dir, i).clickable(role = Role.Button, onClick = onClick)) {
            Line()
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                T(name, 20, Modifier.width(190.dp), 700); T(note, 16, Modifier.weight(1f), color = Sub, maxLines = 1); Glyph(NEXT, 24f, 28.dp, stroke = 2.4f)
            }
        }
    }
    row(0, "Âm báo") {
        Seg(listOf("Tắt", "Tiếng tít", "Giọng đọc"), if (r.mute) 0 else r.alertSound + 1, high = 44.dp) {
            r.mute = it == 0; if (it > 0) r.alertSound = it - 1
            r.savePrefs()
            if (it == 2 && !r.voice.ready) go.toast("Chưa đọc được: ${r.voice.note}. Tạm dùng tiếng tít") else if (it > 0) r.testSound()
        }
    }
    row(1, "Loại đường") { Seg(ROADS, r.roadMode, high = 44.dp) { r.roadMode = it; r.savePrefs() } }
    row(2, "Nguồn hình") { Seg(CAMS, r.camKind.ordinal, high = 44.dp) { go.source(it) } }
    row(3, "Gửi sang box") {
        Box(Modifier.weight(1f).fillMaxHeight().clickable { go.nav("box") }, contentAlignment = Alignment.CenterStart) { T(boxLine(r.box), 16, color = Sub, maxLines = 1) }
        Box(Modifier.toggleable(r.box.on, role = Role.Switch) { r.box.switch(it) }.padding(vertical = 9.dp).semantics { contentDescription = "Gửi sang box" }) { Knob(r.box.on) }
    }
    link(4, "Căn camera", "Tự căn, kéo vạch, chỉnh số mét") { go.nav("fit") }
    link(5, "Gửi nhật ký", "Gom hết vào một tệp, đưa lên Google Drive") { go.act("log") }
    Spacer(Modifier.height(10.dp))
}

/* ---------- Ghép với box ---------- */
@Composable
internal fun BoxPage(r: Runner, dir: Int, go: Go) = Page("Ghép với box", { go.nav("main") }) {
    val b = r.box
    Row(Modifier.weight(1f).padding(bottom = 20.dp).page(dir, 1), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(36.dp)) {
        Column(Modifier.weight(1f)) {
            T("Nhập mã này trong ô LANE trên EVLauncher, chỉ một lần. Lúc ghép, điện thoại và box ở chung một Wi-Fi. Sau đó hai máy nối thẳng với nhau.", 18, color = Soft)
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
