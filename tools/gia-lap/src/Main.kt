import android.graphics.Canvas
import android.os.SystemClock
import com.kevin.evcarhud.*
import java.util.SplittableRandom
import kotlin.math.*

// Giả lập tình huống giao thông rồi cho chạy qua đúng HudRenderer.draw + DetTracker của LANE.
// Sự thật (vị trí, tốc độ thật) tách khỏi thứ AI "nhìn thấy" (hộp YOLOX, xe dẫn đầu comma.ai có trễ, rung, bỏ sót).
class R(seed: Long) {
    private val r = SplittableRandom(seed * 7919 + 13)
    fun u(a: Double, b: Double) = a + (b - a) * r.nextDouble()
    fun p(q: Double) = r.nextDouble() < q
    fun g(): Double { val a = 1 - r.nextDouble(); return sqrt(-2 * ln(a)) * cos(2 * PI * r.nextDouble()) }
    fun <T> of(vararg x: T): T = x[r.nextInt(x.size)]
}
enum class K(val cls: Int, val w: Double, val l: Double, val h: Double, val comma: Double) {
    CAR(2, 1.8, 4.4, 1.5, 1.0), TRUCK(7, 2.4, 7.5, 3.0, 1.0), BUS(5, 2.5, 11.0, 3.2, 1.0),
    MOTO(3, .75, 1.9, 1.6, .75), MAN(0, .5, .4, 1.7, .35), BIKE(1, .6, 1.7, 1.6, .5)
}
// s: từ camera tới mặt gần nhất; d: lệch ngang so với đường đi của xe mình (phải dương); v: dọc đường (âm = ngược chiều)
class Ag(val k: K, var s: Double, var d: Double, var v: Double, var vd: Double = 0.0, val across: Boolean = false) {
    val w = if (across) k.l else k.w; val l = if (across) k.w else k.l
    var acc: (Double) -> Double = { 0.0 }          // gia tốc theo thời gian
    var lat: ((Double, Ag) -> Double)? = null      // vận tốc ngang theo thời gian
    var follow = false                              // tự giữ khoảng cách với xe phía trước nó
    var a = 0.0
    var z = 0.0; var vis = -1.0
}
const val BUMP = 1.8     // camera tới mũi xe (m)
const val EGO_W = 1.8
class World(val fam: String, val ag: List<Ag>, var v: Double, val policy: Int, val kap: Double = 0.0, val mode: Int = 0) {
    var headway = 1.5; var a = 0.0; var phantom = false; var dur = 12.0; var red = false; var lightS = -1.0; var lightD = 0.0; var shift: ((Double) -> Double)? = null
}
fun pick(r: R) = when { r.p(.42) -> K.CAR; r.p(.62) -> K.MOTO; r.p(.5) -> K.TRUCK; else -> K.BUS }
val FAMS = arrayOf("theo xe đều", "xe trước phanh nhẹ", "xe trước phanh gấp", "xe đứng yên phía trước", "ô tô cắt đầu", "xe máy tạt đầu", "đàn xe máy chạy sát", "kẹt xe nhích từng chút", "xe ngược chiều làn bên", "xe đi ngược chiều vào làn mình", "người băng qua đường", "xe cắt ngang giao lộ", "xe đỗ ven đường", "đường cong có xe làn bên", "mình chuyển làn vượt", "đường trống, AI đoán bừa", "đèn đỏ phía trước")
fun world(f: Int, r: R): World {
    val lane = r.u(3.0, 3.7)
    val mode = if (r.p(.12)) 2 else if (r.p(.2)) 1 else 0
    val inattentive = r.p(.5)
    fun extra(): List<Ag> {        // xe xung quanh cho đông
        val n = r.of(0, 0, 1, 2, 4); return List(n) { val k = pick(r); val side = if (r.p(.5)) 1 else -1; Ag(k, r.u(4.0, 60.0), side * r.u(lane * .85, lane * 1.2), r.u(3.0, 16.0)) }
    }
    return when (f) {
        0 -> { val v = r.u(4.0, 30.0); val h = r.u(1.1, 3.0); val k = pick(r); val am = r.u(0.0, .5); val w0 = r.u(.3, 1.0)
            World(FAMS[f], listOf(Ag(k, BUMP + v * h + 2, r.g() * .2, v).also { it.acc = { t -> am * sin(w0 * t) } }) + extra(), v, 1, 0.0, mode).also { it.headway = h } }
        1, 2 -> { val v = r.u(6.0, 30.0); val h = r.u(1.0, 2.6); val b = if (f == 1) r.u(1.0, 3.0) else r.u(4.0, 8.5); val t0 = r.u(2.0, 4.5); val dv = if (r.p(.5)) v else r.u(.3, 1.0) * v
            World(FAMS[f], listOf(Ag(pick(r), BUMP + v * h + 2, r.g() * .2, v).also { a -> var left = dv; a.acc = { t -> if (t >= t0 && left > 0) { left -= b / 60; -b } else 0.0 }; }) + extra(), v, if (inattentive) 0 else 1, 0.0, mode).also { it.headway = h } }
        3 -> { val v = r.u(4.0, 28.0); World(FAMS[f], listOf(Ag(pick(r), BUMP + v * r.u(4.5, 9.0), r.g() * .3, if (r.p(.6)) 0.0 else r.u(0.0, .5) * v)) + extra(), v, if (inattentive) 0 else 1, 0.0, mode) }
        4, 5 -> { val v = r.u(4.0, if (f == 4) 28.0 else 16.0); val k = if (f == 5) K.MOTO else r.of(K.CAR, K.CAR, K.TRUCK, K.BUS); val side = if (r.p(.5)) 1 else -1
            val t0 = r.u(1.5, 4.0); val vl = r.u(.5, if (f == 5) 2.8 else 1.8); val va = v * r.u(.35, 1.25); val end = side * r.u(-.3, .6); val d0 = side * (if (f == 5) r.u(1.7, 3.2) else r.u(lane * .9, lane * 1.15))
            val gapAt = r.u(4.0, 26.0); val s0 = max(BUMP + .5, gapAt + (v - va) * t0)
            World(FAMS[f], listOf(Ag(k, s0, d0, va).also { a -> a.lat = { t, x -> if (t < t0 || (x.d - end) * side <= 0) 0.0 else -side * vl } }) + extra(), v, if (inattentive) 0 else 1, 0.0, mode) }
        6 -> { val v = r.u(3.0, 13.0); val n = r.of(3, 5, 8, 12)
            World(FAMS[f], List(n) { val side = if (r.p(.5)) 1 else -1; val base = side * r.u(1.75, 3.6); val am = r.u(0.0, .35); val om = r.u(.5, 1.6); val ph = r.u(0.0, 6.0)
                Ag(K.MOTO, r.u(3.0, 35.0), base, v * r.u(.85, 1.25)).also { a -> a.lat = { t, _ -> am * cos(om * t + ph) * om * (if (abs(base) < 1.9) .3 else 1.0) } } } +
                (if (r.p(.6)) listOf(Ag(pick(r), BUMP + 2 + v * r.u(1.2, 2.5), 0.0, v)) else emptyList()), v, 1, 0.0, mode) }
        7 -> { val v = r.u(0.0, 4.0); val am = r.u(.3, 1.2); val om = r.u(.4, 1.1); val ph = r.u(0.0, 6.0); var va = v
            World(FAMS[f], listOf(Ag(pick(r), BUMP + r.u(1.2, 4.0), r.g() * .2, v).also { it.acc = { t -> am * cos(om * t + ph) } }) +
                List(r.of(0, 2, 4)) { Ag(K.MOTO, r.u(2.5, 15.0), (if (r.p(.5)) 1 else -1) * r.u(1.5, 2.6), r.u(0.0, 4.0)) }, v, 2, 0.0, 0) }
        8 -> { val v = r.u(5.0, 22.0); World(FAMS[f], List(r.of(2, 4, 6)) { Ag(pick(r), r.u(15.0, 220.0), -r.u(lane * .85, lane * 1.3), -r.u(4.0, 20.0)) } + (if (r.p(.4)) listOf(Ag(pick(r), BUMP + 2 + v * r.u(1.3, 2.8), 0.0, v)) else emptyList()), v, 1, if (r.p(.4)) r.u(-.004, .004) else 0.0, mode) }
        9 -> { val v = r.u(5.0, 18.0); val va = -r.u(3.0, 12.0); World(FAMS[f], listOf(Ag(r.of(K.MOTO, K.MOTO, K.CAR), (v - va) * r.u(4.0, 7.5), r.g() * .4, va)) + extra(), v, if (inattentive) 0 else 1, 0.0, mode) }
        10 -> { val v = r.u(4.0, 17.0); val side = if (r.p(.5)) 1 else -1; val vl = r.u(.7, 2.2); val tHit = r.u(3.0, 8.0); val d0 = side * r.u(2.0, 7.0); val miss = r.u(-3.5, 3.5)
            World(FAMS[f], listOf(Ag(K.MAN, BUMP + v * tHit, d0, 0.0).also { a -> val t0 = tHit - (abs(d0) + miss) / vl; a.lat = { t, _ -> if (t < t0) 0.0 else -side * vl } }) + extra(), v, if (inattentive) 0 else 1, 0.0, mode) }
        11 -> { val v = r.u(4.0, 16.0); val side = if (r.p(.5)) 1 else -1; val vl = r.u(3.0, 11.0); val tHit = r.u(3.5, 8.0); val miss = r.u(-9.0, 9.0)
            World(FAMS[f], listOf(Ag(r.of(K.MOTO, K.MOTO, K.CAR), BUMP + v * tHit, side * (vl * tHit + miss), 0.0, -side * vl, true)) + extra(), v, if (inattentive) 0 else 1, 0.0, mode) }
        12 -> { val v = r.u(4.0, 20.0); World(FAMS[f], List(r.of(3, 6, 9)) { Ag(r.of(K.CAR, K.CAR, K.TRUCK, K.MOTO), r.u(8.0, 160.0), r.u(2.1, 3.4), 0.0) }, v, 1, 0.0, mode) }
        13 -> { val v = r.u(6.0, 25.0); val kp = (if (r.p(.5)) 1 else -1) * min(r.u(.002, .02), 3.0 / (v * v)); World(FAMS[f], List(r.of(1, 3, 5)) { val sd = if (r.p(.5)) 1 else -1; Ag(pick(r), r.u(6.0, 70.0), sd * r.u(lane * .9, lane * 1.1), v * r.u(.6, 1.1)) } + (if (r.p(.4)) listOf(Ag(pick(r), BUMP + 2 + v * r.u(1.3, 2.8), 0.0, v)) else emptyList()), v, 1, kp, mode) }
        14 -> { val v = r.u(6.0, 25.0); val side = if (r.p(.5)) 1 else -1; val t0 = r.u(1.0, 3.0); val tl = r.u(2.5, 4.5); val va = v * r.u(.5, .85)
            // chuyển làn kịp trước khi áp sát; vượt xe chậm
            World(FAMS[f], listOf(Ag(pick(r), BUMP + (v - va) * (t0 + tl) + r.u(4.0, 15.0), 0.0, va)), v, 0, 0.0, mode).also { w -> w.shift = { t -> if (t < t0 || t > t0 + tl) 0.0 else side * lane / tl * (1 - cos(2 * PI * (t - t0) / tl)) } } }
        16 -> { val v = r.u(8.0, 19.0); val lead = r.p(.3)
            World(FAMS[f], (if (lead) listOf(Ag(pick(r), r.u(4.0, 9.0) + v * 5, -lane, v)) else emptyList()), v, if (r.p(.5)) 0 else 3, 0.0, 0).also { it.lightS = v * r.u(5.0, 8.0) + 20; it.red = r.p(.7); it.lightD = r.of(-3.5, 0.0, 3.5, 4.5); it.dur = 14.0 } }
        else -> { val v = r.u(0.0, 25.0); World(FAMS[f], if (r.p(.3)) extra() else emptyList(), v, 1, 0.0, mode).also { it.phantom = r.p(.5) } }
    }
}
// Nhận diện: độ nhạy lấy theo số đo trên ảnh đường thật (tệp perc.txt ghi đè)
object P { var missA = 3.0; var missB = 18.0; var boxJ = .035; var botJ = .02; var leadJ = .05; var floorMiss = .03; var fp = .002 }

