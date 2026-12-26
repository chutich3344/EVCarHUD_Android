package com.kevin.evcarhud

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// Thứ màn lái cần biết. Runner chỉ thay khi nội dung đổi nên giao diện không phải dựng lại ở mỗi khung hình.
// level: 0 bình thường, 1 vàng (chú ý), 2 đỏ (nguy hiểm), 3 trắng (xe trước đã chạy)
data class DriveView(
    val dist: Int = -1, val level: Int = 0, val verb: String = "", val why: String = "", val icon: String = "",
    val ai: Int = AI_WAIT, val limit: Int = 0, val seen: Int = -1
) {
    companion object { const val AI_OK = 0; const val AI_WAIT = 1; const val AI_OFF = 2 }
}

// Tiến độ "Tự căn" khi xe chạy: 1 = xong. comma tắt thì không đo được chân trời, chỉ tìm mép capo.
data class FitView(val lanes: Boolean = false, val hor: Float = 0f, val hood: Float = 0f, val kmh: Int = 0, val comma: Boolean = true) {
    val done get() = hood >= 1f && (!comma || lanes && hor >= 1f)
}

// Chữ trên dải cảnh báo: việc cần làm, lý do, hình biển. cls là lớp COCO của vật cản, -1 nếu không rõ.
internal fun alertText(kind: String, level: Int, cls: Int, left: Boolean): Triple<String, String, String> {
    val icon = when (cls) { 0 -> "man"; 1, 3 -> "moto"; else -> "gap" }
    val who = when (cls) { 0 -> "Người phía trước"; 1, 3 -> "Xe máy phía trước"; else -> "Xe phía trước" }
    return when (kind) {
        "cutin" -> Triple(if (level >= 2) "Phanh!" else "Chú ý", "Xe cắt đầu " + if (left) "bên trái" else "bên phải", icon)
        "red" -> Triple("Đèn đỏ", "Giảm tốc, chuẩn bị dừng", "")
        "tail", "gap" -> Triple(if (level >= 2) "Giảm tốc!" else "Giữ khoảng cách", if (level >= 2) "Quá gần xe trước" else who, icon)
        else -> Triple(if (level >= 2) "Phanh!" else "Giữ khoảng cách", who, icon)
    }
}

/* ---------- Dải cảnh báo và số khoảng cách ---------- */
@Composable
internal fun DriveHud(v: DriveView, left: androidx.compose.ui.unit.Dp, right: androidx.compose.ui.unit.Dp) {
    val lv = v.level
    Box(Modifier.fillMaxWidth().height(124.dp).background(Brush.verticalGradient(listOf(Color(0xBB000000), Color(0x00000000)))))
    // Dải rơi xuống có nhún, cất lên nhanh
    val shown by animateFloatAsState(if (lv > 0) 1f else 0f, if (lv > 0) tween(500, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.45f, .5f, 1f)) else tween(280, easing = Out), label = "band")
    val hue by animateColorAsState(when (lv) { 1 -> Amber; 2 -> Red; 3 -> Color.White; else -> Color(0x00141414) }, tween(200), label = "hue")
    val ring = if (lv == 2) { val r by rememberInfiniteTransition(label = "pu").animateFloat(0f, 1f, infiniteRepeatable(tween(1000)), label = "pu"); r } else -1f
    Canvas(Modifier.fillMaxWidth().height(160.dp).graphicsLayer { translationY = (shown - 1f) * 190.dp.toPx() }) {
        val h = 124.dp.toPx(); val up = 60.dp.toPx()
        if (ring >= 0f) drawRect(Color(0xFFFF2A3D), Offset(0f, 0f), Size(size.width, h + 26.dp.toPx() * ring), alpha = .8f * (1f - ring))
        drawRect(hue, Offset(0f, -up), Size(size.width, h + up))
    }
    val ink = if (lv == 1 || lv == 3) Ink else Color.White
    Row(Modifier.fillMaxWidth().height(124.dp).padding(start = 24.dp + left, end = 24.dp + right), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (lv > 0) androidx.compose.runtime.key(v.verb, v.why) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) {
                    if (v.icon.isNotEmpty()) WarnSign(v.icon, Modifier.pop())
                    Column(Modifier.pop(delay = 50)) {
                        T(v.verb, if (lv == 2) 34 else 28, weight = 800, color = ink, line = 1.12f, maxLines = 1, tight = true)
                        if (v.why.isNotEmpty()) T(v.why, 20, weight = 500, color = ink, line = 1.12f)
                    }
                }
            }
        }
        val key = if (lv > 0) v.verb + v.why else ""
        Box(if (key.isEmpty()) Modifier else Modifier.pop(key)) {
            if (v.dist >= 0) Row {
                T("${v.dist}", 92, Modifier.alignByBaseline().semantics { contentDescription = "${v.dist} mét" }, 800, ink, 1f, maxLines = 1, tight = true, tnum = true)
                T("m", 33, Modifier.alignByBaseline().padding(start = 10.dp), 700, ink, 1f, maxLines = 1)
            } else T(when (v.ai) { DriveView.AI_OFF -> "AI đang tắt"; DriveView.AI_WAIT -> "Đang chờ AI"; else -> "Đường thoáng" }, 30, weight = 700, color = ink, maxLines = 1)
        }
        Row(Modifier.weight(1f).padding(end = 64.dp), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            if (v.limit > 0) LimitSign(v.limit)
            if (v.seen == 11) StopSign() else if (v.seen == 9 || v.seen in 91..93) LightSign(v.seen - 91)
        }
    }
}

