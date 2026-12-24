package com.kevin.evcarhud

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Bộ mảnh giao diện của bản tối giản, đúng số đo và nhịp chuyển động của bản mô phỏng đã duyệt.
// Cả app vẽ trên "sân khấu" cao 400 đơn vị (xem LaneStage), nên dp và sp ở đây bằng đúng px trong bản mô phỏng.

internal val Panel = Color(0xFF141414)
internal val Card = Color(0xFF242423)
internal val Chip = Color(0xFF343432)
internal val Blue = Color(0xFF2F7DE1)
internal val Sky = Color(0xFF8FC0FF)
internal val Green = Color(0xFF2F9E60)
internal val Lock = Color(0xFF3FD17F)
internal val Amber = Color(0xFFFFC400)
internal val Red = Color(0xFFD3112B)
internal val Soft = Color(0xFFD2D2CE)
internal val Sub = Color(0xFFC4C4BF)
internal val Ink = Color(0xFF131313)
private val Off = Color(0xFF5B5B58)
private val Hair = Color(0x24FFFFFF)

// Nảy quá rồi về chỗ / trượt có nhún nhẹ / vào nhanh rồi chậm dần: giống EVLauncher
internal val Zo = CubicBezierEasing(.3f, 1.7f, .5f, 1f)
internal val Slip = CubicBezierEasing(.3f, 1.35f, .5f, 1f)
internal val Out = CubicBezierEasing(.2f, .8f, .2f, 1f)

internal val LocalLaneFont = staticCompositionLocalOf<FontFamily> { FontFamily.Default }

@Composable
internal fun T(text: String, size: Int, modifier: Modifier = Modifier, weight: Int = 400, color: Color = Color.White,
               line: Float = 1.3f, align: TextAlign? = null, maxLines: Int = Int.MAX_VALUE, tight: Boolean = false, tnum: Boolean = false) {
    Text(text, modifier, maxLines = maxLines, softWrap = maxLines > 1, style = TextStyle(
        color = color, fontSize = size.sp, fontWeight = FontWeight(weight), fontFamily = LocalLaneFont.current,
        lineHeight = (size * line).sp, letterSpacing = if (tight) (size * -0.02f).sp else TextUnit.Unspecified,
        fontFeatureSettings = if (tnum) "tnum" else null, textAlign = align ?: TextAlign.Unspecified))
}

// Hiện ra một lần khi vào màn (hoặc khi key đổi)
@Composable
internal fun Modifier.enter(key: Any? = Unit, ms: Int = 340, delay: Int = 0, ease: Easing = Out, from: GraphicsLayerScope.(Float) -> Unit): Modifier {
    val a = remember(key) { Animatable(0f) }
    LaunchedEffect(key) { a.animateTo(1f, tween(ms, delay, ease)) }
    return graphicsLayer { alpha = (a.value * 1.4f).coerceIn(0f, 1f); from(a.value) }
}
@Composable internal fun Modifier.pop(key: Any? = Unit, ms: Int = 400, delay: Int = 0, ease: Easing = Zo) =
    enter(key, ms, delay, ease) { val s = .6f + .4f * it; scaleX = s; scaleY = s }
@Composable internal fun Modifier.fade(key: Any? = Unit, ms: Int = 220) = enter(key, ms, 0, LinearEasing) {}
@Composable internal fun Modifier.rise(key: Any? = Unit, ms: Int = 400, delay: Int = 0, ease: Easing = Out) =
    enter(key, ms, delay, ease) { translationY = (1f - it) * 60.dp.toPx() }
// Trang: đi tới thì trượt từ phải vào, quay lại thì từ trái, từng dòng nối nhau
@Composable internal fun Modifier.page(dir: Int, i: Int) =
    enter(Unit, 340, i * 30, Out) { translationX = (1f - it) * (if (dir >= 0) 70 else -50).dp.toPx() }

@Composable
internal fun Modifier.press(scale: Float = .93f, onClick: () -> Unit): Modifier {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) scale else 1f, tween(300, easing = Zo), label = "press")
    return graphicsLayer { scaleX = s; scaleY = s }.clickable(src, indication = null, role = Role.Button, onClick = onClick)
}

