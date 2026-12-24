package com.kevin.evcarhud

import java.io.ByteArrayOutputStream
import kotlin.math.abs

// Phần nhận hình trực tiếp không dính tới Android, để chạy test được trên máy build:
//  - H264LowDelay  : sửa SPS cho bộ giải mã trả khung ngay, không giữ lại chờ sắp xếp
//  - RtpAssembler  : ghép gói RTP thành khung hình, biết gói nào bị mất
//  - LiveClock     : đổi mốc giờ RTP sang pts, đo hình đang tới trễ bao nhiêu so với lúc nhanh nhất
//  - BacklogGuard  : quyết định khi nào hình bị dồn quá lâu và phải xin lại luồng

private class BitReader(private val b: ByteArray) {
    var pos = 0
        private set
    fun bit(): Int {
        if (pos >= b.size * 8) throw IllegalStateException("hết dữ liệu")
        val v = (b[pos shr 3].toInt() shr (7 - (pos and 7))) and 1
        pos++
        return v
    }
    fun flag() = bit() == 1
    fun bits(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bit() }; return v }
    fun ue(): Int {
        var z = 0
        while (bit() == 0) if (++z > 31) throw IllegalStateException("exp-golomb hỏng")
        return ((1L shl z) - 1 + (if (z == 0) 0L else bits(z).toLong() and 0xFFFFFFFFL)).toInt()
    }
    fun se() { ue() }   // chỉ cần nhảy qua
}

private class BitWriter {
    private val o = ByteArrayOutputStream()
    private var cur = 0
    private var n = 0
    fun bit(v: Int) { cur = (cur shl 1) or (v and 1); if (++n == 8) { o.write(cur); cur = 0; n = 0 } }
    fun ue(v: Int) {
        val x = v + 1
        val len = 32 - Integer.numberOfLeadingZeros(x)
        repeat(len - 1) { bit(0) }
        for (i in len - 1 downTo 0) bit((x shr i) and 1)
    }
    fun finish(): ByteArray { bit(1); while (n != 0) bit(0); return o.toByteArray() }
}

// SPS không ghi rõ "luồng này không đảo thứ tự khung" thì bộ giải mã phần cứng thường giữ lại cho đầy bộ đệm tham chiếu
// rồi mới trả hình: ở 25 hình/s, giữ 4 khung là trễ 160 ms, giữ 16 khung là 640 ms. WebRTC cũng sửa SPS theo cách này.
// Chỉ đúng khi luồng không có khung B; thấy khung B thì NetStreamSource dùng lại SPS gốc.
object H264LowDelay {
    // Bỏ byte 03 chèn chống trùng mã bắt đầu
    private fun unescape(n: ByteArray, limit: Int = n.size): ByteArray {
        val o = ByteArrayOutputStream(limit)
        var z = 0
        for (i in 0 until limit) {
            val b = n[i].toInt() and 0xFF
            if (z >= 2 && b == 3) { z = 0; continue }
            o.write(b)
            z = if (b == 0) z + 1 else 0
        }
        return o.toByteArray()
    }

    private fun escape(r: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(r.size + 8)
        var z = 0
        for (x in r) {
            val b = x.toInt() and 0xFF
            if (z >= 2 && b <= 3) { o.write(3); z = 0 }
            o.write(b)
            z = if (b == 0) z + 1 else 0
        }
        return o.toByteArray()
    }

    private fun hrd(r: BitReader) {
        val cnt = r.ue() + 1
        r.bits(8)
        repeat(cnt) { r.ue(); r.ue(); r.bit() }
        r.bits(20)
    }

    // Trả SPS mới có max_num_reorder_frames = 0; đọc không được thì trả nguyên bản
    fun rewriteSps(nal: ByteArray): ByteArray = try { rewrite(nal) } catch (_: Throwable) { nal }

