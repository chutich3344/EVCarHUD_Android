package com.kevin.evcarhud

import kotlin.math.abs
import kotlin.math.sqrt

// Chuyển động của từng vật, tính từ nhiều lần đo trong khoảng 0,9 giây gần nhất (đường thẳng khớp nhất), không phụ thuộc
// số hình/giây của camera. Bản cũ giữ 16 khung cuối: camera 60 hình/giây chỉ còn 0,26 giây lịch sử nên tốc độ áp sát luôn bằng 0.
class Motion {
    class Track {
        internal val t = LongArray(N); internal val d = FloatArray(N); internal val y = FloatArray(N)
        internal var into = 0                     // số lần quét liền thấy vật đang vào đường đi
        internal var n = 0; internal var head = 0; internal var seen = 0L
        var closing = Float.NaN; internal set     // m/s, dương = đang lại gần
        var closingErr = Float.NaN; internal set  // sai số của số trên (m/s)
        var lateral = Float.NaN; internal set     // m/s so với đường đi của mình, dương = sang phải
        var lateralErr = Float.NaN; internal set
        var dist = Float.NaN; internal set        // m, đã làm mượt
        var side = Float.NaN; internal set        // m, mép gần nhất lệch ngang so với đường đi của mình
        val samples get() = n
    }

    private val tracks = HashMap<Int, Track>()
    fun reset() = tracks.clear()
    fun get(id: Int): Track? = tracks[id]

    // Thêm một lần đo: d = khoảng cách (m), y = lệch ngang so với đường đi (m)
    fun put(id: Int, us: Long, d: Float, y: Float): Track {
        val k = tracks.getOrPut(id) { Track() }
        val last = (k.head + N - 1) % N
        // Nhảy xa bất thường = vật khác hoặc video tua lại: bỏ lịch sử
        if (k.n > 0 && (us < k.t[last] || us - k.t[last] > GAP_US || abs(d - k.d[last]) > 3f + 0.25f * k.d[last])) { k.n = 0; k.head = 0 }
        k.t[k.head] = us; k.d[k.head] = d; k.y[k.head] = y
        k.head = (k.head + 1) % N
        if (k.n < N) k.n++
        k.seen = us
        fit(k, us)
        return k
    }

    fun prune(us: Long) { tracks.values.removeAll { us - it.seen > GAP_US || us < it.seen } }

    private fun fit(k: Track, now: Long) {
        var n = 0; var st = 0.0; var sd = 0.0; var sy = 0.0; var oldest = 0L
        for (i in 0 until k.n) { val age = now - k.t[i]; if (age > WIN_US) continue; n++; val t = -age / 1e6; st += t; sd += k.d[i]; sy += k.y[i]; if (age > oldest) oldest = age }
        if (n < 3 || oldest < MIN_SPAN_US) {
            k.closing = Float.NaN; k.lateral = Float.NaN; k.closingErr = Float.NaN; k.lateralErr = Float.NaN
            k.dist = (sd / n).toFloat(); k.side = (sy / n).toFloat()
            return
        }
        val mt = st / n; val md = sd / n; val my = sy / n
        var tt = 0.0; var td = 0.0; var ty = 0.0
        for (i in 0 until k.n) { val age = now - k.t[i]; if (age > WIN_US) continue; val t = -age / 1e6 - mt; tt += t * t; td += t * (k.d[i] - md); ty += t * (k.y[i] - my) }
        val s = td / tt; val v = ty / tt
        k.closing = (-s).toFloat(); k.lateral = v.toFloat()
        k.dist = (md - s * mt).toFloat(); k.side = (my - v * mt).toFloat()
        var e = 0.0; var ey = 0.0
        for (i in 0 until k.n) { val age = now - k.t[i]; if (age > WIN_US) continue; val t = -age / 1e6 - mt; val r = k.d[i] - md - s * t; e += r * r; val q = k.y[i] - my - v * t; ey += q * q }
        k.closingErr = sqrt(e / (n - 2) / tt).toFloat(); k.lateralErr = sqrt(ey / (n - 2) / tt).toFloat()
    }

    private companion object {
        const val N = 24
        const val WIN_US = 900_000L
        const val MIN_SPAN_US = 240_000L
        const val GAP_US = 700_000L
    }
}
