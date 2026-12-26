package com.kevin.evcarhud

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.LinearGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// f, cx, cy tính theo pixel ảnh nguồn; scale = kích thước hiển thị / kích thước nguồn
// (cx, cy) là chỗ hướng "thẳng tới trước, ngang mặt đường" hiện trên ảnh, tức chân trời.
// fish: ống kính mắt cá như cam 70mai (bán kính ảnh = f x góc, giống app 0.1.237), tâm ống kính ở giữa khung w x h.
// Khi đó cam ngước lên bao nhiêu phải xoay hướng nhìn đúng bấy nhiêu độ, không dời hình như ống kính thường được.
class Cam(val f: Float, val cx: Float, val cy: Float, val scale: Float, private val fish: Boolean = false, w: Int = 0, h: Int = 0) {
    private val mx = w / 2f; private val my = h / 2f
    private val cp = kotlin.math.cos((cy - my) / f); private val sp = kotlin.math.sin((cy - my) / f)
    private val cq = kotlin.math.cos((cx - mx) / f); private val sq = kotlin.math.sin((cx - mx) / f)

    // Điểm trên đường (x tới trước, y sang phải, z xuống dưới) -> pixel ảnh gốc
    fun toPixel(x: Float, y: Float, z: Float, out: FloatArray) {
        if (!fish) { out[0] = cx + f * y / x; out[1] = cy + f * z / x; return }
        val a = x * cp - z * sp; val c = x * sp + z * cp
        val fwd = a * cq - y * sq; val side = a * sq + y * cq
        val r = kotlin.math.hypot(side, c)
        val k = if (r < 1e-6f) f / max(1e-6f, fwd) else f * kotlin.math.atan2(r, fwd) / r
        out[0] = mx + side * k; out[1] = my + c * k
    }

    // Pixel ảnh gốc -> hướng nhìn: [0] lệch ngang, [1] xuống dưới, cho mỗi mét tới trước
    fun ray(u: Float, v: Float): FloatArray {
        if (!fish) return floatArrayOf((u - cx) / f, (v - cy) / f)
        val dx = u - mx; val dy = v - my
        val r = kotlin.math.hypot(dx, dy)
        val s = if (r < 1e-3f) 1f / f else kotlin.math.sin(r / f) / r
        val fwd = kotlin.math.cos(r / f); val side = dx * s; val c = dy * s
        val a = fwd * cq + side * sq
        val x = max(0.05f, a * cp + c * sp)
        return floatArrayOf((side * cq - fwd * sq) / x, (c * cp - a * sp) / x)
    }

    // Bề ngang hộp tính theo góc nhìn, ở giữa chiều cao hộp
    fun wide(x1: Float, x2: Float, y: Float) = ray(x2, y)[0] - ray(x1, y)[0]
}

object HudRenderer {
    private const val LANE = 0
    private const val LANE_PROB = 528
    private const val EDGES = 536
    private const val POSE = 887
    private const val PLAN = 917
    private const val LEAD = 1907
    private const val LEAD_PROB = 2051
    // Chiều cao camera so với mặt đường (m), cộng vào z của quỹ đạo và dùng để đo khoảng cách theo điểm tiếp đất của hộp.
    // Chỉnh trong Cài đặt (mặc định 1,22 m như xe openpilot); đo sai 10% thì khoảng cách theo hộp sai 10%.
    @Volatile var camH = 1.22f
    // Chế độ phản chiếu kính lái: nền đen, không vẽ hình camera / làn / hộp, chỉ chữ số và viền cảnh báo (UI lật gương)
    @Volatile var reflect = false
    // Kết quả của khung gần nhất, cho nơi khác đọc (gửi sang box): khoảng cách vật gần nhất trên đường đi (NaN = không có), loại, mức cảnh báo
    @Volatile var leadM = Float.NaN
        private set
    @Volatile var leadWhat = ""
        private set
    @Volatile var leadLevel = 0
        private set
    private const val FOCUS_RANGE_M = 60f   // chỉ làm nổi bật đối tượng trong tầm này (m)
    private const val WARN_MIN_SPEED = 2f      // m/s (~7 km/h): xe đứng yên thì không cảnh báo
    private const val WARN_MIN_DIST = 4f        // m: khoảng cách bám đuôi tối thiểu (chỉ áp dụng khi chạy nhanh)
    private const val CITY_BOX_M = 50f          // m: chế độ Trong phố chỉ vẽ hộp vật gần hơn mức này
    private const val WARN_HEADWAY_S = 1.0f     // s: bám đuôi nguy hiểm khi (khoảng cách / tốc độ xe) nhỏ hơn mức này
    private const val CRAWL_SPEED = 5.5f        // m/s (~20 km/h): dưới mức này coi là kẹt xe / bò, không báo theo khoảng cách đơn thuần
    private const val MIN_CLOSING = 0.3f        // m/s: tốc độ áp sát tối thiểu để tính là "đang lao tới"
    private const val TTC_DANGER = 2.0f         // s: dưới mức này -> nguy hiểm (tiếng tít + viền đỏ)
    private const val TTC_CAUTION = 3.5f        // s: dưới mức này -> chú ý (chỉ viền vàng, không tiếng)
    private const val SIGN_MIN_H = 0.035f      // chiều cao tối thiểu của biển/đèn so với chiều cao ảnh
    private const val LIGHT_MIN_H = 0.02f
    private const val LIGHT_TALL = 0.9f         // m: chiều cao hộp đèn 3 bóng, để ước lượng còn cách bao xa
    private const val RED_BRAKE = 1.5f          // m/s²: muốn dừng trước đèn đỏ phải phanh mạnh hơn mức này thì nhắc
    private const val NEAR_DIST = 1.5f          // m: quá gần mà vẫn đang áp sát -> nguy hiểm
    private const val TIGHT_MARGIN = 0.15f      // nới dải quỹ đạo khi xét vật cản KHÔNG phải xe dẫn đầu (xe máy chạy sát bên không tính)
    private const val CUTIN_MIN_SPEED = 2.8f    // m/s (~10 km/h): xe mình phải đang chạy
    private const val CUTIN_RANGE_M = 15f       // chỉ xét xe trong tầm 15 m
    private const val CUTIN_DANGER_M = 7f       // gần hơn: nguy hiểm (đỏ + tiếng)
    private const val CUTIN_LAT_MS = 0.6f       // vận tốc ngang tối thiểu hướng vào đầu xe (m/s)
    private const val CUTIN_T_S = 1.2f          // sẽ chạm dải đường của mình trong vòng 1,2 s
    private const val CUTIN_MAX_YAW = 0.06f     // đang ôm cua / đánh lái thì bỏ qua (mọi vật trôi ngang trong ảnh)
    private const val BUMPER_M = 1.5f           // m: camera sau kính lái cách mũi xe chừng này, thời gian tới va chạm tính từ mũi xe
    private const val STOP_GAP_M = 6f           // m: vạch dừng nằm trước cột đèn
    private const val EGO_ID = -3               // mã dành cho tốc độ xe mình (để biết đang phanh)
    private const val REACT_S = 1.5f            // s: thời gian người lái kịp phản ứng
    private const val BRAKE_MS2 = 6.5f          // m/s²: phanh gấp trên đường khô
    private const val BRAKE_RAIN = 4.5f         // m/s²: đường ướt
    private const val TTC_SLOW = 1.3f           // s: áp sát dưới 3 m/s (kẹt xe nhích từng chút) thì nhấp phanh là dừng, chưa cần kêu
    private const val TTC_MAX_DANGER = 3.6f     // s: áp sát nhanh cỡ nào cũng không kêu sớm hơn mức này
    private const val HALF_CAR = 0.9f           // m: nửa bề ngang xe mình
    private const val SIDE_RANGE_M = 45f        // m: vật bên hông xa hơn mức này đo ngang chưa đủ chắc
    private const val SIDE_CAR_M = 25f          // m: riêng ô tô, xe tải (hộp to, mép hộp rung nhiều)
    private const val SIDE_TTC = 2.6f           // s: người / xe băng ngang, sắp gặp nhau trong chừng này thì báo đỏ
    private const val LEAD_ID = -2              // mã chuyển động dành cho xe dẫn đầu của comma.ai
    private const val ZONE_MARGIN = 0.25f   // nới dải làn mỗi bên theo tỉ lệ bề rộng làn (xe lấn một nửa vẫn tính)
    private const val HOOD_EDGE = 0.02f     // hộp có đáy cách mép capo < 2% chiều cao ảnh coi là "chạm capo"
    private const val HOOD_WIDE = 0.6f      // hộp chạm mép dưới và rộng hơn 60% khung = chính capo / taplo, không phải xe
    private val X_IDXS = FloatArray(33) { val r = it / 32f; 192f * r * r }

    private fun sigmoid(x: Float) = 1f / (1f + exp(-x))

    // Tắt comma.ai (tiết kiệm nhiệt): đầu ra giả "đường thẳng" cho HUD. Làn ±1,8 m, quỹ đạo thẳng, vạch làn và
    // mép đường ẩn, không có xe dẫn đầu của model: khoảng cách và cảnh báo va chạm lấy hoàn toàn từ hộp YOLO.
    fun straightOut(): FloatArray {
        val o = FloatArray(2200)
        val ys = floatArrayOf(-5.4f, -1.8f, 1.8f, 5.4f)
        for (l in 0 until 4) {
            for (i in 0 until 33) { o[LANE + l * 66 + i * 2] = ys[l]; o[LANE + l * 66 + i * 2 + 1] = camH }
            o[LANE_PROB + l * 2 + 1] = -10f
        }
        for (e in 0 until 2) for (i in 0 until 33) { o[EDGES + e * 66 + i * 2] = if (e == 0) -1000f else 1000f; o[EDGES + e * 66 + i * 2 + 1] = camH }
        for (p in 0 until 33) o[PLAN + p * 15] = X_IDXS[p]
        o[LEAD_PROB] = -10f
        return o
    }