@Composable
internal fun Pill(text: String, modifier: Modifier = Modifier, color: Color = Chip, ink: Color = Color.White, onClick: () -> Unit) {
    Box(modifier.press(onClick = onClick).clip(RoundedCornerShape(14.dp)).background(color).heightIn(min = 52.dp).padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center) { T(text, 18, weight = 700, color = ink, maxLines = 1) }
}

// Ô chọn: miếng trắng trượt sang mục được chọn. selected < 0 = chưa chọn
@Composable
internal fun Seg(labels: List<String>, selected: Int, modifier: Modifier = Modifier, size: Int = 18, high: Dp = 50.dp, onSelect: (Int) -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth().height(high)) {
        val gap = 6.dp
        val w = (maxWidth - gap * (labels.size - 1)) / labels.size
        val x by animateDpAsState((w + gap) * selected.coerceAtLeast(0), tween(380, easing = Slip), label = "seg")
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (i in labels.indices) Box(Modifier.width(w).height(high).clip(RoundedCornerShape(12.dp)).background(Color(0xFF2D2D2C)))
        }
        if (selected >= 0) Box(Modifier.offset(x = x).width(w).height(high).clip(RoundedCornerShape(12.dp)).background(Color.White))
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            labels.forEachIndexed { i, t ->
                val c by animateColorAsState(if (i == selected) Ink else Color.White, tween(200), label = "segInk")
                Box(Modifier.width(w).height(high).clip(RoundedCornerShape(12.dp)).selectable(i == selected, role = Role.RadioButton) { onSelect(i) },
                    contentAlignment = Alignment.Center) { T(t, size, weight = if (i == selected) 700 else 500, color = c, maxLines = 1) }
            }
        }
    }
}

@Composable
internal fun Knob(on: Boolean) {
    val x by animateDpAsState(if (on) 29.dp else 3.dp, tween(350, easing = Zo), label = "knob")
    val c by animateColorAsState(if (on) Blue else Off, tween(250), label = "track")
    Box(Modifier.size(60.dp, 34.dp).clip(RoundedCornerShape(17.dp)).background(c)) {
        Box(Modifier.offset(x = x, y = 3.dp).size(28.dp).clip(CircleShape).background(Color.White))
    }
}

/* ---------- Dòng cài đặt ---------- */
@Composable internal fun Line() = Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))

@Composable
private fun RowText(title: String, desc: String?, modifier: Modifier = Modifier, bold: Boolean = false) = Column(modifier) {
    T(title, 17, weight = if (bold) 700 else 400)
    if (!desc.isNullOrEmpty()) T(desc, 14, Modifier.padding(top = 2.dp), color = Color(0xFFB0B0B4), line = 1.35f)
}

@Composable
internal fun SwitchRow(title: String, desc: String?, on: Boolean, onToggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onToggle).padding(horizontal = 4.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        RowText(title, desc, Modifier.weight(1f)); Knob(on)
    }
    Line()
}

@Composable
internal fun NavRow(title: String, desc: String? = null, bold: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        RowText(title, desc, Modifier.weight(1f), bold); T("›", 24, color = Color(0xFF9A9A9F))
    }
    Line()
}

@Composable
internal fun InfoRow(title: String, desc: String) {
    RowText(title, desc, Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 14.dp)); Line()
}

@Composable
internal fun SegRow(title: String, desc: String?, labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 14.dp)) {
        T(title, 17)
        Seg(labels, selected, Modifier.padding(top = 10.dp, bottom = 4.dp), 14, 44.dp, onSelect)
        if (desc != null) T(desc, 14, Modifier.padding(top = 2.dp), color = Color(0xFFB0B0B4), line = 1.35f)
    }
    Line()
}

@Composable
internal fun SlideRow(title: String, value: String, v: Float, range: ClosedFloatingPointRange<Float>, desc: String?,
                      onDone: () -> Unit = {}, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 14.dp)) {
        Row { T(title, 17, Modifier.weight(1f)); T(value, 17, tnum = true) }
        Slider(v.coerceIn(range), onChange, Modifier.fillMaxWidth().height(44.dp), valueRange = range, onValueChangeFinished = onDone,
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Blue, inactiveTrackColor = Off))
        if (desc != null) T(desc, 14, color = Color(0xFFB0B0B4), line = 1.35f)
    }
    Line()
}

/* ---------- Hình vẽ ---------- */
private fun path(d: String): Path = PathParser().parsePathString(d).toPath()