    private fun rewrite(nal: ByteArray): ByteArray {
        val raw = unescape(nal)
        val r = BitReader(raw)
        r.bits(8)
        val profile = r.bits(8)
        r.bits(16)
        r.ue()
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            val chroma = r.ue()
            if (chroma == 3) r.bit()
            r.ue(); r.ue(); r.bit()
            if (r.flag()) for (i in 0 until if (chroma != 3) 8 else 12) if (r.flag()) skipScaling(r, if (i < 6) 16 else 64)
        }
        r.ue()
        when (r.ue()) {
            0 -> r.ue()
            1 -> { r.bit(); r.se(); r.se(); repeat(r.ue()) { r.se() } }
        }
        val refs = r.ue()
        r.bit(); r.ue(); r.ue()
        if (!r.flag()) r.bit()
        r.bit()
        if (r.flag()) { r.ue(); r.ue(); r.ue(); r.ue() }
        val vuiAt = r.pos
        val w = BitWriter()
        fun copyTo(end: Int) { val c = BitReader(raw); repeat(end) { w.bit(c.bit()) } }
        if (r.flag()) {
            if (r.flag() && r.bits(8) == 255) r.bits(32)      // tỉ lệ điểm ảnh
            if (r.flag()) r.bit()                             // overscan
            if (r.flag()) { r.bits(4); if (r.flag()) r.bits(24) }
            if (r.flag()) { r.ue(); r.ue() }
            if (r.flag()) { r.bits(32); r.bits(32); r.bit() } // nhịp khung
            val nalHrd = r.flag(); if (nalHrd) hrd(r)
            val vclHrd = r.flag(); if (vclHrd) hrd(r)
            if (nalHrd || vclHrd) r.bit()
            r.bit()
            val at = r.pos
            if (r.flag()) {
                r.bit(); r.ue(); r.ue(); r.ue(); r.ue()
                if (r.ue() == 0 && r.ue() <= maxOf(refs, 1)) return nal   // camera đã ghi sẵn đúng
            }
            copyTo(at)
        } else {
            copyTo(vuiAt)
            w.bit(1)
            repeat(8) { w.bit(0) }   // VUI trống, chỉ có phần giới hạn bên dưới
        }
        w.bit(1)                     // bitstream_restriction_flag
        w.bit(1); w.ue(2); w.ue(1); w.ue(16); w.ue(16)
        w.ue(0)                      // max_num_reorder_frames
        w.ue(maxOf(refs, 1))         // max_dec_frame_buffering
        return escape(w.finish())
    }

    private fun skipScaling(r: BitReader, size: Int) {
        var last = 8
        var next = 8
        for (j in 0 until size) {
            if (next != 0) {
                val k = r.ue()
                val d = if (k % 2 == 0) -(k / 2) else (k + 1) / 2
                next = (last + d + 256) % 256
            }
            if (next != 0) last = next
        }
    }

    fun isBSlice(nal: ByteArray): Boolean = try {
        val t = nal[0].toInt() and 0x1F
        if (t != 1 && t != 2) false else {
            val r = BitReader(unescape(nal, minOf(nal.size, 24)))
            r.bits(8); r.ue()
            r.ue() % 5 == 1
        }
    } catch (_: Throwable) { false }
}