    // Chi tiết lần đánh giá nguy cơ gần nhất (cho nhật ký cảnh báo); chỉ luồng hiển thị ghi/đọc
    var riskDist = Float.NaN      // m, vật cản gần nhất trên quỹ đạo
        private set
    var riskClosing = 0f          // m/s, dương = đang lại gần
        private set
    var riskTtc = Float.NaN       // s, NaN nếu không áp sát
        private set
    var riskCls = -1              // lớp COCO của vật cản; -1 = xe dẫn đầu của model, không ghép được hộp YOLO
        private set
    var riskReason = ""           // luật nào kích hoạt
        private set
    var riskBox: Detection? = null
        private set
    // Loại cảnh báo để chọn câu đọc: "ttc", "near", "tail", "gap", "cutin"
    var riskKind = ""
        private set
    var cutInLeft = false          // xe cắt đầu từ bên trái (false = bên phải)
        private set
    // Xe trước đã chạy (đang đứng yên): bật một lần, luồng gọi đọc xong thì đặt lại bằng consumeLeadMoved()
    @Volatile private var leadMovedFlag = false
    private var seenCls = -1                     // biển STOP / đèn giao thông camera vừa thấy
    private var seenAt = 0L
    private const val SEEN_MS = 4000L
    private const val LIGHT_MS = 1500L           // màu đèn đổi nhanh: chỉ giữ 1,5 giây
    fun consumeLeadMoved(): Boolean { val v = leadMovedFlag; leadMovedFlag = false; return v }
    // Biển giới hạn tốc độ đọc được (model YOLO riêng có lớp biển tốc độ); 0 = chưa thấy
    @Volatile var signLimit = 0
        private set
    @Volatile var signAtMs = 0L
        private set
    // Cho hiệu chỉnh chiều cao camera: khoảng cách theo điểm tiếp đất của xe phía trước ở khung gần nhất (NaN nếu không có)
    @Volatile var calibGround = Float.NaN
        private set

    // ---- Chuyển động của từng vật (dùng pts video, không dùng đồng hồ thật) ----
    private val motion = Motion()
    private var lastDets: List<Detection>? = null
    private var egoAt = 0L
    private var redScans = 0           // số lần quét liền thấy đèn đỏ
    private var egoBrake = 0f          // m/s², dương = xe mình đang giảm tốc
    private var lastOut: FloatArray? = null
    private var lastPts = -1L
    // Theo dõi "xe trước đã chạy"
    private var stopSince = -1L
    private var stopLeadD = 0f
    private var lastLeadD = -100f
    private var growSince = -1L
    private var movedFired = false

    // Gọi khi bắt đầu chạy video mới
    // Xe chỉ comma.ai thấy, YOLOX không khoanh được: đo ổn định liên tục SOLO_US mới hiện số. Camera không nhìn ra đường
    // (chĩa xuống sàn, che ống kính) thì comma.ai đoán bừa, số nhảy lung tung. Cảnh báo không đi qua bộ lọc này.
    private var soloD = Float.NaN
    private var soloSince = 0L
    private const val SOLO_US = 700_000L
    private const val SOLO_MAX_M = 100f
    private fun soloSteady(d: Float, pts: Long): Boolean {
        if (soloD.isNaN() || abs(d - soloD) > max(3f, soloD * 0.15f)) soloSince = pts
        soloD = d
        return d <= SOLO_MAX_M && pts - soloSince >= SOLO_US
    }

    fun resetRisk() {
        stopSince = -1L
        soloD = Float.NaN
        motion.reset()
        lastDets = null; lastOut = null; egoBrake = 0f; egoAt = 0L; redScans = 0
        lastPts = -1L
    }

    // Lệch ngang của đường đi dự kiến ở khoảng cách x (m, dương = bên phải)
    private fun planYAt(o: FloatArray, x: Float): Float {
        for (p in 1 until 33) {
            val b = PLAN + p * 15; val a = b - 15
            if (o[b] >= x && o[b] > o[a]) return o[a + 1] + (o[b + 1] - o[a + 1]) * ((x - o[a]) / (o[b] - o[a])).coerceIn(0f, 1f)
        }
        return o[PLAN + 32 * 15 + 1]
    }

    // Ghi thêm một lần đo cho mỗi vật khi AI vừa có kết quả mới (các khung ở giữa dùng lại kết quả cũ thì không đo thêm)
    private fun feedMotion(o: FloatArray, cam: Cam, dets: List<Detection>, ptsUs: Long, vEgo: Float, leadD: Float, leadY: Float) {
        if (lastPts >= 0 && ptsUs < lastPts) motion.reset()
        lastPts = ptsUs
        if (ptsUs - egoAt >= 80_000L || ptsUs < egoAt) {
            egoAt = ptsUs
            val e = motion.put(EGO_ID, ptsUs, vEgo, 0f)
            egoBrake = if (e.closing.isNaN()) 0f else e.closing - 0.5f * e.closingErr
        }
        if (dets !== lastDets) {
            lastDets = dets
            for (d in dets) {
                if (d.id < 0 || !d.fresh || d.cut || d.cls == 9 || d.cls == 11 || isSpeedSign(d.cls)) continue
                val m = objDist(cam, d)
                if (m < 120f) {
                    // Lệch ngang tính tới MÉP gần đường đi nhất của hộp: tâm hộp trôi theo hông xe khi tới gần nên hay báo nhầm xe đỗ
                    val row = (d.y1 + d.y2) / 2f
                    val a = cam.ray(d.x1, row)[0] * m; val b = cam.ray(d.x2, row)[0] * m; val py = planYAt(o, m)
                    val left = a + b < 2f * py
                    var e = if (left) b else a
                    // Xe bên cạnh lộ cả hông: mép trong của hộp là đầu XA của xe, nhìn gần đường mình hơn thật và cứ nhích
                    // vào khi mình tới gần. Trả lại đúng chỗ theo chiều dài thường gặp của loại xe.
                    val len = classLength(d.cls)
                    e = if (left == (e < 0f)) e * (1f + len / m) - planYAt(o, m + len) else e - py
                    // Vật đang đè lên giữa đường đi thì tính là 0 (luật xe trước lo), khỏi lẫn trái với phải
                    motion.put(d.id, ptsUs, m, if (left) min(e, 0f) else max(e, 0f))
                }
            }
        }
        if (o !== lastOut) {
            lastOut = o
            if (!leadD.isNaN()) motion.put(LEAD_ID, ptsUs, leadD, leadY - planYAt(o, leadD))
        }
        motion.prune(ptsUs)
    }

    // Ngưỡng đỏ (giây tới va chạm): đủ cho người lái phản ứng rồi phanh gấp. Áp sát càng nhanh càng phải báo sớm;
    // mức cố định 1,8 giây chỉ đủ khi áp sát dưới khoảng 30 km/h.
    private fun dangerTtc(closing: Float, rain: Boolean): Float =
        (REACT_S + closing / (2f * (if (rain) BRAKE_RAIN else BRAKE_MS2))).coerceIn(if (closing < 3f) TTC_SLOW else if (rain) TTC_DANGER_RAIN else TTC_DANGER, TTC_MAX_DANGER)

    private fun median(a: Float, b: Float, c: Float): Float {      // bỏ qua số chưa có (NaN)
        if (a.isNaN()) return if (b.isNaN()) c else if (c.isNaN()) b else min(b, c)
        if (b.isNaN()) return if (c.isNaN()) a else min(a, c)
        if (c.isNaN()) return min(a, b)
        return max(min(a, b), min(max(a, b), c))
    }

    private fun proj(c: Cam, x: Float, y: Float, z: Float): PointF? {
        if (x < 3f) return null
        val q = FloatArray(2)
        c.toPixel(x, y, z, q)
        return PointF(q[0] * c.scale, q[1] * c.scale)
    }

    private fun pathOf(pts: List<PointF?>): Path {
        val p = Path()
        var open = false
        for (q in pts) {
            if (q == null) { open = false; continue }
            if (!open) { p.moveTo(q.x, q.y); open = true } else p.lineTo(q.x, q.y)
        }
        return p
    }