fun predict(w: World, a: Ag): Double {      // đụng sau bao lâu nếu mọi thứ giữ nguyên (gia tốc hiện tại, tối đa 5 s)
    var t = 0.0; val halfW = (a.w + EGO_W) / 2 - .05
    val la = a.lat?.let { a.vd } ?: a.vd
    while (t <= 5.0) {
        val ta = if (a.a < 0 && a.v > 0) min(t, a.v / -a.a) else t
        val te = if (w.a < 0 && w.v > 0) min(t, w.v / -w.a) else t
        val gap = a.s - BUMP + a.v * t + .5 * a.a * ta * ta + (if (ta < t) a.a * ta * (t - ta) else 0.0) - (w.v * te + .5 * w.a * te * te)
        if (gap <= 0 && gap > -(a.l + BUMP + 2.5) && abs(a.d + la * t) < halfW) return t
        t += .1
    }
    return 99.0
}
class Out { var redSay = -1.0; var dbg = ""; var hit = false; var tc = 0.0; var need = 0.0; var fair = true; var red = -1.0; var lead = 0.0; var falseRed = 0; var falseYel = 0; var redOk = 0; var why = ""; var yel = -1.0; var secs = 0.0 }
val canvas = Canvas(); var wv = 0.0; var wd = 0.0
class Cfg(r: R) {
    val fps = r.of(10, 15, 20, 25, 30, 30, 30, 60); val yolo = r.of(4.0, 5.0, 7.0, 7.0, 10.0); val comma = r.of(10.0, 20.0)
    val latCam = r.of(.06, .1, .3, .5) ; val latAi = r.u(.05, .16); val f = r.u(800.0, 1150.0).toFloat(); val hTrue = r.u(1.15, 1.5); val hErr = r.g() * .06
    val pitch = r.g() * .0045; val vErr = 1 + r.g() * .025; val dark = r.p(.3); val commaOn = !r.p(.15); val hood = if (r.p(.5)) r.u(.02, .15) else 0.0
}
class Snap(val dets: List<Detection>?, val out: FloatArray?, val at: Double)
fun run(seed: Long, f: Int, trace: ((Double, World, List<Detection>, Int, Boolean, Boolean, Out) -> Unit)? = null, cfgIn: ((R) -> Cfg)? = null): Pair<Out, Cfg> {
    val r = R(seed); val w = world(f, r); val c = cfgIn?.invoke(r) ?: Cfg(r); val o = Out()
    HudRenderer.resetRisk(); HudRenderer.consumeLeadMoved(); HudRenderer.camH = (c.hTrue * (1 + c.hErr)).toFloat()
    val W = 1280f; val H = 720f; val cx = 640f; val cyT = 360f; val cam = Cam(c.f, cx, cyT + (c.f * c.pitch).toFloat(), 1f)
    val tr = DetTracker(); var dets: List<Detection> = emptyList(); var out = HudRenderer.straightOut(); val q = ArrayDeque<Snap>()
    val dt = 1.0 / 60; val every = 60 / c.fps; var step = 0; var t = 0.0; var nextY = r.u(0.0, .15); var nextC = r.u(0.0, .05)
    var leadX = -1.0; var leadP = 0.0; var leadV = 0.0; var leadBias = r.g() * .03; var leadAr = 0.0; var leadA = 0.0; var vSeen = w.v; var vN = 0.0; var who: Ag? = null; var phX = r.u(10.0, 120.0); var bob = 0.0
    var run = 0; var since = 0L; var alertUntil = 0L; var cautUntil = 0L; var onset = -1.0; var vis = -1.0
    val hoodY = H * (1 - c.hood).toFloat()
    fun yaw() = (w.kap * w.v).toFloat()
    while (t < w.dur) {
        // --- thế giới thật ---
        for (a in w.ag) {
            a.a = a.acc(t); if (a.v <= 0 && a.a < 0 && !(a.v < 0)) a.a = 0.0
            val was = a.v; a.v += a.a * dt; if (was > 0 && a.v < 0) a.v = 0.0
            a.lat?.let { a.vd = it(t, a) }
            var vd = a.vd; w.shift?.let { vd -= it(t) }
            a.d += vd * dt; a.s += (a.v - w.v) * dt
        }
        val inPath = w.ag.filter { it.s > 0 && abs(it.d) < (it.w + EGO_W) / 2 + .1 }.minByOrNull { it.s }
        if (w.lightS > 0) { w.lightS -= w.v * dt; if (w.red && w.lightS - 8 <= 0 && w.v > 3) { o.hit = true; o.tc = t; o.need = .8 + w.v / 9.0; o.why = "LIGHT"; o.fair = true; break }
            if (w.policy == 3 && w.red) { val g = w.lightS - 11; val b = w.v * w.v / (2 * max(.5, g)); if (b > 1.1) w.a += (-min(b, 6.0) - w.a) * dt / .25; w.v = max(0.0, w.v + w.a * dt) } }
        if (w.policy == 1 || w.policy == 2) {
            var acc = if (w.policy == 2) .8 else 0.0
            if (inPath != null) { val g = max(.3, inPath.s - BUMP); val dv = w.v - max(inPath.v, 0.0); val th = if (w.policy == 2) .8 else w.headway * .85
                val ss = (if (w.policy == 2) 1.2 else 2.0) + max(0.0, w.v * th + w.v * dv / (2 * sqrt(1.2 * 2.5))); acc = min(acc, 1.2 * (1 - (ss / g).pow(2))) }
            w.a = (w.a + (acc.coerceIn(-7.5, 1.2) - w.a) * dt / .25); if (w.v <= 0 && w.a < 0) w.a = 0.0; w.v = max(0.0, w.v + w.a * dt); if (w.policy == 2) w.v = min(w.v, 4.5)
        }
        // đụng?
        for (a in w.ag) if (a.s - BUMP <= 0 && a.s - BUMP > -.6 - a.l && abs(a.d) < (a.w + EGO_W) / 2 - .1 && w.v + abs(a.v) > .3) {
            if (a.s - BUMP < -1.0 && abs(a.vd) > .2 && w.fam !in FAMS.slice(9..11)) continue   // va hông: không phải cảnh báo phía trước
            o.hit = true; o.tc = t; vis = a.vis; val vr = max(.5, w.v - a.v); o.need = .8 + vr / (2 * 7.0); o.why = "${a.k}"
        }
        if (o.hit) break
        if (step % 6 == 0) { val tp = w.ag.minOfOrNull { predict(w, it) } ?: 99.0; if (tp < 4.0) { if (onset < 0) onset = t } else onset = -1.0 }
        // --- AI nhìn ---
        if (t >= nextY) { nextY += 1 / c.yolo
            bob = .7 * bob + .0011 * r.g()
            val ds = ArrayList<Detection>(); val cover = ArrayList<FloatArray>()
            for (a in w.ag.sortedBy { it.s }) {
                if (a.s < 1.2 || a.s > 150) continue
                fun px(x: Double, y: Double) = cx + (c.f * (y + w.kap * x * x / 2) / x).toFloat()
                val xs = floatArrayOf(px(a.s, a.d - a.w / 2), px(a.s, a.d + a.w / 2), px(a.s + a.l, a.d - a.w / 2), px(a.s + a.l, a.d + a.w / 2))
                val x1 = max(xs.min(), W * .1f); val x2 = min(xs.max(), W * .9f); val full = xs.max() - xs.min()
                val yb = cyT + (c.f * (c.hTrue / a.s + bob - w.a * .0012)).toFloat(); val h = (c.f * a.k.h / a.s).toFloat()
                if (x2 - x1 < .4f * full || x2 - x1 < 3) { a.vis = -1.0; continue }; if (a.vis < 0) a.vis = t
                val cov = cover.sumOf { max(0f, min(x2, it[1]) - max(x1, it[0])).toDouble() } / (x2 - x1); cover.add(floatArrayOf(x1, x2)); if (cov > .6) continue
                a.z = .6 * a.z + .8 * r.g()
                val hp = h * .625 * (if (c.dark) .75 else 1.0); val pMiss = P.floorMiss + (1 - P.floorMiss) / (1 + exp((hp - P.missB) / P.missA)) + cov * .3
                val u = .5 * (1 + (if (a.z > 0) 1 else -1) * sqrt(1 - exp(-2 * a.z * a.z / PI)))
                if (u < pMiss) continue
                val j = P.boxJ * (x2 - x1); val jb = P.botJ * h
                val y2 = min(yb + (jb * r.g()).toFloat(), hoodY)
                val y1 = max(0f, yb - h * (1 + .03f * r.g().toFloat()))
                if (y2 - y1 < 3) continue
                val cls = if (a.k == K.TRUCK && r.p(.15)) 2 else if (a.k == K.BUS && r.p(.15)) 7 else a.k.cls
                ds.add(det(cls, (.45 + .45 * r.u(0.0, 1.0)).toFloat(), x1 + (j * r.g()).toFloat(), y1, x2 + (j * r.g()).toFloat(), y2, x1 <= W * .1f + 1 || x2 >= W * .9f - 1))
            }
            if (w.lightS > 6) { val h = (c.f * .9 / w.lightS).toFloat(); val x = cx + (c.f * w.lightD / w.lightS).toFloat(); val yb = cyT - (c.f * (4.2 - c.hTrue) / w.lightS).toFloat()
                val pm = .15 + .85 / (1 + exp((h * .625 - 11) / 2)); if (yb - h > 0 && x > W * .1 && x < W * .9 && !r.p(pm)) ds.add(lamp(.6f, x - h * .2f, yb - h, x + h * .2f, yb, if (r.p(.15)) 0 else if (r.p(.03)) 1 + (r.u(0.0, 3.0)).toInt() else if (w.red) 1 else 3)) }
            if (r.p(P.fp)) { val x = r.u(200.0, 1080.0).toFloat(); val y = r.u(380.0, 600.0).toFloat(); val s = r.u(20.0, 120.0).toFloat(); ds.add(Detection(2, .45f, x, y - s, x + s, y)) }
            q.add(Snap(ds, null, t + c.latAi + .02))
        }
        if (c.commaOn && t >= nextC) { nextC += 1 / c.comma; val h = 1 / c.comma
            val oo = HudRenderer.straightOut(); val cH = HudRenderer.camH
            val lateral = w.shift?.let { s -> (0..32).map { p -> val X = 192.0 * p * p / 1024; var y = 0.0; val vv = max(w.v, 3.0); var tt = 0.0; val T = min(X / vv, 5.0); while (tt < T) { y += s(t + tt) * .1; tt += .1 }; y } }
            for (p in 0 until 33) { val X = 192.0 * p * p / 1024; oo[917 + p * 15 + 1] = (w.kap * X * X / 2 + (lateral?.get(p) ?: 0.0) + .04 * r.g() * min(1.0, X / 40)).toFloat()
                for (l in 0..3) { oo[l * 66 + p * 2] += (w.kap * X * X / 2).toFloat(); oo[l * 66 + p * 2 + 1] = cH } }
            for (l in 0..3) oo[528 + l * 2 + 1] = 2f
            oo[892] = yaw(); oo[887] = w.v.toFloat()
            val cand = w.ag.filter { it.s in 1.5..110.0 && abs(it.d) < (it.w + EGO_W) / 2 - .1 && it.v > -1 }.minByOrNull { it.s }
            if (cand !== who) { who = cand; leadP = min(leadP, .3); if (cand != null && leadX < 0) { leadX = cand.s; leadV = cand.v } ; if (cand != null && r.p(1 - cand.k.comma)) leadP = -9.0 }
            if (cand != null) { leadP = min(1.0, leadP + h / .35); leadX += (cand.s - leadX) * min(1.0, h / .2); leadV += (cand.v - leadV) * min(1.0, h / .35); leadA += (cand.a - leadA) * min(1.0, h / .5) } else { leadP = max(0.0, min(1.0, leadP) - h / .3) }
            leadAr = .9 * leadAr + sqrt(1 - .81) * P.leadJ * r.g()
            if (leadP > .5) { oo[2051] = 2f; oo[1907] = (leadX * (1 + leadBias + leadAr)).toFloat(); oo[1908] = ((cand?.d ?: 0.0) + w.kap * leadX * leadX / 2).toFloat(); oo[1909] = (leadV + .4 * r.g()).toFloat(); oo[1910] = (leadA + .6 * r.g()).toFloat(); oo[1907 + 72] = 0f }
            else if (w.phantom) { phX = (phX + 14 * r.g()).coerceIn(5.0, 140.0); if (r.p(.5)) { oo[2051] = 1f; oo[1907] = phX.toFloat(); oo[1909] = r.u(0.0, 20.0).toFloat() } }
            q.add(Snap(null, oo, t + c.latAi))
        }
        // --- LANE xử lý ---
        if (step % every == 0) {
            val it = q.iterator(); while (it.hasNext()) { val s = it.next(); if (s.at <= t) { s.dets?.let { d -> dets = tr.update(d, ((s.at) * 1e6).toLong()) }; s.out?.let { x -> out = x }; it.remove() } }
            val nowMs = 1_000_000L + (t * 1000).toLong(); SystemClock.ms = nowMs
            vSeen += (w.v - vSeen) * min(1.0, every * dt / .3); vN = .9 * vN + .06 * r.g()
            val risk = lane(canvas, out, cam, dets, (t * 1e6).toLong() + 1000, (max(0.0, vSeen * c.vErr + vN) * 3.6).toFloat(), c.hood.toFloat(), w.mode, (c.latCam + c.latAi).toFloat())
            if (risk >= 2) { if (run++ == 0) since = nowMs } else run = 0
            val danger = run >= 3 || (run == 2 && nowMs - since >= 100L)
            val real = t + c.latCam
            val startR = danger && nowMs >= alertUntil; val startY = risk == 1 && nowMs >= cautUntil && nowMs >= alertUntil
            if (risk == 1 && HudRenderer.riskKind == "red") { if (o.redSay < 0) o.redSay = real; if (!w.red || w.lightS < 0) o.falseYel++ }
            if ((startR || startY) && HudRenderer.riskKind != "red") {
                val tp = w.ag.minOfOrNull { predict(w, it) } ?: 99.0
                val near = w.ag.filter { it.s > 0 && abs(it.d) < (it.w + EGO_W) / 2 + .15 }.minOfOrNull { it.s - BUMP } ?: 99.0
                val lateral = w.ag.any { it.s in 0.0..max(18.0, w.v * 3.2) && abs(it.vd) > .4 && (it.d * it.vd < 0 && abs(it.d) - it.w / 2 < .9 + 1.6 * abs(it.vd) || abs(it.d) < (it.w + EGO_W) / 2 + .3) }
                val legal = w.mode != 0 && near < HudRenderer.highwayGap((w.v * 3.6).toFloat(), w.mode == 2) * 1.15
                val hw = near / max(w.v, .1)
                if (startR && tp > 4.5 && hw > (if (w.mode == 2) 1.05 else .72) && !lateral && !(legal && near < HudRenderer.highwayGap((w.v * 3.6).toFloat(), w.mode == 2) * .6) && !(near < 1.5)) { o.falseRed++; if (o.why == "") { o.why = HudRenderer.riskKind; o.dbg = "t%.1f cls%d d%.1f c%.1f ttc%.1f | that: ttc%.1f ve%.1f a%.1f ".format(t, HudRenderer.riskCls, HudRenderer.riskDist, HudRenderer.riskClosing, HudRenderer.riskTtc, tp, w.v, w.a) + w.ag.filter { it.s in 0.0..45.0 }.sortedBy { it.s }.take(3).joinToString { "${it.k} s%.1f d%.1f v%.1f vd%.1f".format(it.s, it.d, it.v, it.vd) } } }
                else if (startR) o.redOk++
                if (startY && tp > 6 && hw > (if (w.mode == 2) 1.75 else 1.2) && !lateral && !legal && near > 1.5) o.falseYel++
            }
            if (danger) { if (o.red < 0 || nowMs > alertUntil + 1500) o.red = real; alertUntil = nowMs + 600 }
            if (risk == 1) { if (o.yel < 0) o.yel = real; cautUntil = nowMs + 300 }
            trace?.invoke(t, w, dets, risk, nowMs < alertUntil, nowMs < cautUntil, o)
        }
        t += dt; step++
    }
    o.secs = t; wv = w.v; wd = w.lightD
    if (o.hit && o.why == "LIGHT") { if (o.redSay >= 0) o.lead = o.tc - o.redSay else o.lead = -1.0 }
    else if (o.hit) { o.lead = if (o.red < 0 || o.red > o.tc) -1.0 else o.tc - o.red; o.fair = onset >= 0 && o.tc - onset >= o.need + .45 && vis >= 0 && o.tc - vis >= o.need + .7 && o.tc > 1.8 }
    return o to c
}
class S { var n = 0; var hit = 0; var fair = 0; var ok = 0; var late = 0; var miss = 0; var fr = 0; var fy = 0; var safe = 0; var lead = 0.0; var secs = 0.0
    fun add(o: Out) { n++; secs += o.secs; if (o.hit) { hit++; if (o.fair) { fair++; if (o.lead >= o.need) ok++ else if (o.lead >= .4) late++ else miss++; lead += max(0.0, o.lead) } } else { safe++ }; if (o.falseRed > 0) fr++; if (o.falseYel > 0) fy++ }
    fun row(k: String) = "$k\t$n\t$hit\t$fair\t$ok\t$late\t$miss\t$fr\t$fy\t$safe\t${"%.1f".format(lead)}\t${"%.0f".format(secs)}" }