// Ghép RTP (H.264 RFC 6184, H.265 RFC 7798) thành khung Annex-B. Đủ khung là gọi onFrame ngay.
class RtpAssembler(
    private val h265: Boolean,
    private val payloadType: Int,
    lowDelay: Boolean,
    private val onFrame: (data: ByteArray, key: Boolean, rtpTs: Long) -> Unit
) {
    var lowDelay = lowDelay && !h265
        private set
    var lost = 0L            // số gói RTP bị mất
        private set
    var vps: ByteArray? = null
        private set
    private var rawSps: ByteArray? = null
    val sps: ByteArray? get() = rawSps?.let { if (lowDelay) H264LowDelay.rewriteSps(it) else it }
    var pps: ByteArray? = null
        private set

    private val au = ByteArrayOutputStream(512 * 1024)
    private var auTs = -1L
    private var auKey = false
    private var auPicture = false
    private val fu = ByteArrayOutputStream(512 * 1024)
    private var fuOn = false
    private var nextSeq = -1
    private var oldRun = 0
    private val start = byteArrayOf(0, 0, 0, 1)

    // VPS/SPS/PPS lấy từ SDP
    fun parameter(n: ByteArray) { if (n.isNotEmpty()) keep(n) }

    private fun type(n: ByteArray) = if (h265) (n[0].toInt() shr 1) and 0x3F else n[0].toInt() and 0x1F

    private fun keep(n: ByteArray) {
        val t = type(n)
        if (h265) when (t) { 32 -> vps = n; 33 -> rawSps = n; 34 -> pps = n }
        else when (t) { 7 -> rawSps = n; 8 -> pps = n }
    }

    private fun onNal(n: ByteArray) {
        if (n.isEmpty()) return
        val t = type(n)
        keep(n)
        var data = n
        if (h265) {
            if (t in 16..21) auKey = true
            if (t < 32) auPicture = true
        } else {
            if (t == 5) auKey = true
            if (t in 1..5) auPicture = true
            if (lowDelay && t == 7) data = H264LowDelay.rewriteSps(n)
            if (lowDelay && H264LowDelay.isBSlice(n)) lowDelay = false
        }
        au.write(start); au.write(data)
    }

    fun packet(p: ByteArray, len: Int) {
        if (len < 12) return
        val b0 = p[0].toInt() and 0xFF
        if (b0 shr 6 != 2) return
        if ((p[1].toInt() and 0x7F) != payloadType) return
        val marker = (p[1].toInt() and 0x80) != 0
        val seq = u16(p, 2)
        if (nextSeq >= 0 && seq != nextSeq) {
            val gap = (seq - nextSeq) and 0xFFFF
            if (gap >= 0x8000 && ++oldRun < 20) return    // gói cũ tới muộn / lặp lại
            if (gap < 0x8000) lost += gap
            fuOn = false                                 // mảnh đang ghép bị thủng: bỏ, không ghép bừa
        }
        oldRun = 0
        nextSeq = (seq + 1) and 0xFFFF
        val ts = ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or
                ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF)
        var off = 12 + 4 * (b0 and 0x0F)
        if ((b0 and 0x10) != 0) {
            if (off + 4 > len) return
            off += 4 + 4 * u16(p, off + 2)
        }
        var end = len
        if ((b0 and 0x20) != 0) end -= p[len - 1].toInt() and 0xFF
        if (off >= end) return

        if (auTs >= 0 && ts != auTs) { flush(); fuOn = false }   // đổi mốc giờ = sang khung mới
        auTs = ts
        if (h265) depay265(p, off, end) else depay264(p, off, end)
        if (marker) flush()
    }

    // Chỉ có SPS/PPS mà chưa có hình thì giữ lại để đi chung với khung khoá ngay sau đó
    private fun flush() {
        if (!auPicture) return
        val data = au.toByteArray()
        val key = auKey
        au.reset(); auKey = false; auPicture = false
        onFrame(data, key, auTs)
    }

    private fun u16(p: ByteArray, i: Int) = ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)

    private fun aggregate(p: ByteArray, from: Int, end: Int) {
        var i = from
        while (i + 2 <= end) {
            val n = u16(p, i)
            i += 2
            if (n <= 0 || i + n > end) break
            onNal(p.copyOfRange(i, i + n)); i += n
        }
    }

    private fun depay264(p: ByteArray, off: Int, end: Int) {
        when (p[off].toInt() and 0x1F) {
            in 1..23 -> onNal(p.copyOfRange(off, end))
            24 -> aggregate(p, off + 1, end)   // STAP-A
            28 -> {                            // FU-A
                if (off + 2 > end) return
                val h = p[off + 1].toInt()
                if (h and 0x80 != 0) {
                    fu.reset(); fuOn = true
                    fu.write((p[off].toInt() and 0xE0) or (h and 0x1F))
                }
                if (!fuOn) return
                fu.write(p, off + 2, end - off - 2)
                if (h and 0x40 != 0) { fuOn = false; onNal(fu.toByteArray()) }
            }
        }
    }

    private fun depay265(p: ByteArray, off: Int, end: Int) {
        if (off + 2 > end) return
        when ((p[off].toInt() shr 1) and 0x3F) {
            48 -> aggregate(p, off + 2, end)   // AP
            49 -> {                            // FU
                if (off + 3 > end) return
                val h = p[off + 2].toInt()
                if (h and 0x80 != 0) {
                    fu.reset(); fuOn = true
                    fu.write((p[off].toInt() and 0x81) or ((h and 0x3F) shl 1))
                    fu.write(p[off + 1].toInt())
                }
                if (!fuOn) return
                fu.write(p, off + 3, end - off - 3)
                if (h and 0x40 != 0) { fuOn = false; onNal(fu.toByteArray()) }
            }
            else -> onNal(p.copyOfRange(off, end))
        }
    }
}