@Composable
internal fun Glyph(d: String, box: Float, size: Dp, modifier: Modifier = Modifier, color: Color = Color.White, stroke: Float = 0f) {
    val p = remember(d) { path(d) }
    Canvas(modifier.size(size)) {
        val k = this.size.minDimension / box
        scale(k, k, androidx.compose.ui.geometry.Offset.Zero) {
            if (stroke > 0f) drawPath(p, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)) else drawPath(p, color)
        }
    }
}
internal const val BACK = "M15 5L8 12L15 19"
internal const val NEXT = "M9 5L16 12L9 19"
internal const val GEAR = "M4 7H13M19 7H20M4 17H5M11 17H20M18.6 7A2.6 2.6 0 1 1 13.4 7A2.6 2.6 0 1 1 18.6 7M10.6 17A2.6 2.6 0 1 1 5.4 17A2.6 2.6 0 1 1 10.6 17"
private const val LOGO = "M9 3L4 21H6.5L10.5 3ZM15 3L20 21H17.5L13.5 3ZM11.2 4H12.8V8H11.2ZM11.2 11H12.8V15H11.2ZM11.2 18H12.8V21H11.2Z"

@Composable
internal fun Logo(modifier: Modifier = Modifier) {
    Box(modifier.size(104.dp).clip(RoundedCornerShape(28.dp))
        .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF3B8CF2), Color(0xFF1B57B0)))),
        contentAlignment = Alignment.Center) { Glyph(LOGO, 24f, 68.dp) }
}

// Biển tam giác cạnh chữ cảnh báo
private val SIGNS = mapOf(
    "gap" to "M36 60h28l4 9v10H32V69zM41 39h18l3 7v6H38v-6z",
    "moto" to "M56 38A6 6 0 1 1 44 38A6 6 0 1 1 56 38M41 47h18v15H41zM32 57h8l2 3h16l2-3h8v5h-7l-3 3v3H42v-3l-3-3h-7zM46 69h8v11h-8z",
    "man" to "M57 37A6 6 0 1 1 45 37A6 6 0 1 1 57 37M45 45h10l7 11-4 3-5-5v9l8 15-6 3-7-13-6 13-6-3 7-15v-8l-5 5-4-3z")

@Composable
internal fun WarnSign(icon: String, modifier: Modifier = Modifier) {
    val art = remember(icon) { listOf(path("M50 6L95 85H5Z"), path("M50 21L82 79H18Z"), path(SIGNS[icon] ?: "M0 0")) }
    Canvas(modifier.size(62.dp, 58.dp)) {
        val k = size.width / 100f
        scale(k, k, androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(art[0], Color(0xFFC8102E))
            drawPath(art[0], SolidColor(Color.White), style = Stroke(4f, join = StrokeJoin.Round))
            drawPath(art[1], Color(0xFFFFD43B)); drawPath(art[2], Color(0xFF171200))
        }
    }
}

// Chấm nhịp thở
@Composable
internal fun Dot(color: Color = Amber, size: Dp = 12.dp, still: Boolean = false) {
    val a = if (still) 1f else {
        val v by rememberInfiniteTransition(label = "br").animateFloat(1f, .35f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "br")
        v
    }
    Box(Modifier.size(size).graphicsLayer { alpha = a }.clip(CircleShape).background(color))
}

// Dòng tiến trình: chờ, đang làm (vòng xanh nhịp thở), xong (dấu tích nảy ra)
@Composable
internal fun Tick(text: String, state: Int, high: Dp = 46.dp, size: Int = 19) {
    Row(Modifier.heightIn(min = high), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            when (state) {
                2 -> Box(Modifier.pop(ms = 350).size(26.dp).clip(CircleShape).background(Green), contentAlignment = Alignment.Center) {
                    Glyph("M5 12.5L10 17.5L19 7.5", 24f, 18.dp, stroke = 3.6f) }
                else -> {
                    val v by rememberInfiniteTransition(label = "tk").animateFloat(1f, if (state == 1) .35f else 1f, infiniteRepeatable(tween(500), RepeatMode.Reverse), label = "tk")
                    Canvas(Modifier.size(26.dp)) { drawCircle(if (state == 1) Blue else Off, this.size.minDimension / 2 - 1.5.dp.toPx(), alpha = v, style = Stroke(3.dp.toPx())) }
                }
            }
        }
        T(text, size, color = if (state == 0) Color(0xFF8F8F8B) else Color.White, line = 1.2f)
    }
}