private val LAMP = listOf(Color(0xFFFF1744), Color(0xFFFFC400), Color(0xFF00E676))     // đỏ, vàng, xanh
// Biển camera vừa đọc được
@Composable
private fun LimitSign(limit: Int) = Box(Modifier.pop(limit).size(62.dp), contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(62.dp)) { drawCircle(Color.White); drawCircle(Color(0xFFE53935), size.width / 2 - 4.dp.toPx(), style = Stroke(8.dp.toPx())) }
    T("$limit", if (limit >= 100) 21 else 26, weight = 800, color = Ink, maxLines = 1)
}
@Composable
private fun StopSign() = Box(Modifier.pop().size(58.dp), contentAlignment = Alignment.Center) {
    Glyph("M30 2H70L98 30V70L70 98H30L2 70V30Z", 100f, 58.dp, color = Color(0xFFD32F2F)); T("STOP", 16, weight = 800, maxLines = 1)
}
@Composable
private fun LightSign(on: Int) = Canvas(Modifier.pop().size(26.dp, 58.dp).semantics { contentDescription = when (on) { 0 -> "Đèn đỏ"; 1 -> "Đèn vàng"; 2 -> "Đèn xanh"; else -> "Có đèn giao thông" } }) {
    drawRoundRect(Color(0xFF26303A), cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()))
    for (i in 0..2) drawCircle(if (i == on) LAMP[i] else Color(if (on in 0..2) 0xFF46535E else 0xFF9FB0BA), 6.5.dp.toPx(), Offset(size.width / 2, size.height * (.2f + .3f * i)))
}

/* ---------- Màn báo và dòng ghi chú ---------- */
// Che cả hình khi LANE không cảnh báo được, để không ai tưởng app vẫn đang canh đường
@Composable
internal fun BigNote(title: String, text: String, dot: Color? = null, button: String? = null, onButton: () -> Unit = {}) {
    Box(Modifier.fillMaxSize().fade(ms = 250).background(Color(0xFF0B0B0B)).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.pop(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (dot != null) Box(Modifier.padding(bottom = 8.dp)) { Dot(dot, 18.dp) }
            T(title, 38, weight = 700, line = 1.1f, align = TextAlign.Center)
            T(text, 20, Modifier.widthIn(max = 460.dp), color = Soft, align = TextAlign.Center, maxLines = 4)
            if (button != null) Pill(button, Modifier.padding(top = 10.dp), Blue, onClick = onButton)
        }
    }
}

@Composable
internal fun BoxScope.SmallNote(text: String, left: androidx.compose.ui.unit.Dp, dot: Boolean = true, button: String? = null, onButton: () -> Unit = {}) {
    Row(Modifier.align(Alignment.BottomStart).padding(start = 14.dp + left, bottom = 14.dp).pop(text, 350).clip(RoundedCornerShape(22.dp))
        .background(Color(0xCC000000)).heightIn(min = 44.dp).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (dot) Dot()
        T(text, 17, Modifier.widthIn(max = 520.dp).padding(vertical = 10.dp), weight = 500)
        if (button != null) Box(Modifier.clickable(onClick = onButton).padding(horizontal = 6.dp, vertical = 10.dp)) { T(button, 17, weight = 700, color = Sky) }
    }
}

@Composable
internal fun GearButton(modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.press(.86f, onClick).size(56.dp).clip(CircleShape).background(Color(0x99000000)).semantics { contentDescription = "Mở cài đặt" },
        contentAlignment = Alignment.Center) { Glyph(GEAR, 24f, 28.dp, stroke = 2.4f) }
}