// pts liên tục kể cả khi xin lại luồng (Runner chia nhịp AI theo pts nên pts không được nhảy lùi).
// lagUs: khung này tới trễ hơn bao nhiêu so với lúc đường truyền thông nhất. Camera không gửi giờ thật khớp với điện thoại
// nên đây là phần trễ DỒN THÊM, không gồm độ trễ cố định bên trong camera.
class LiveClock {
    var ptsUs = 0L
        private set
    var lagUs = 0L
        private set
    private var lastTs = -1L
    private var lastNow = 0L
    private var base = Long.MAX_VALUE

    // Xin lại luồng: mốc giờ RTP mới không liên quan mốc cũ
    fun restart() { lastTs = -1L; base = Long.MAX_VALUE }

    fun frame(rtpTs: Long, nowUs: Long) {
        val gone = if (lastNow == 0L) 0L else maxOf(nowUs - lastNow, 1L)
        if (lastTs < 0) ptsUs += gone
        else {
            val d = (rtpTs - lastTs).toInt() * 1000L / 90L    // toInt: tự đúng khi bộ đếm 32 bit tràn
            if (d == 0L || d < -1_000_000L || abs(d - gone) > 6_000_000L) {
                ptsUs += gone                                 // camera đặt sai mốc giờ: theo giờ nhận
                if (d != 0L) base = Long.MAX_VALUE
            } else ptsUs += d
        }
        lastTs = rtpTs
        lastNow = nowUs
        val off = nowUs - ptsUs
        // Mốc tốt nhất nhích dần 0,2 ms mỗi giây: đồng hồ camera chạy lệch một chút không bị tưởng là hình dồn
        base = if (base == Long.MAX_VALUE) off else minOf(base + gone / 5000L, off)
        lagUs = off - base
    }
}

// Hình dồn quá 0,4 s liền 2 giây: chỗ dồn nằm bên camera (điện thoại đã đọc hết), chỉ xin lại luồng mới hết.
// Xin lại hai lần liền mà vẫn trễ thì thôi, tránh hình cứ bị ngắt.
class BacklogGuard(private val limitUs: Long = 400_000L, private val holdMs: Long = 2_000L) {
    private var since = -1L
    private var last = -1L
    private var useless = 0

    fun shouldRestart(lagUs: Long, nowMs: Long): Boolean {
        if (lagUs < limitUs) { since = -1L; return false }
        if (since < 0) since = nowMs
        if (nowMs - since < holdMs || useless >= 2) return false
        if (last >= 0 && nowMs - last < 20_000L) return false
        useless = if (last >= 0 && nowMs - last < 60_000L) useless + 1 else 0
        last = nowMs
        since = -1L
        return true
    }
}