    private fun stroke(argb: Long) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = argb.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }

    private fun fillP(argb: Long) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = argb.toInt(); style = Paint.Style.FILL
    }

    private val greenLine = stroke(0xFF4FC3F7)
    private val laneGlow = stroke(0x554FC3F7)
    private val farLine = stroke(0xAAFFFFFF)
    private val edgeLine = stroke(0xFFFFFFFF)
    private val boxLine = stroke(0xFFFFFFFF)
    private val zoneFill = fillP(0x6600A060)
    private val pathFill = fillP(0x7799F0C0)
    private val bandP = fillP(0xFFFFFFFF)
    private const val SHIFT_C = 0xA8FFB020          // phần dải đi lấn sang làn bên (chuyển làn): vàng cam
    private val leadFill = fillP(0xFFFFC107)
    private val boxFill = fillP(0xAA202020)
    private val focusFill = fillP(0x26FFC107)
    private val pillFill = fillP(0xFFFFC107)
    private val hoodFill = fillP(0x99000000)
    private val hoodLine = stroke(0x88FFFFFF)
    private val badgeFill = fillP(0xCC202020)
    private val redFill = fillP(0xFFD32F2F)
    private val bodyFill = fillP(0xFF37474F)
    private val lampFill = fillP(0xFF78909C)
    private val LAMP = intArrayOf(0xFFFF1744.toInt(), 0xFFFFC400.toInt(), 0xFF00E676.toInt())
    private val badgeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val badgeNum = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER
    }
    private val limitText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; color = 0xFF202020.toInt(); textAlign = Paint.Align.CENTER
    }
    private val bracketLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC107.toInt(); style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE; strokeJoin = Paint.Join.MITER
    }

    private fun classColor(c: Int): Int = when (c) {
        2 -> 0xFF4FC3F7.toInt()   // ô tô
        3 -> 0xFFFFA726.toInt()   // xe máy
        5, 7 -> 0xFFBA68C8.toInt() // xe buýt, xe tải
        0 -> 0xFFF06292.toInt()   // người
        else -> 0xFFC6FF00.toInt() // xe đạp
    }

    // Mũi tên trắng chạy dọc dải comma.ai : cách nhau 6 m, trôi tới 9 m/s, mờ dần về xa
    private val planChev = fillP(0xD0FFFFFF)
    private fun drawPlanChevrons(canvas: Canvas, cam: Cam, o: FloatArray, animSec: Float) {
        val n = 33
        val cum = FloatArray(n)
        var m = 1
        for (p in 1 until n) {
            val b = PLAN + p * 15; val a = PLAN + (p - 1) * 15
            if (o[a] > 60f) break
            cum[p] = cum[p - 1] + kotlin.math.hypot(o[b] - o[a], o[b + 1] - o[a + 1])
            m = p + 1
        }
        if (m < 2) return
        val tot = cum[m - 1]
        val sp = 6f
        var s = (animSec * 9f) % sp
        var i = 1
        val chev = Path()
        while (s < tot) {
            while (i < m - 1 && cum[i] < s) i++
            val a = PLAN + (i - 1) * 15; val b = PLAN + i * 15
            val seg = (cum[i] - cum[i - 1]).takeIf { it > 0f } ?: 1f
            val f = (s - cum[i - 1]) / seg
            val x = o[a] + (o[b] - o[a]) * f; val y = o[a + 1] + (o[b + 1] - o[a + 1]) * f
            val z = o[a + 2] + (o[b + 2] - o[a + 2]) * f + camH
            val dx = (o[b] - o[a]) / seg; val dy = (o[b + 1] - o[a + 1]) / seg
            s += sp
            if (x < 3.3f) continue
            val ny = dx; val nx = -dy     // pháp tuyến ngang
            val len = 1.3f; val w = 0.7f; val th = 0.5f
            val tip = floatArrayOf(x + dx * len, y + dy * len)
            val cl = floatArrayOf(x - dx * 0.2f + nx * w, y - dy * 0.2f + ny * w)
            val cr = floatArrayOf(x - dx * 0.2f - nx * w, y - dy * 0.2f - ny * w)
            val pts = listOf(cl, tip, cr,
                floatArrayOf(cr[0] + dx * th, cr[1] + dy * th),
                floatArrayOf(tip[0] - dx * th, tip[1] - dy * th),
                floatArrayOf(cl[0] + dx * th, cl[1] + dy * th)).map { proj(cam, it[0], it[1], z) }
            if (pts.any { it == null }) continue
            chev.reset()
            pts.forEachIndexed { j, q -> if (j == 0) chev.moveTo(q!!.x, q.y) else chev.lineTo(q!!.x, q.y) }
            chev.close()
            planChev.alpha = (208 * ((60f - x) / 30f).coerceIn(0f, 1f)).toInt()
            canvas.drawPath(chev, planChev)
        }
    }

    // y của vạch làn l tại khoảng cách x (nội suy theo lưới X_IDXS của model)
    private fun laneYAt(o: FloatArray, l: Int, x: Float): Float {
        var i = 1
        while (i < 32 && X_IDXS[i] < x) i++
        val f = ((x - X_IDXS[i - 1]) / (X_IDXS[i] - X_IDXS[i - 1])).coerceIn(0f, 1f)
        val a = o[LANE + l * 66 + (i - 1) * 2]; val b = o[LANE + l * 66 + i * 2]
        return a + (b - a) * f
    }

    // trộn màu dải xanh -> vàng cam theo mức lấn làn f (0..1)
    private fun mixC(f: Float): Int {
        val a = 0x7799F0C0; val b = SHIFT_C.toInt()
        var out = 0
        for (s in intArrayOf(24, 16, 8, 0)) {
            val v = (((a ushr s) and 0xFF) * (1f - f) + ((b ushr s) and 0xFF) * f).roundToInt().coerceIn(0, 255)
            out = out or (v shl s)
        }
        return out
    }

    // Dải quỹ đạo: đoạn nằm trong làn mình màu xanh, đoạn lấn sang làn bên chuyển dần sang vàng cam (như khi đổi làn)
    private fun drawBand(canvas: Canvas, a: List<PointF>, b: List<PointF>, cross: List<Float>) {
        if (a.size < 2) return
        val y0 = (a[0].y + b[0].y) / 2f; val y1 = (a.last().y + b.last().y) / 2f
        if (cross.none { it > 0.05f } || y0 - y1 < 4f) { polygon(canvas, a, b, pathFill); return }
        val cols = IntArray(a.size); val pos = FloatArray(a.size)
        var last = 0f
        for (i in a.indices) {
            last = max(last, ((y0 - (a[i].y + b[i].y) / 2f) / (y0 - y1)).coerceIn(0f, 1f))
            pos[i] = last
            cols[i] = mixC(cross[i])
        }
        bandP.shader = LinearGradient(0f, y0, 0f, y1, cols, pos, Shader.TileMode.CLAMP)
        polygon(canvas, a, b, bandP)
    }

    private fun polygon(canvas: Canvas, a: List<PointF>, b: List<PointF>, paint: Paint) {
        if (a.size < 2) return
        val p = Path()
        p.moveTo(a[0].x, a[0].y)
        for (q in a) p.lineTo(q.x, q.y)
        for (q in b.asReversed()) p.lineTo(q.x, q.y)
        p.close()
        canvas.drawPath(p, paint)
    }

    // Ghép "điểm tiếp đất" của xe dẫn đầu (từ supercombo) với hộp YOLO gần nhất (chỉ phương tiện)
    private fun matchLead(dets: List<Detection>, qx: Float, qy: Float, s: Float): Detection? {
        var best: Detection? = null
        var bestD = Float.MAX_VALUE
        for (d in dets) {
            val w = (d.x2 - d.x1) * s
            val h = (d.y2 - d.y1) * s
            if (w < 1f || h < 1f) continue
            val bx = (d.x1 + d.x2) * 0.5f * s
            val dx = abs(qx - bx) / w
            val dy = (qy - d.y2 * s) / h
            if (dx > 0.7f || dy < -0.7f || dy > 0.5f) continue
            // Ưu tiên phương tiện; hộp "người" chỉ là phương án dự phòng (thường là người lái xe máy)
            val dist = dx + abs(dy) + (if (d.cls == 0) 0.4f else 0f)
            if (dist < bestD) { bestD = dist; best = d }
        }
        return best
    }

    // Khoảng cách ước lượng từ điểm tiếp đất của hộp (mặt đường phẳng, camera cao camH)
    private fun groundDist(cam: Cam, d: Detection): Float {
        val down = cam.ray((d.x1 + d.x2) / 2f, d.y2)[1]
        return if (down * cam.f < 2f) Float.MAX_VALUE else camH / down
    }

    // Chiều dài thân xe để bù phần hông lộ ra (m), lấy thấp hơn thật cho chắc
    private fun classLength(c: Int): Float = when (c) {
        2 -> 3.2f
        5 -> 7.5f
        7 -> 5f
        1, 3 -> 1.3f
        else -> 0f
    }

    // Bề ngang thật theo loại (m), để đo khoảng cách theo bề rộng hộp (nhìn từ phía sau)
    private fun classWidth(c: Int): Float = when (c) {
        0 -> 0.5f; 1 -> 0.6f; 2 -> 1.8f; 3 -> 0.75f; 5 -> 2.5f; 7 -> 2.3f
        else -> 0f
    }
    private var lastSrcW = 0f

    // Khoảng cách kết hợp: điểm tiếp đất (60%) + bề ngang hộp theo loại xe (40%). Hộp bị cắt ở mép khung thì chỉ dùng điểm tiếp đất.
    private fun objDist(cam: Cam, d: Detection): Float {
        val g = groundDist(cam, d)
        val wr = classWidth(d.cls)
        val bw = d.x2 - d.x1
        val edge = d.cut || d.x1 < 2f || (lastSrcW > 0f && d.x2 > lastSrcW - 2f)
        val wd = if (wr > 0f && bw > 4f && !edge) wr / cam.wide(d.x1, d.x2, (d.y1 + d.y2) / 2f) else Float.NaN
        return when {
            wd.isNaN() -> g
            g == Float.MAX_VALUE -> wd
            else -> 0.6f * g + 0.4f * wd
        }
    }

    // Hai mép (x trái, x phải) của dải tại hàng ảnh py (toạ độ hiển thị); null nếu ngoài dải
    private fun bandAt(l: List<PointF>, r: List<PointF>, py: Float): FloatArray? {
        val n = minOf(l.size, r.size)
        if (n < 2) return null
        fun yAt(i: Int) = (l[i].y + r[i].y) * 0.5f
        var seg = -1
        for (i in 0 until n - 1) {
            if (yAt(i) > yAt(i + 1) && yAt(i) >= py && py >= yAt(i + 1)) { seg = i; break }
        }
        if (seg < 0) { if (yAt(0) > yAt(1) && py > yAt(0)) seg = 0 else return null }
        val ya = yAt(seg); val yb = yAt(seg + 1)
        val t = ((ya - py) / (ya - yb)).coerceIn(-2f, 1f)
        val lx = l[seg].x + t * (l[seg + 1].x - l[seg].x)
        val rx = r[seg].x + t * (r[seg + 1].x - r[seg].x)
        return if (rx > lx) floatArrayOf(lx, rx) else null
    }

    // Điểm (px, py) có nằm trong dải giữa hai đường biên (đã chiếu lên ảnh) không.
    // Nội suy bề rộng tại hàng ảnh py rồi nới thêm margin * bề rộng mỗi bên.
    private fun inBand(l: List<PointF>, r: List<PointF>, px: Float, py: Float, margin: Float): Boolean {
        val n = minOf(l.size, r.size)
        if (n < 2) return false
        fun yAt(i: Int) = (l[i].y + r[i].y) * 0.5f
        var seg = -1
        for (i in 0 until n - 1) {
            if (yAt(i) > yAt(i + 1) && yAt(i) >= py && py >= yAt(i + 1)) { seg = i; break }
        }
        if (seg < 0) {
            // Gần hơn điểm đầu tiên (< ~3 m): ngoại suy theo đoạn đầu; xa hơn điểm cuối: bỏ
            if (yAt(0) > yAt(1) && py > yAt(0)) seg = 0 else return false
        }
        val ya = yAt(seg)
        val yb = yAt(seg + 1)
        val t = ((ya - py) / (ya - yb)).coerceIn(-2f, 1f)
        val lx = l[seg].x + t * (l[seg + 1].x - l[seg].x)
        val rx = r[seg].x + t * (r[seg + 1].x - r[seg].x)
        val wd = rx - lx
        if (wd <= 0f) return false
        return px >= lx - margin * wd && px <= rx + margin * wd
    }

    // Viền bốn góc (chữ L) như khung AEB
    private fun brackets(canvas: Canvas, r: RectF, len: Float, paint: Paint) {
        val l = minOf(len, r.width() / 2.5f, r.height() / 2.5f)
        val p = Path()
        p.moveTo(r.left, r.top + l); p.lineTo(r.left, r.top); p.lineTo(r.left + l, r.top)
        p.moveTo(r.right - l, r.top); p.lineTo(r.right, r.top); p.lineTo(r.right, r.top + l)
        p.moveTo(r.right, r.bottom - l); p.lineTo(r.right, r.bottom); p.lineTo(r.right - l, r.bottom)
        p.moveTo(r.left + l, r.bottom); p.lineTo(r.left, r.bottom); p.lineTo(r.left, r.bottom - l)
        canvas.drawPath(p, paint)
    }

    // Màu hộp theo trạng thái (không theo loại xe): xanh lá = an toàn, vàng = chú ý, đỏ = dễ va chạm,
    // xanh dương mờ = đối tượng xung quanh, ngoài dải đường phía trước
    private const val SAFE_C = 0xFF00E676.toInt()
    private const val CAUTION_C = 0xFFFFC107.toInt()
    private const val DANGER_C = 0xFFFF1744.toInt()
    private const val SIDE_C = 0x9940A9FF.toInt()

    // Đối tượng xung quanh: viền mảnh xanh dương mờ, không nhãn
    private fun drawDim(canvas: Canvas, d: Detection, s: Float, k: Float) {
        val r = RectF(d.x1 * s, d.y1 * s, d.x2 * s, d.y2 * s)
        boxLine.color = SIDE_C
        boxLine.strokeWidth = 2f * k
        canvas.drawRect(r, boxLine)
    }

    // Đối tượng trong dải đường phía trước: khung bo góc viền sáng + nền mờ cùng màu trạng thái, không nhãn chữ
    // (loại xe và khoảng cách đã hiện ở giữa dải trên cùng). Quầng sáng = nét rộng trong mờ, không dùng blur cho nhẹ CPU
    private val focusGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private fun drawFocus(canvas: Canvas, d: Detection, s: Float, k: Float, isLead: Boolean, color: Int) {
        val pad = 6f * k
        val r = RectF(d.x1 * s - pad, d.y1 * s - pad, d.x2 * s + pad, d.y2 * s + pad)
        val rad = minOf(14f * k, minOf(r.width(), r.height()) * 0.18f)
        focusFill.color = (color and 0x00FFFFFF) or 0x26000000
        canvas.drawRoundRect(r, rad, rad, focusFill)
        focusGlow.color = (color and 0x00FFFFFF) or 0x55000000
        focusGlow.strokeWidth = (if (isLead) 12f else 9f) * k
        canvas.drawRoundRect(r, rad, rad, focusGlow)
        boxLine.color = color
        boxLine.strokeWidth = (if (isLead) 3.5f else 2.5f) * k
        canvas.drawRoundRect(r, rad, rad, boxLine)
    }

    // Khoảng cách an toàn tối thiểu khi chạy cao tốc (mặt đường khô, bằng phẳng), theo quy định hiện hành:
    // 60 km/h: 35 m; >60–80: 55 m; >80–100: 70 m; >100–120: 100 m. Dưới 60 km/h: không có mức cố định (trả 0).
    // Trời mưa / sương mù: tăng thêm 30%.
    fun highwayGap(kmh: Float, wet: Boolean): Float {
        val v = kmh.roundToInt()
        val g = when {
            v < 60 -> return 0f
            v <= 60 -> 35f
            v <= 80 -> 55f
            v <= 100 -> 70f
            else -> 100f
        }
        return if (wet) g * WET_GAIN else g
    }
    private const val WET_GAIN = 1.3f
    // Chế độ đường
    const val MODE_CITY = 0      // Trong phố: TTC + bám đuôi, kẹt xe không kêu
    const val MODE_HIGHWAY = 1   // Cao tốc: thêm khoảng cách tối thiểu theo luật từ 60 km/h
    const val MODE_RAIN = 2      // Mưa: phanh dài hơn -> báo sớm hơn (TTC dài hơn, giãn cách 1,5 s, khoảng cách luật +30%)
    private const val TTC_DANGER_RAIN = 2.5f
    private const val TTC_CAUTION_RAIN = 4.5f
    private const val HEADWAY_RAIN_S = 1.5f
    private const val HW_DANGER = 0.5f   // cao tốc: gần hơn 50% khoảng cách tối thiểu -> nguy hiểm (tiếng tít)

    // ---- Kiểu chữ HUD: mảnh, hình học. Có file assets/fonts/hud.ttf thì dùng (gợi ý: Exo 2 ExtraLight), không thì Roboto Thin ----
    private var thin: Typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private var light: Typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    // Số khoảng cách ở giữa: chữ đậm. Có assets/fonts/hud_bold.ttf thì dùng (gợi ý: Exo 2 Bold)
    private var bold: Typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
    fun setFont(t: Typeface?) { if (t != null) { thin = t; light = t } }
    fun setBoldFont(t: Typeface?) { if (t != null) bold = t }

    private val tBig = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tSmall = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topShade = Paint()
    private var shadeKey = -1f

    // Dải tối mờ phía trên để chữ đọc được trên mọi khung hình
    private fun drawTopShade(canvas: Canvas, w: Int, k: Float) {
        val h = 330f * k
        if (shadeKey != h) {
            shadeKey = h
            topShade.shader = LinearGradient(0f, 0f, 0f, h, 0xB0000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h, topShade)
    }

    // Chữ có khoảng cách ký tự (nhãn nhỏ in hoa)
    private fun label(canvas: Canvas, text: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align,
                      face: Typeface = light) {
        tSmall.typeface = face
        tSmall.textSize = size
        tSmall.color = color
        tSmall.letterSpacing = 0.18f
        tSmall.textAlign = align
        canvas.drawText(text, x, y, tSmall)
        tSmall.letterSpacing = 0f
    }

    // Viền cảnh báo mảnh bao cả khung hình, từ mép trên xuống tới vạch capo (không tính capo)
    private val alertLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val alertFill = fillP(0x14FF1744)
    private fun drawAlertFrame(canvas: Canvas, w: Int, top: Float, bottom: Float, k: Float, state: Int, animSec: Float) {
        if (state <= 0 || bottom - top < 40f * k) return
        val inset = 6f * k
        val r = RectF(inset, top + inset, w - inset, bottom - inset)
        if (state >= 2) {
            if ((animSec / 0.15f).toInt() % 2 == 1) return      // chớp
            canvas.drawRoundRect(r, 16f * k, 16f * k, alertFill)
            alertLine.color = DANGER_C
            alertLine.strokeWidth = 5f * k
        } else {
            alertLine.color = CAUTION_C
            alertLine.strokeWidth = 3.5f * k
        }
        canvas.drawRoundRect(r, 16f * k, 16f * k, alertLine)
    }

    // Khoảng cách tối thiểu theo chế độ: Cao tốc theo luật, Mưa luôn +30%, Trong phố không có
    private fun modeGap(mode: Int, kmh: Float): Float = when (mode) {
        MODE_HIGHWAY -> highwayGap(kmh, false)
        MODE_RAIN -> highwayGap(kmh, true)
        else -> 0f
    }

    // Nhãn chế độ kiểu "LANE ASSIST": hai vạch làn đứt khúc chụm lên trên + chữ in hoa giãn
    private val modeIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    // Biển giới hạn tốc độ kiểu P.127: nền trắng, viền đỏ, số đen
    private val signWhite = fillP(0xFFFFFFFF)
    private fun drawLimitSign(canvas: Canvas, cx: Float, cy: Float, r: Float, limit: Int) {
        canvas.drawCircle(cx, cy, r, signWhite)
        badgeRing.color = 0xFFE53935.toInt()
        badgeRing.strokeWidth = r * 0.2f
        canvas.drawCircle(cx, cy, r - r * 0.1f, badgeRing)
        val txt = limit.toString()
        limitText.typeface = bold
        limitText.textSize = if (txt.length >= 3) r * 0.72f else r * 0.95f
        val fm = limitText.fontMetrics
        canvas.drawText(txt, cx, cy - (fm.ascent + fm.descent) / 2f, limitText)
    }

    // Biển STOP (bát giác đỏ) hoặc đèn giao thông camera vừa thấy, hiện vài giây
    private fun drawSeenSign(canvas: Canvas, cx: Float, cy: Float, r: Float, cls: Int, k: Float) {
        if (cls == 11) {
            val p = Path()
            for (i in 0 until 8) {
                val a = Math.toRadians(22.5 + 45.0 * i)
                val x = cx + r * cos(a).toFloat(); val y = cy + r * sin(a).toFloat()
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            canvas.drawPath(p, redFill)
            badgeNum.textSize = r * 0.62f
            badgeNum.typeface = bold
            val fm = badgeNum.fontMetrics
            canvas.drawText("STOP", cx, cy - (fm.ascent + fm.descent) / 2f, badgeNum)
        } else {
            val bw = r * 0.95f
            canvas.drawRoundRect(RectF(cx - bw / 2f, cy - r, cx + bw / 2f, cy + r), r * 0.25f, r * 0.25f, bodyFill)
            for (i in -1..1) {
                lampFill.color = if (cls == 92 + i) LAMP[i + 1] else 0xFF78909C.toInt()
                canvas.drawCircle(cx, cy + i * r * 0.62f, r * 0.24f, lampFill)
            }
        }
    }

    // Góc phải dưới nút Cài đặt: 3 icon cùng cỡ, chữ nhỏ bên dưới: chế độ đường, GPS, CAMERA.
    // GPS / CAMERA: 0 = tốt (xanh), 1 = yếu / chậm (cam), 2 = mất (đỏ)
    private val stColor = intArrayOf(0xFF00E676.toInt(), 0xFFFFA726.toInt(), 0xFFFF1744.toInt())
    private val iconFill = fillP(0xFFFFFFFF)
    private val iconRect = RectF()
    private fun drawStatusBar(canvas: Canvas, right: Float, y: Float, k: Float, mode: Int, gps: Int, camSt: Int) {
        val (text, mc) = when (mode) {
            MODE_HIGHWAY -> "CAO TỐC" to 0xFFFFFFFF.toInt()
            MODE_RAIN -> "TRỜI MƯA" to 0xFF8FD8FF.toInt()
            else -> "TRONG PHỐ" to 0xFFFFFFFF.toInt()
        }
        val gc = stColor[gps.coerceIn(0, 2)]
        val cc = stColor[camSt.coerceIn(0, 2)]
        modeIcon.strokeWidth = 3f * k
        modeIcon.strokeJoin = Paint.Join.ROUND
        // CAMERA
        var x = right - 26f * k
        modeIcon.color = cc; iconFill.color = cc
        iconRect.set(x - 16f * k, y - 9f * k, x + 16f * k, y + 13f * k)
        canvas.drawRoundRect(iconRect, 5f * k, 5f * k, modeIcon)
        canvas.drawRect(x - 7f * k, y - 14f * k, x + 5f * k, y - 9f * k, iconFill)
        canvas.drawCircle(x, y + 2f * k, 6f * k, modeIcon)
        label(canvas, "CAMERA", x, y + 38f * k, 13f * k, cc, Paint.Align.CENTER, medium)
        // GPS: ghim vị trí
        x -= 76f * k
        modeIcon.color = gc; iconFill.color = gc
        iconRect.set(x - 10f * k, y - 15f * k, x + 10f * k, y + 5f * k)
        val pin = Path()
        pin.arcTo(iconRect, 153f, 234f, true)
        pin.lineTo(x, y + 15f * k)
        pin.close()
        canvas.drawPath(pin, modeIcon)
        canvas.drawCircle(x, y - 5f * k, 3.5f * k, iconFill)
        label(canvas, "GPS", x, y + 38f * k, 13f * k, gc, Paint.Align.CENTER, medium)
        // Chế độ đường
        x -= 84f * k
        modeIcon.color = mc
        when (mode) {
            MODE_HIGHWAY -> {
                val h = 26f * k
                val base = y + 13f * k
                for (side in 0..1) {
                    val sgn = if (side == 0) -1f else 1f
                    for (i in 0 until 3) {
                        val t0 = i / 3f; val t1 = t0 + 0.2f
                        canvas.drawLine(x + sgn * (13f - 8f * t0) * k, base - h * t0, x + sgn * (13f - 8f * t1) * k, base - h * t1, modeIcon)
                    }
                }
            }
            MODE_RAIN -> {
                val cloud = Path()
                iconRect.set(x - 15f * k, y - 10f * k, x + 1f * k, y + 6f * k); cloud.arcTo(iconRect, 90f, 180f, true)
                iconRect.set(x - 8f * k, y - 17f * k, x + 12f * k, y + 3f * k); cloud.arcTo(iconRect, 180f, 160f, false)
                iconRect.set(x + 3f * k, y - 7f * k, x + 17f * k, y + 7f * k); cloud.arcTo(iconRect, 270f, 180f, false)
                cloud.close()
                canvas.drawPath(cloud, modeIcon)
                for (dx in intArrayOf(-8, 0, 8)) canvas.drawLine(x + dx * k, y + 11f * k, x + (dx - 3) * k, y + 18f * k, modeIcon)
            }
            else -> {
                modeIcon.strokeWidth = 2.5f * k
                canvas.drawRect(x - 15f * k, y - 4f * k, x - 6f * k, y + 14f * k, modeIcon)
                canvas.drawRect(x - 5f * k, y - 15f * k, x + 5f * k, y + 14f * k, modeIcon)
                canvas.drawRect(x + 6f * k, y - 8f * k, x + 15f * k, y + 14f * k, modeIcon)
            }
        }
        label(canvas, text, x, y + 38f * k, 13f * k, mc, Paint.Align.CENTER, medium)
    }

    // Trả về mức cảnh báo: 0 = bình thường, 1 = chú ý (viền vàng, không tiếng), 2 = nguy hiểm (tiếng tít + viền đỏ)
    // ptsUs: thời điểm khung video (µs). signLimit: biển tốc độ camera vừa đọc được (0 = không có).
    fun draw(
        canvas: Canvas, o: FloatArray, cam: Cam, w: Int, dets: List<Detection>, ptsUs: Long,
        signLimit: Int = 0, animSec: Float = 0f,
        warnSpeedKmh: Float = 0f,        // tốc độ xe mình, chỉ để tính cảnh báo va chạm, không hiện lên màn hình
        srcH: Int = 0,                   // chiều cao ảnh nguồn (pixel gốc)
        hoodFrac: Float = 0f,            // tỉ lệ đáy khung bị capo che (0 = không che): bỏ qua cho hộp, cảnh báo và lớp vẽ đường
        roadMode: Int = MODE_CITY,       // chế độ đường: Trong phố / Cao tốc / Mưa (xem MODE_*)
        alertFrame: Int = 0,             // viền cảnh báo đang bật (do luồng gọi giữ nhịp): 0 = không, 1 = vàng, 2 = đỏ chớp
        gpsState: Int = 0,               // icon GPS: 0 tốt, 1 yếu, 2 mất
        camState: Int = 0,               // icon CAMERA: 0 tốt, 1 chậm, 2 mất kết quả nhận diện
        perfText: String = "",           // góc trái dưới, trên vạch capo: nhiệt CPU, pin, nhịp comma / YOLOX
        perfHot: Boolean = false,        // CPU >= 70°C: dòng trên chuyển đỏ
        lagS: Float = 0f,                // ảnh đang xét cũ bao nhiêu giây so với thực tế (trễ camera Wi-Fi + AI), để bù khi tính thời gian va chạm
        labels: Boolean = true           // false: chỉ vẽ mặt đường, phần chữ vẽ riêng bằng drawLabels / drawMark
    ): Int {
        if (o.size < 2054) return 0
        val k = w / 1280f
        val srcW = w / cam.scale
        val imgH = if (srcH > 0) srcH.toFloat() else cam.cy * 2f
        val hoodY = imgH * (1f - hoodFrac.coerceIn(0f, 0.6f))   // mép trên vùng capo (pixel gốc)
        val hoodYd = hoodY * cam.scale
        lastSrcW = srcW
        val show = !reflect
        if (reflect) canvas.drawColor(0xFF000000.toInt())

        canvas.save()
        canvas.clipRect(0f, 0f, w.toFloat(), hoodYd)

        // Vùng giữa hai vạch gần
        val lane = Array(4) { l ->
            List(33) { i -> proj(cam, X_IDXS[i], o[LANE + l * 66 + i * 2], o[LANE + l * 66 + i * 2 + 1]) }
        }
        val left = ArrayList<PointF>(); val right = ArrayList<PointF>()
        for (i in 0 until 33) {
            val a = lane[1][i]; val b = lane[2][i]
            if (a != null && b != null) { left.add(a); right.add(b) }
        }
        if (show) polygon(canvas, left, right, zoneFill)

        // Dải quỹ đạo dự kiến (rộng ~1,8 m); z của quỹ đạo là tương đối nên cộng camH
        val pl = ArrayList<PointF>(); val pr = ArrayList<PointF>(); val pc = ArrayList<Float>()
        // chỉ tô màu chuyển làn khi thấy rõ cả hai vạch làn mình và bề rộng làn hợp lý
        val laneOk = sigmoid(o[LANE_PROB + 3]) > 0.4f && sigmoid(o[LANE_PROB + 5]) > 0.4f &&
                abs(o[LANE + 132] - o[LANE + 66]) in 2.4f..5f
        for (p in 0 until 33) {
            val b = PLAN + p * 15
            val x = o[b]
            if (x > 80f) break
            val z = o[b + 2] + camH
            val a = proj(cam, x, o[b + 1] - 0.9f, z)
            val c = proj(cam, x, o[b + 1] + 0.9f, z)
            if (a != null && c != null) {
                pl.add(a); pr.add(c)
                var cr = 0f
                if (laneOk) {
                    val y1 = laneYAt(o, 1, x); val y2 = laneYAt(o, 2, x)
                    val inside = min(o[b + 1] - min(y1, y2), max(y1, y2) - o[b + 1])   // tâm dải cách vạch gần nhất (âm = đã qua vạch)
                    cr = ((0.6f - inside) / 1.2f).coerceIn(0f, 1f)
                }
                pc.add(cr)
            }
        }
        if (show) { drawBand(canvas, pl, pr, pc); drawPlanChevrons(canvas, cam, o, animSec) }

        // Mép đường (trắng)
        edgeLine.strokeWidth = 3f * k
        for (e in 0..1) {
            if (!show) break
            val pts = List(33) { i ->
                proj(cam, X_IDXS[i], o[EDGES + e * 66 + i * 2], o[EDGES + e * 66 + i * 2 + 1])
            }
            canvas.drawPath(pathOf(pts), edgeLine)
        }

        // Vạch làn
        for (l in 0..3) {
            if (!show) break
            val prob = sigmoid(o[LANE_PROB + l * 2 + 1])
            if (prob < 0.3f) continue
            val near = l == 1 || l == 2
            val lp = pathOf(lane[l])
            if (near) { laneGlow.strokeWidth = 16f * k; canvas.drawPath(lp, laneGlow) }
            val paint = if (near) greenLine else farLine
            paint.strokeWidth = (if (near) 5f else 3f) * k
            canvas.drawPath(lp, paint)
        }
        canvas.restore()

        // Xe phía trước (supercombo)
        val leadProb = sigmoid(o[LEAD_PROB])
        val hasLead = leadProb > 0.5f
        var lx = 0f
        var sx = 0f
        var leadQ: PointF? = null
        if (hasLead) {
            lx = o[LEAD]
            val ly = o[LEAD + 1]
            sx = exp(o[LEAD + 72].coerceIn(-5f, 6f))
            var zg = camH
            var best = Float.MAX_VALUE
            for (p in 0 until 33) {
                val d = abs(o[PLAN + p * 15] - lx)
                if (d < best) { best = d; zg = o[PLAN + p * 15 + 2] + camH }
            }
            leadQ = proj(cam, lx, ly, zg)
        }

        // Tách biển báo (đèn giao thông, STOP) khỏi các vật cản; biển chỉ hiện ở huy hiệu góc phải
        val objs = ArrayList<Detection>()
        var sign: Detection? = null
        val midW = cam.cx * 2f
        for (d in dets) {
            // Capo / taplo lọt khung bị YOLO nhận nhầm thành xe: nằm hẳn trong vùng capo,
            // hoặc chạm mép capo mà rộng gần hết khung (xe thật gần cỡ đó thì xe dẫn đầu của model đã tính rồi)
            if (d.y1 >= hoodY - HOOD_EDGE * imgH) continue
            if (d.y2 >= hoodY - HOOD_EDGE * imgH && d.x2 - d.x1 > HOOD_WIDE * srcW) continue
            if (isSpeedSign(d.cls)) {
                // Biển giới hạn tốc độ (model riêng): phía trên đường chân trời, đủ lớn -> ghi nhận làm giới hạn hiện tại
                val bh = d.y2 - d.y1
                if (bh >= SIGN_MIN_H * imgH * 0.8f && d.y2 <= cam.cy + 0.05f * imgH) {
                    this.signLimit = d.cls - SIGN_BASE
                    signAtMs = SystemClock.elapsedRealtime()
                }
                continue
            }
            if (d.cls == 9 || d.cls == 11) {
                val bx = (d.x1 + d.x2) * 0.5f
                val bw = d.x2 - d.x1
                val bh = d.y2 - d.y1
                // Lọc nhận nhầm: biển/đèn thật nằm phía trên đường chân trời, đủ lớn, đúng tỉ lệ
                // Đèn đã đọc được màu thì nhận từ xa hơn (nhỏ hơn): màu là bằng chứng đó đúng là đèn đang bật
                val minH = if (d.light > 0) LIGHT_MIN_H else SIGN_MIN_H
                if (bh < minH * imgH || bx < 0.15f * midW || bx > 0.85f * midW) continue
                if (d.y2 > cam.cy + 0.03f * imgH) continue            // đèn hậu, biển trên xe, vật đỏ dưới tầm nhìn
                if (d.cls == 11 && (bw / bh < 0.7f || bw / bh > 1.4f)) continue   // STOP gần vuông
                val cur = sign
                val better = cur == null || (d.cls == 11 && cur.cls != 11) ||
                        (d.cls == cur.cls && (d.x2 - d.x1) * (d.y2 - d.y1) > (cur.x2 - cur.x1) * (cur.y2 - cur.y1))
                if (better) sign = d
            } else {
                objs.add(d)
            }
        }

        // Hộp YOLO: đối tượng trên đường đi phía trước (trong làn/quỹ đạo, trong tầm FOCUS_RANGE_M)
        // được viền góc dày màu vàng kèm khoảng cách; đối tượng xung quanh chỉ viền mảnh, mờ.
        val leadDet = leadQ?.let { matchLead(objs, it.x, it.y, cam.scale) }
        val focus = HashSet<Detection>()
        for (d in objs) {
            if (objDist(cam, d) > FOCUS_RANGE_M) continue
            val px = (d.x1 + d.x2) * 0.5f * cam.scale
            val py = d.y2 * cam.scale
            if (inBand(left, right, px, py, ZONE_MARGIN) || inBand(pl, pr, px, py, 0.3f)) focus.add(d)
        }
        if (leadDet != null) focus.add(leadDet)

        // Nguy cơ va chạm dựa trên tốc độ áp sát và TTC (thời gian tới khi va chạm), không chỉ khoảng cách:
        // kẹt xe (bò sát nhau nhưng khoảng cách ổn định/giãn ra) -> im lặng; xe đang lao tới -> cảnh báo.
        val vEgo = warnSpeedKmh / 3.6f
        var dNear = Float.NaN
        var nearDet: Detection? = null
        var boxNear = Float.NaN          // vật gần nhất trên đường đi mà YOLOX khoanh được
        var boxDet: Detection? = null
        if (hasLead) { dNear = lx; nearDet = leadDet }
        for (d in focus) {
            if (d === leadDet) continue
            val px = (d.x1 + d.x2) * 0.5f * cam.scale
            val py = d.y2 * cam.scale
            if (!inBand(pl, pr, px, py, TIGHT_MARGIN)) continue   // chỉ vật cản thật sự trên quỹ đạo
            val gd = objDist(cam, d)
            if (boxNear.isNaN() || gd < boxNear) { boxNear = gd; boxDet = d }
            if (dNear.isNaN() || gd < dNear) { dNear = gd; nearDet = d }
        }
        val newDets = dets !== lastDets
        feedMotion(o, cam, dets, ptsUs, vEgo, if (hasLead) lx else Float.NaN, if (hasLead) o[LEAD + 1] else 0f)
        val leadM0 = if (hasLead) motion.get(LEAD_ID) else null
        // Xe chỉ comma.ai thấy, YOLOX không khoanh được: đo ổn định 0,7 giây mới tính (camera chĩa bậy thì comma.ai đoán lung tung)
        val solo = hasLead && nearDet == null
        val steady = solo && soloSteady(lx, ptsUs)
        if (!solo) soloD = Float.NaN
        val rain = roadMode == MODE_RAIN
        // Mình đang chuyển làn tránh nó: tới chỗ xe trước thì đường đi dự kiến đã lệch hẳn sang bên
        val leaving = hasLead && nearDet === leadDet && lx > 6f && abs(o[LEAD + 1] - planYAt(o, lx)) > 2.1f
        // Tốc độ áp sát của một vật trên đường đi: lấy số giữa của ba cách đo (hộp YOLOX, khoảng cách comma.ai, tốc độ xe trước theo comma.ai)
        fun closingOf(d: Detection?): Float {
            val m = d?.let { motion.get(it.id) }
            val box = m?.closing ?: Float.NaN
            if (d !== leadDet || leadM0 == null) return if (box.isNaN()) 0f else box - m!!.closingErr
            val c = median(box, leadM0.closing, if (leadM0.samples >= 3) vEgo - o[LEAD + 2] else Float.NaN)
            return if (c.isNaN()) 0f else c
        }
        val closing = if (dNear.isNaN()) 0f else closingOf(nearDet)
        var level = 0
        riskDist = dNear
        riskClosing = closing
        riskTtc = Float.NaN
        riskCls = nearDet?.cls ?: -1
        riskBox = nearDet
        riskReason = ""
        riskKind = ""
        calibGround = (leadDet ?: nearDet)?.let { groundDist(cam, it) }?.takeIf { it < 200f } ?: Float.NaN
        if (!dNear.isNaN() && vEgo >= WARN_MIN_SPEED && (!solo || steady) && !leaving) {
            val dHit = max(0.1f, dNear - BUMPER_M - max(0f, closing) * lagS)       // mũi xe còn cách bao nhiêu, ngay lúc này
            val crawl = vEgo < CRAWL_SPEED
            // Xe trước đang phanh thì tốc độ áp sát còn tăng: tính luôn gia tốc của nó (comma.ai đo) vào thời gian va chạm
            val brake = if (leadM0 != null && nearDet === leadDet && leadM0.samples >= 4 && o[LEAD + 2] > 1f) (-0.8f * o[LEAD + 3]).coerceIn(0f, 6f) else 0f
            val grow = if (brake > 1.2f && closing > -1f && !crawl) brake else 0f
            val ttc = when {
                grow > 0f -> { val c = max(closing, 0f); (sqrt(c * c + 2f * grow * dHit) - c) / grow }
                closing > MIN_CLOSING -> dHit / closing
                else -> Float.MAX_VALUE
            }
            if (ttc < Float.MAX_VALUE) riskTtc = ttc
            // Mình đang phanh đủ mạnh để dừng kịp: chỉ nhắc vàng, không kêu
            // Tốc độ áp sát là số trung bình của 0,9 giây vừa rồi nên khi đang phanh nó luôn cao hơn lúc này: trừ phần đã phanh được
            val cNow = max(0f, closing - egoBrake * 0.45f)
            val braking = egoBrake > (if (crawl) 0.5f else 1f) && grow == 0f && cNow * cNow / (2f * egoBrake) < dHit - (if (crawl) 0.3f else 1f)
            val limit = max(WARN_MIN_DIST, vEgo * (if (rain) HEADWAY_RAIN_S else WARN_HEADWAY_S))
            val gap = modeGap(roadMode, warnSpeedKmh)
            val ttcDanger = dangerTtc(max(0f, closing) + grow * 0.8f, rain)
            val ttcCaution = if (crawl && closing < 3f) ttcDanger + 0.7f else max(if (rain) TTC_CAUTION_RAIN else TTC_CAUTION, ttcDanger + 1f)
            level = when {
                ttc < ttcDanger && !braking -> 2
                dNear < NEAR_DIST && closing > MIN_CLOSING -> 2
                !crawl && dNear < limit * 0.6f && closing > -0.5f -> 2   // bám đuôi rất sát khi chạy nhanh
                ttc < ttcCaution -> 1
                !crawl && dNear < limit && closing > -0.5f -> 1          // bám đuôi khi chạy nhanh
                else -> 0
            }
            // Cao tốc: dưới khoảng cách tối thiểu theo luật -> chú ý; dưới một nửa mức đó -> nguy hiểm
            if (gap > 0f && level < 2) {
                if (dNear < gap * HW_DANGER && closing > -0.5f) level = 2
                else if (dNear < gap && level < 1) level = 1
            }
            riskReason = when {
                level == 0 -> ""
                ttc < ttcCaution -> "TTC"
                dNear < NEAR_DIST && closing > MIN_CLOSING -> "quá gần"
                gap > 0f && dNear < gap -> "dưới khoảng cách tối thiểu ${gap.roundToInt()} m"
                else -> "bám đuôi"
            }
            riskKind = when {
                level == 0 -> ""
                ttc < ttcCaution -> "ttc"
                dNear < NEAR_DIST && closing > MIN_CLOSING -> "near"
                gap > 0f && dNear < gap -> "gap"
                else -> "tail"
            }
        }

        // Vật từ bên hông sắp vào đường đi: xe cắt đầu, người / xe băng ngang
        cutInLeft = false
        if (vEgo >= CUTIN_MIN_SPEED) {
            var cut: Detection? = null
            var cutD = Float.MAX_VALUE
            var cutLv = 0
            var cutLeft = false
            for (d in objs) {
                if (d.id < 0 || d === nearDet) continue
                val m = motion.get(d.id) ?: continue
                if (m.lateral.isNaN() || m.samples < 4) continue
                val big = d.cls == 2 || d.cls == 5 || d.cls == 7
                if (m.dist > (if (big) SIDE_CAR_M else SIDE_RANGE_M)) continue
                val left0 = m.side < 0f
                val toward = (if (left0) m.lateral else -m.lateral) - 1.5f * m.lateralErr     // trừ sai số đo: chắc chắn đang vào mới tính
                if (toward < CUTIN_LAT_MS) continue
                val wide = cam.wide(d.x1, d.x2, (d.y1 + d.y2) / 2f) * m.dist
                val gapM = abs(m.side) - HALF_CAR                 // còn cách dải xe mình bao nhiêu mét theo chiều ngang
                if (gapM < -0.2f) continue                               // đã nằm trong dải: luật ở trên xử lý
                val tIn = max(0f, gapM) / toward - lagS
                val cl = m.closing - 0.5f * m.closingErr
                val dHit = max(0.1f, m.dist - BUMPER_M - max(0f, cl) * lagS)
                if (big && cl > vEgo + 3f) continue                     // ô tô ngược chiều ở làn bên
                val ttc = if (cl > MIN_CLOSING) dHit / cl else Float.MAX_VALUE
                val tOut = (abs(m.side) + wide + HALF_CAR) / toward - lagS
                val danger = min(dangerTtc(max(0f, cl), rain) + 0.4f, SIDE_TTC)
                val lv = when {
                    // tới nơi đúng lúc vật còn ở trước mũi xe
                    ttc < danger && ttc > tIn - 0.3f && ttc < tOut + 0.3f -> 2
                    // xe cùng chiều chen vào sát mũi xe
                    m.dist < CUTIN_DANGER_M && tIn < CUTIN_T_S && cl > -1f && toward * CUTIN_T_S > gapM + 0.3f -> 2
                    ttc < danger + 1f && ttc > tIn - 0.3f && ttc < tOut + 0.3f -> 1
                    m.dist < CUTIN_RANGE_M && tIn < CUTIN_T_S && cl > -1f && toward * CUTIN_T_S > gapM + 0.3f -> 1
                    else -> 0
                }
                if (newDets) m.into = if (lv > 0) m.into + 1 else 0
                if (m.into < 2) continue                                // hai lần quét liền cùng thấy đang vào mới tính
                if (lv > cutLv || lv == cutLv && lv > 0 && m.dist < cutD) { cut = d; cutD = m.dist; cutLv = lv; cutLeft = left0 }
            }
            if (cut != null && cutLv > level) {
                level = cutLv
                riskKind = "cutin"
                riskReason = "xe cắt đầu " + (if (cutLeft) "bên trái" else "bên phải")
                riskDist = cutD
                riskCls = cut.cls
                riskBox = cut
                cutInLeft = cutLeft
                nearDet = cut
            }
        }

        // Đèn đỏ phía trước mà xe mình chưa giảm tốc: nhắc vàng. Phải thấy đỏ 3 lần quét liền, và chỉ nhắc khi muốn dừng
        // trước đèn đã cần phanh rõ rệt (đang trôi chậm tới đèn thì im)
        if (newDets) redScans = if (sign != null && sign.cls == 9 && sign.light == 1 && sign.fresh) redScans + 1 else if (sign == null || sign.light > 1) 0 else redScans
        if (level == 0 && redScans >= 3 && sign != null && vEgo > 7f && egoBrake < 0.8f) {
            val far = cam.f * LIGHT_TALL / max(1f, sign.y2 - sign.y1) - vEgo * lagS - STOP_GAP_M
            if (vEgo * vEgo / (2f * max(1f, far)) > RED_BRAKE) {
                level = 1; riskKind = "red"; riskReason = "đèn đỏ phía trước"; riskCls = 9
            }
        }

        // Xe trước đã chạy: xe mình đứng yên sau một xe gần (< 15 m) hơn 3 s, xe đó lùi xa dần thêm hơn 3 m liên tục 1 s
        // và model thấy nó đang chạy (> 1 m/s). Khoảng cách nhảy vọt (> 1,5 m trong một khung: mất xe / đổi sang xe khác,
        // ví dụ xe máy chen giữa rồi chạy đi lúc đèn đỏ) thì lấy mốc mới, không tính là xe trước đã chạy.
        if (warnSpeedKmh < 3f) {
            if (hasLead && lx < 15f) {
                val vLead = o[LEAD + 2]
                if (stopSince < 0L) { stopSince = ptsUs; stopLeadD = lx; lastLeadD = lx; growSince = -1L; movedFired = false }
                else if (abs(lx - lastLeadD) > 1.5f) { stopLeadD = lx; growSince = -1L }
                else if (!movedFired) {
                    if (lx - stopLeadD > 3f && vLead > 1f) {
                        if (growSince < 0L) growSince = ptsUs
                        if (ptsUs - stopSince > 3_000_000L && ptsUs - growSince > 1_000_000L) { leadMovedFlag = true; movedFired = true }
                    } else {
                        growSince = -1L
                        stopLeadD = minOf(stopLeadD, lx)
                    }
                }
                lastLeadD = lx
            } else lastLeadD = -100f          // mất xe trước: lần thấy lại sẽ lấy mốc mới
        } else stopSince = -1L

        // Hộp YOLO: chỉ đối tượng trong dải đường phía trước được tô màu trạng thái; xung quanh viền xanh dương mờ.
        // Vật cản gần nhất theo mức cảnh báo; các vật khác trong dải vàng nếu gần hơn khoảng cách an toàn, còn lại xanh lá.
        val safeGap = modeGap(roadMode, warnSpeedKmh).takeIf { it > 0f }
            ?: max(WARN_MIN_DIST, vEgo * (if (roadMode == MODE_RAIN) HEADWAY_RAIN_S else WARN_HEADWAY_S))
        fun stateColor(d: Detection): Int {
            if (d === nearDet) return when (level) { 2 -> DANGER_C; 1 -> CAUTION_C; else -> SAFE_C }
            val gd = if (d === leadDet) lx else objDist(cam, d)
            return if (vEgo >= WARN_MIN_SPEED && gd < safeGap) CAUTION_C else SAFE_C
        }
        // Số hiện ra là vật gần nhất trên đường đi, đúng vật mà cảnh báo đang xét. Trước đây chỉ lấy xe dẫn đầu của comma.ai,
        // nên tắt comma.ai là số luôn "--" dù YOLOX vẫn thấy xe phía trước.
        val trust = !solo || steady || level > 0
        val shown = (if (trust) riskDist else boxNear).takeIf { !it.isNaN() && it < 200f } ?: Float.NaN
        val seen = if (trust) nearDet else boxDet
        val what = when {
            shown.isNaN() -> "KHOẢNG CÁCH"
            seen != null -> if (seen.cls == 0) "NGƯỜI / XE MÁY" else clsName(seen.cls).uppercase()
            else -> "XE PHÍA TRƯỚC"
        }
        leadM = shown; leadWhat = what; leadLevel = level
        // Đèn: 91 đỏ, 92 vàng, 93 xanh, 9 chưa rõ màu. Vừa đọc được màu thì không quay về "chưa rõ" khi một lần quét bị mờ
        if (sign != null && (sign.cls != 9 || sign.light > 0 || seenSign() !in 91..93)) {
            seenCls = if (sign.cls == 9 && sign.light > 0) 90 + sign.light else sign.cls
            seenAt = SystemClock.elapsedRealtime()
        }

        // Chỉ khoanh MỘT vật: gần nhất trên đường đi phía trước (hoặc xe dẫn đầu). Cảnh báo vẫn tính mọi vật,
        // chỉ bớt hộp cho đỡ rối mắt (nhiệt không đổi: YOLO vẫn quét cả khung như cũ)
        val one = if (riskKind == "red") sign else nearDet ?: leadDet
        last = Labels(w, k, cam.scale, hoodFrac, hoodYd, imgH * cam.scale, alertFrame, animSec, roadMode, gpsState, camState, level, shown, what,
            modeGap(roadMode, warnSpeedKmh), signLimit, perfText, perfHot, one, if (one == null) 0 else if (one === sign) CAUTION_C else stateColor(one))
        if (labels) drawLabels(canvas)
        return level
    }

    // Kết quả khung vừa tính, để vẽ chữ sau hoặc vẽ hai kiểu: màn điện thoại (chữ do Drive.kt lo) và ảnh gửi sang box / ảnh cảnh báo
    private class Labels(val w: Int, val k: Float, val scale: Float, val hoodFrac: Float, val hoodYd: Float, val frameBot: Float, val alertFrame: Int, val animSec: Float,
                         val roadMode: Int, val gpsState: Int, val camState: Int, val level: Int, val shown: Float, val what: String,
                         val gap: Float, val signLimit: Int, val perfText: String, val perfHot: Boolean, val one: Detection?, val oneColor: Int)
    private var last: Labels? = null

    // Biển STOP (11) hoặc đèn giao thông (9 chưa rõ màu, 91 đỏ, 92 vàng, 93 xanh) vừa thấy trong vài giây qua, -1 nếu không có
    fun seenSign(): Int = if (seenCls >= 0 && SystemClock.elapsedRealtime() - seenAt < (if (seenCls in 91..93) LIGHT_MS else SEEN_MS)) seenCls else -1

    // Màn điện thoại: khung khoanh vật nguy hiểm, chỉ hiện khi đang cảnh báo, thu từ ngoài vào có nhún
    private var markSince = 0L
    private var markHeld: Detection? = null
    private val markLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    fun drawMark(canvas: Canvas) {
        val v = last ?: return
        if (v.alertFrame <= 0) { markSince = 0L; markHeld = null; return }
        val now = SystemClock.elapsedRealtime()
        if (markSince == 0L) markSince = now
        v.one?.let { markHeld = it }
        val d = markHeld ?: return
        if (reflect) return
        val t = (now - markSince) / 1000f
        val x = (t / 0.38f).coerceIn(0f, 1f) - 1f
        val back = 1f + 2.9f * x * x * x + 1.9f * x * x          // nảy quá một chút rồi về chỗ
        val g = (10f + (1f - back) * 66f) * v.k
        markLine.color = if (v.alertFrame >= 2) 0xFFD3112B.toInt() else 0xFFFFC400.toInt()
        markLine.alpha = (255 * (t / 0.15f).coerceIn(0f, 1f)).toInt()
        markLine.strokeWidth = 7f * v.k
        val rad = 14f * v.k + g / 3f
        canvas.drawRoundRect(RectF(d.x1 * v.scale - g, d.y1 * v.scale - g, d.x2 * v.scale + g, d.y2 * v.scale + g), rad, rad, markLine)
    }

    // Lớp chữ đầy đủ cho nơi chỉ nhận ảnh: ô LANE trên box và ảnh xem lại cảnh báo
    fun drawLabels(canvas: Canvas) {
        val v = last ?: return
        val w = v.w; val k = v.k; val hoodYd = v.hoodYd; val level = v.level; val shown = v.shown; val what = v.what; val signLimit = v.signLimit
        val hasNear = !shown.isNaN()
        // Vùng capo: tô tối + vạch mảnh để biết phần nào đang bị bỏ qua
        if (!reflect && v.hoodFrac > 0f) {
            canvas.drawRect(0f, hoodYd, w.toFloat(), v.frameBot, hoodFill)
            hoodLine.strokeWidth = 2f * k
            canvas.drawLine(0f, hoodYd, w.toFloat(), hoodYd, hoodLine)
        }
        if (!reflect && v.one != null) drawFocus(canvas, v.one, v.scale, k, true, v.oneColor)

        // Viền cảnh báo: mảnh, bao cả khung hình từ mép trên xuống vạch capo (vùng capo là vùng chết, không tính)
        drawAlertFrame(canvas, w, 0f, hoodYd, k, v.alertFrame, v.animSec)

        // ---- Dải trên cùng: trái = chế độ đường + GPS + CAMERA, giữa = khoảng cách vật phía trước ----
        drawTopShade(canvas, w, k)
        drawStatusBar(canvas, 236f * k, 50f * k, k, v.roadMode, v.gpsState, v.camState)

        // Giữa: khoảng cách số to; màu theo mức cảnh báo
        val midX = w / 2f
        val distColor = when (level) { 2 -> 0xFFFF5252.toInt(); 1 -> 0xFFFFC107.toInt(); else -> 0xFFFFFFFF.toInt() }
        label(canvas, what, midX, 74f * k, 26f * k, 0xFFF2F6F8.toInt(), Paint.Align.CENTER, medium)
        tBig.typeface = bold
        tBig.textAlign = Paint.Align.CENTER
        tBig.color = distColor
        tBig.textSize = 150f * k
        val num = if (hasNear) shown.roundToInt().toString() else "--"
        canvas.drawText(num, midX, 220f * k, tBig)
        val numW = tBig.measureText(num)
        if (hasNear) label(canvas, "m", midX + numW / 2f + 10f * k, 220f * k, 40f * k, 0xFFDDE4E8.toInt(), Paint.Align.LEFT, medium)
        // Cao tốc: nhắc khoảng cách tối thiểu đang áp dụng
        val g = v.gap
        if (g > 0f) label(canvas, "TỐI THIỂU ${g.roundToInt()} m", midX, 262f * k, 20f * k, 0xFFB8C4CC.toInt(), Paint.Align.CENTER, medium)

        // Biển giới hạn: chỗ cố định bên phải số khoảng cách (số đổi 1 -> 3 chữ số biển không nhảy).
        // Biển STOP / đèn camera vừa thấy: ngay dưới (vài giây)
        val limR = 72f * k
        val signX = midX + 250f * k
        if (signLimit > 0) drawLimitSign(canvas, signX, 160f * k, limR, signLimit)
        if (seenSign() >= 0) {
            drawSeenSign(canvas, signX, if (signLimit > 0) 160f * k + limR + 52f * k else 160f * k, 44f * k, seenCls, k)
        }
        // Hiệu năng máy: chữ trắng nhỏ có bóng, góc trái ngay trên vạch capo
        if (v.perfText.isNotEmpty()) {
            tSmall.setShadowLayer(4f * k, 0f, 0f, 0xCC000000.toInt())
            label(canvas, v.perfText, 24f * k, min(hoodYd, v.frameBot) - 12f * k, 24f * k,
                if (v.perfHot) 0xFFFF5252.toInt() else 0xFFFFFFFF.toInt(), Paint.Align.LEFT, medium)
            tSmall.clearShadowLayer()
        }
    }
}
