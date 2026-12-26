import com.kevin.evcarhud.*
import java.io.File
import java.nio.*
object Replay { @JvmStatic fun main(a: Array<String>) {      // Replay <npy bin> <det> : chạy hình đường thật qua LANE
    HudRenderer.reflect = true; HudRenderer.camH = 1.22f
    val raw = File(a[0]).readBytes(); val h = 10 + ByteBuffer.wrap(raw, 8, 2).order(ByteOrder.LITTLE_ENDIAN).short
    val fb = ByteBuffer.wrap(raw, h, raw.size - h).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); val n = fb.remaining() / 2066
    val L = File(a[1]).readLines(); val (cx, cy) = L[0].split(" ").map { it.toFloat() }; val by = L.drop(1).map { it.split(" ") }.groupBy { it[0].toInt() }
    val cam = Cam(910f, cx, cy, 1f); val tr = DetTracker(); var dets: List<Detection> = emptyList(); var run = 0; var until = 0; val cnt = IntArray(3); var v = 0f; val lm = StringBuilder(); var last = ""
    HudRenderer.resetRisk()
    for (i in 0 until n) { val o = FloatArray(2066); fb.get(o); android.os.SystemClock.ms = 1_000_000L + i * 50
        v = if (i == 0) o[887] else v * .9f + o[887] * .1f
        if (i % 3 == 0) dets = tr.update((by[i] ?: emptyList()).map { vd(it) }, i * 50_000L)
        val k = HudRenderer.draw(canvas, o, cam, 1164, dets, i * 50_000L, warnSpeedKmh = v * 3.6f, srcH = 874, hoodFrac = .2f, labels = false)
        cnt[k]++; if (k >= 2) run++ else run = 0; val s = HudRenderer.seenSign()
        val say = (if (k > 0) "$k ${HudRenderer.riskKind} cls${HudRenderer.riskCls}" else "") + (if (s >= 0) " den$s" else "")
        if (say != last) { last = say; if (say != "") lm.append("  %.1fs v%.0f lead%.0f d%.0f %s\n".format(i / 20f, v * 3.6, HudRenderer.leadM, HudRenderer.riskDist, say)) }
        if (run >= 3 && i > until) { lm.append("  *** ĐỎ %.1fs %s d%.1f c%.1f v%.0f\n".format(i / 20f, HudRenderer.riskKind, HudRenderer.riskDist, HudRenderer.riskClosing, v * 3.6)) }; if (run >= 3) until = i + 12 }
    println("${a[0]} khung $n êm ${cnt[0]} vàng ${cnt[1]} đỏ ${cnt[2]}"); if (a.size > 2) print(lm)
} }