fun main(args: Array<String>) {
    HudRenderer.reflect = true      // bỏ phần vẽ mặt đường cho nhanh, luật cảnh báo không đổi
    val from = args[0].toLong(); val n = args[1].toLong()
    java.io.File("perc.txt").takeIf { it.exists() }?.readLines()?.forEach { l -> val (a, b) = l.split("="); val v = b.trim().toDouble(); when (a.trim()) { "missA" -> P.missA = v; "missB" -> P.missB = v; "boxJ" -> P.boxJ = v; "botJ" -> P.botJ = v; "leadJ" -> P.leadJ = v; "floorMiss" -> P.floorMiss = v; "fp" -> P.fp = v } }
    val m = LinkedHashMap<String, S>(); fun s(k: String) = m.getOrPut(k) { S() }
    val bad = if (args.size > 2) java.io.PrintWriter(args[2]) else null
    for (i in from until from + n) {
        val f = (i % FAMS.size).toInt(); val (o, c) = run(i, f)
        s("TẤT CẢ").add(o); s("nhóm:${FAMS[f]}").add(o); s("fps:${c.fps}").add(o); s("yolo:${c.yolo.toInt()}").add(o); s("comma:${if (c.commaOn) c.comma.toInt() else 0}").add(o); s("trễ cam:${c.latCam}").add(o); s("tối:${c.dark}").add(o)
        if (o.hit) s("loại:${o.why}").add(o) else if (o.falseRed > 0) s("nhầm:${o.why}").add(o)
        if (bad != null && (o.hit && o.fair && o.lead < o.need || o.falseRed > 0)) bad.println("$i\t${FAMS[f]}\t${if (o.hit) "%.2f/%.2f v%.0f d%.1f".format(o.lead, o.need, wv, wd) else "nhầm ${o.why}"}\tfps${c.fps} y${c.yolo.toInt()} c${if (c.commaOn) c.comma.toInt() else 0} cam${c.latCam}\t${o.dbg}")
    }
    bad?.close()
    println("nhóm\tn\tđụng\tkịp được\tkịp\ttrễ\tkhông báo\tnhầm đỏ\tnhầm vàng\tan toàn\tlead\tgiây"); m.toSortedMap().forEach { (k, v) -> println(v.row(k)) }
}
