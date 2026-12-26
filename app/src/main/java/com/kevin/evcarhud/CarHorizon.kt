package com.kevin.evcarhud

import kotlin.math.abs

// Ước lượng chân trời từ các ô tô trong hình, dùng được cả khi xe đang đỗ.
// Nóc ô tô cao khoảng 1,58 m, camera cao camH: vạch chân trời cắt thân xe ở đúng tỉ lệ camH / 1,58 tính từ bánh xe, dù xe gần hay xa.
// Chỉ là bước đầu cho khỏi lệch nhiều. Xe chạy thẳng thì phép đo bằng hướng chuyển động chỉnh tiếp cho chính xác.
class CarHorizon {
    class Guess(val row: Float, val cars: Int)
    private class One { var v = 0f; var n = 0 }
    private val cars = HashMap<Int, One>()

    @Synchronized fun reset() = cars.clear()

    // Hàng chân trời (pixel ảnh gốc), null khi chưa đủ mẫu. hood: mép trên vùng capo.
    @Synchronized fun feed(dets: List<Detection>, w: Int, h: Int, hood: Float, camH: Float): Guess? {
        for (d in dets) {
            val bw = d.x2 - d.x1; val bh = d.y2 - d.y1
            if (d.cls != 2 || d.id < 0 || !d.fresh || d.cut || d.score < 0.5f) continue
            if (bh < 0.06f * h || d.y1 < 2f || d.y2 > minOf(hood, h.toFloat()) - 2f || bw / bh !in 0.7f..2.8f) continue
            if (abs((d.x1 + d.x2) / 2f - w / 2f) > 0.3f * w) continue      // gần mép ống kính rộng thì hình cong nhiều
            val row = d.y2 - camH / CAR_H * bh
            val o = cars.getOrPut(d.id) { One() }
            o.v += (row - o.v) / minOf(++o.n, 20)
        }
        val ok = cars.values.filter { it.n >= 8 }
        if (ok.sumOf { it.n } < 24) return null
        val s = ok.map { it.v }.sorted()
        val mid = if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2f
        reset()
        return Guess(mid, s.size)
    }

    private companion object { const val CAR_H = 1.58f }
}
