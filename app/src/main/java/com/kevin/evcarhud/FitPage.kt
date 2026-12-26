package com.kevin.evcarhud

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val HOR_MIN = .3f
internal const val HOR_MAX = .8f
internal const val HOOD_MIN = .02f
internal const val HOOD_MAX = .45f

// Dây đàn: vạch uốn theo tay khi kéo, thả ra (hoặc khớp đúng chỗ) thì rung rồi thẳng lại
private class Wire {
    var bend by mutableStateOf(0f); var speed = 0f; var was = Float.NaN; var x = Float.NaN
    fun step(y: Float, held: Boolean) {
        val v = if (was.isNaN()) 0f else (y - was).coerceIn(-16f, 16f)
        was = y
        speed = (speed + ((if (held) -v * 5f else 0f) - bend) * .18f) * .84f
        val b = (bend + speed).coerceIn(-70f, 70f)
        bend = if (kotlin.math.abs(b) < .05f && kotlin.math.abs(speed) < .05f) 0f else b
    }
}

// Căn hai vạch ngay trên hình camera. imgTop, imgH: chỗ hình đang nằm trên sân khấu (đơn vị 400).
@Composable
internal fun FitPage(r: Runner, imgTop: Float, imgH: Float, left: Dp, right: Dp, autoStart: Boolean, onReal: () -> Unit, onDone: () -> Unit) {
    val fit = r.fit
    val done = fit?.done == true
    var held by remember { mutableStateOf("") }
    val hor = remember { Wire() }
    val hood = remember { Wire() }
    var clock by remember { mutableStateOf(0f) }

    LaunchedEffect(Unit) { if (autoStart) r.startFit() }
    DisposableEffect(Unit) { onDispose { r.stopFit(undo = r.fit?.done != true) } }

    // Đang đo thì vạch dò lên xuống quanh chỗ cũ; đo xong nó chạy về đúng chỗ, rung một cái rồi đổi xanh
    val horOn = fit != null && fit.hor < 1f && fit.comma
    val hoodOn = fit != null && fit.hood < 1f
    val horY = (r.horizon + if (horOn) .05f * sin(clock * 2.1f) else 0f).coerceIn(HOR_MIN, HOR_MAX)
    val hoodV = (r.hoodCut + if (hoodOn) .05f * sin(clock * 1.7f + 1f) else 0f).coerceIn(HOOD_MIN, HOOD_MAX)
    val horA by animateFloatAsState(horY, tween(if (held.isEmpty()) 260 else 0), label = "hor")
    val hoodA by animateFloatAsState(hoodV, tween(if (held.isEmpty()) 260 else 0), label = "hood")
    val yHor = imgTop + imgH * (if (held == "hor") r.horizon else horA)
    val yHood = imgTop + imgH * (1f - if (held == "hood") r.hoodCut else hoodA)
    LaunchedEffect(fit?.hor == 1f) { if (fit?.hor == 1f) hor.speed = 26f }
    LaunchedEffect(fit?.hood == 1f) { if (fit?.hood == 1f) hood.speed = 26f }

    val ys by rememberUpdatedState(yHor to yHood)
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) withFrameNanos { t ->
            if (last == 0L) last = t
            if (t - last >= 30_000_000L) {
                clock += (t - last) / 1e9f
                last = t
                hor.step(ys.first, held == "hor"); hood.step(ys.second, held == "hood")
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(y = yHood.dp).fillMaxWidth().height((imgTop + imgH - yHood).coerceAtLeast(0f).dp).background(Color(0x66000000)))
        Wires(hor, yHor, if (held == "hor") Amber else if (fit?.hor == 1f) Lock else Sky)
        Wires(hood, yHood, if (held == "hood") Amber else if (fit?.hood == 1f) Lock else Color.White)
        Handle("Chân trời", (horA * 100).roundToInt(), yHor, right, Sky, held == "hor", fit?.hor == 1f, HOR_MIN..HOR_MAX, r.horizon,
            { held = if (it) "hor" else ""; if (it) r.stopFit(undo = false) else r.horizonByHand() },
            { dy, x -> hor.x = x; r.horizon = (r.horizon + dy / imgH).coerceIn(HOR_MIN, HOR_MAX) })
        Handle("Mép capo", (hoodA * 100).roundToInt(), yHood, right, Color.White, held == "hood", fit?.hood == 1f, HOOD_MIN..HOOD_MAX, r.hoodCut,
            { held = if (it) "hood" else ""; if (it) { r.stopFit(undo = false); r.hoodAuto = false } else r.savePrefs() },
            { dy, x -> hood.x = x; r.hoodCut = (r.hoodCut - dy / imgH).coerceIn(HOOD_MIN, HOOD_MAX) })
        if (fit != null) FitSteps(fit, left, r.horizon, r.hoodCut)
        Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xCC000000), Color(0x00000000)))).height(70.dp)
            .padding(start = 28.dp + left, end = 28.dp + right), verticalAlignment = Alignment.CenterVertically) {
            BackTitle(when { done && !fit!!.comma -> "Đã khớp mép capo"; done -> "Đã khớp cả hai vạch"; fit != null -> "Đang tự căn"; else -> "Kéo hai vạch cho khớp" }, onDone)
            Box(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (done) { Pill("Căn lại") { r.startFit() }; Pill("Xong", color = Blue, onClick = onDone) }
                else if (fit == null) Pill("Số mét sai?", onClick = onReal)
                if (!done) Pill(if (fit != null) "Dừng" else "Tự căn", color = Blue) { if (fit != null) r.stopFit(undo = true) else r.startFit() }
            }
        }
    }
}

@Composable
private fun Wires(w: Wire, y: Float, color: Color) {
    val c by animateColorAsState(color, tween(300), label = "wire")
    Canvas(Modifier.fillMaxSize()) {
        val u = 1.dp.toPx(); val yy = y * u
        val p = Path().apply { moveTo(0f, yy); quadraticBezierTo(if (w.x.isNaN()) size.width / 2 else w.x, yy + w.bend * 2 * u, size.width, yy) }
        drawPath(p, c, style = Stroke((if (color == Lock || color == Amber) 5f else 3f) * u))
    }
}

@Composable
private fun Handle(name: String, pct: Int, y: Float, right: Dp, color: Color, held: Boolean, lock: Boolean, range: ClosedFloatingPointRange<Float>, value: Float,
                   onHold: (Boolean) -> Unit, onDrag: (Float, Float) -> Unit) {
    val hold by rememberUpdatedState(onHold); val move by rememberUpdatedState(onDrag); val now by rememberUpdatedState(value)
    val s by animateFloatAsState(if (held) 1.18f else if (lock) 1.12f else 1f, tween(350, easing = Zo), label = "han")
    val c by animateColorAsState(if (held) Amber else if (lock) Lock else color, tween(200), label = "hanC")
    Box(Modifier.offset(y = (y - 32f).dp).fillMaxWidth().height(64.dp)
        .semantics {
            contentDescription = name
            progressBarRangeInfo = ProgressBarRangeInfo(now, range)
            setProgress { v -> hold(true); val d = if (name == "Mép capo") now - v else v - now; move(d * 400f, Float.NaN); hold(false); true }
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                val d = awaitFirstDown()
                hold(true)
                drag(d.id) { e ->
                    val dy = (e.position.y - e.previousPosition.y) / 1.dp.toPx()
                    // Tay cầm chạy theo vạch nên position tính theo tay cầm đã dời: cộng dồn từng bước là đủ
                    move(dy, e.position.x); e.consume()
                }
                hold(false)
            }
        }, contentAlignment = Alignment.CenterEnd) {
        Box(Modifier.padding(end = 24.dp + right).graphicsLayer { scaleX = s; scaleY = s }.clip(RoundedCornerShape(22.dp)).background(c)
            .padding(horizontal = 18.dp, vertical = 9.dp)) { T("$name $pct%", 17, weight = 700, color = Ink, maxLines = 1, tnum = true) }
    }
}

// Ba bước tự căn. Trên xe hai phép đo chạy cùng lúc nên bước nào xong trước thì tích trước.
@Composable
private fun FitSteps(f: FitView, left: Dp, horizon: Float, hood: Float) {
    fun pct(v: Float) = "${(v * 100).roundToInt()}%"
    Column(Modifier.offset(28.dp + left, 74.dp).pop(ms = 360, ease = Slip).width(372.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xF50D0D0D))
        .padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 12.dp)) {
        if (f.comma) {
            Tick(if (f.lanes) "Thấy đủ hai vạch làn" else "Tìm hai vạch làn", if (f.lanes) 2 else 1, 40.dp, 18)
            Tick(if (f.hor >= 1f) "Chân trời ${pct(horizon)}" else "Tìm chỗ hai vạch gặp nhau" + if (f.hor > 0f) " ${pct(f.hor)}" else "", if (f.hor >= 1f) 2 else if (f.lanes) 1 else 0, 40.dp, 18)
        }
        Tick(if (f.hood >= 1f) "Mép capo ${pct(hood)}" else "Tìm mép capo" + if (f.hood > 0f) " ${pct(f.hood)}" else "", if (f.hood >= 1f) 2 else 1, 40.dp, 18)
        T(when {
            f.done -> "Thấy lệch thì kéo lại bằng tay."
            !f.comma -> "comma.ai đang tắt nên chân trời phải kéo tay. Chạy trên 15 km/h để tìm mép capo."
            f.kmh < 20 -> "Đang chờ xe chạy thẳng trên 20 km/h."
            else -> "Đang đo, cứ giữ thẳng làn khoảng 20 giây."
        }, 15, Modifier.padding(top = 4.dp), color = Sub, line = 1.35f)
    }
}
