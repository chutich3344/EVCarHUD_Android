package com.kevin.evcarhud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Phần nhận hình trực tiếp từ camera hành trình: ghép RTP, SPS trễ thấp, đo hình dồn
class LiveVideoTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun rtp(seq: Int, ts: Long, marker: Boolean, vararg body: Int): ByteArray {
        val h = byteArrayOf(0x80.toByte(), (96 or if (marker) 0x80 else 0).toByte(), (seq shr 8).toByte(), seq.toByte(),
            (ts shr 24).toByte(), (ts shr 16).toByte(), (ts shr 8).toByte(), ts.toByte(), 0, 0, 0, 1)
        return h + ByteArray(body.size) { body[it].toByte() }
    }

    private class Got(val data: ByteArray, val key: Boolean, val ts: Long)
    private val got = ArrayList<Got>()
    private fun assembler() = RtpAssembler(false, 96, true) { d, k, t -> got.add(Got(d, k, t)) }
    private fun RtpAssembler.send(p: ByteArray) = packet(p, p.size)

    @Test fun frameIsReleasedOnMarkerWithoutWaitingForTheNextOne() {
        val a = assembler()
        a.send(rtp(65535, 1000, false, 0x7C, 0x85, 1, 2))   // FU-A đầu, khung khoá
        assertTrue(got.isEmpty())
        a.send(rtp(0, 1000, true, 0x7C, 0x45, 3))           // FU-A cuối, số thứ tự tràn 65535 -> 0
        assertEquals(1, got.size)
        assertTrue(got[0].key)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), got[0].data)
        assertEquals(0L, a.lost)
    }

    @Test fun parameterSetsTravelWithTheKeyFrame() {
        val a = assembler()
        a.send(rtp(1, 1000, true, 0x68, 9))                 // PPS có marker riêng
        assertTrue(got.isEmpty())
        a.send(rtp(2, 1000, true, 0x65, 7))
        assertEquals(1, got.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x68, 9, 0, 0, 0, 1, 0x65, 7), got[0].data)
    }

    @Test fun lostFragmentIsNotGluedTogether() {
        val a = assembler()
        a.send(rtp(1, 1000, false, 0x7C, 0x81, 1))
        a.send(rtp(3, 1000, true, 0x7C, 0x41, 3))           // mất gói số 2
        assertTrue(got.isEmpty())
        assertEquals(1L, a.lost)
        a.send(rtp(4, 4600, true, 0x61, 5))
        a.send(rtp(4, 4600, true, 0x61, 5))                 // gói lặp
        assertEquals(1, got.size)
        assertEquals(1L, a.lost)
    }

    // SPS H.264 Main 640x360, 3 khung tham chiếu, không có VUI: bộ giải mã không biết là được trả khung ngay
    private val noVui = hex("674d401ed900a02ff950")
    // SPS x264 High có khung B, có VUI ghi phải sắp xếp lại
    private val reorder = hex("6764001eacd940a02ff97011000003000100000300320f162d96")
    // SPS x264 không khung B, đã ghi sẵn không sắp xếp lại
    private val already = hex("674d401ed900a02ff97011000003000100000300320f162e48")

    @Test fun spsTellsDecoderNotToHoldFrames() {
        for (sps in listOf(noVui, reorder)) {
            val fixed = H264LowDelay.rewriteSps(sps)
            assertFalse(fixed.contentEquals(sps))
            assertArrayEquals("sửa lần hai không đổi gì nữa", fixed, H264LowDelay.rewriteSps(fixed))
        }
        assertArrayEquals(already, H264LowDelay.rewriteSps(already))
        val broken = byteArrayOf(0x67, 0x4D)
        assertArrayEquals(broken, H264LowDelay.rewriteSps(broken))
    }

    @Test fun bFramesKeepTheOriginalSps() {
        val a = assembler()
        a.parameter(noVui)
        assertFalse(a.sps!!.contentEquals(noVui))
        a.send(rtp(1, 1000, true, 0x61, 0xE0))              // first_mb=0, slice_type=5 (P)
        assertTrue(H264LowDelay.isBSlice(byteArrayOf(0x01, 0x9F.toByte())))    // first_mb=0, slice_type=6 (B)
        assertFalse(H264LowDelay.isBSlice(byteArrayOf(0x61, 0x9A.toByte())))   // slice_type=5 (P)
        a.send(rtp(2, 4600, true, 0x01, 0x9F))
        assertFalse(a.lowDelay)
        assertArrayEquals(noVui, a.sps)
    }

    @Test fun clockMeasuresOnlyTheExtraDelay() {
        val c = LiveClock()
        var now = 1_000_000L
        var ts = 0xFFFFF000L                                // sắp tràn 32 bit
        repeat(50) { c.frame(ts, now); now += 40_000; ts = (ts + 3600) and 0xFFFFFFFFL }
        assertTrue("${c.lagUs}", c.lagUs in 0..1000)
        val p = c.ptsUs
        now += 600_000                                      // Wi-Fi nghẽn 0,6 giây, camera không bỏ khung nào
        c.frame(ts, now)
        assertEquals(p + 40_000, c.ptsUs)
        assertTrue("${c.lagUs}", c.lagUs in 595_000..600_000)
    }

    @Test fun ptsNeverStallsAcrossRestartOrBadTimestamps() {
        val c = LiveClock()
        c.frame(900_000, 1_000_000)
        c.frame(903_600, 1_040_000)
        val p = c.ptsUs
        c.restart()
        c.frame(5, 2_040_000)                               // luồng mới, mốc giờ mới
        assertEquals(p + 1_000_000, c.ptsUs)
        assertEquals(0L, c.lagUs)
        c.frame(5, 2_080_000)                               // camera không tăng mốc giờ
        assertEquals(p + 1_040_000, c.ptsUs)
    }

    // Đồng hồ camera chậm hơn điện thoại 100 phần triệu, chạy 3 tiếng: không được tưởng là hình dồn
    @Test fun clockDriftIsNotBacklog() {
        val c = LiveClock()
        var worst = 0L
        for (i in 0 until 270_000L) {
            c.frame((i * 3600) and 0xFFFFFFFFL, 1_000_000 + i * 40_004)
            worst = maxOf(worst, c.lagUs)
        }
        assertTrue("$worst", worst < 5_000)
    }

    @Test fun backlogRestartsTheStreamButGivesUpWhenItDoesNotHelp() {
        val g = BacklogGuard()
        assertFalse(g.shouldRestart(300_000, 0))
        assertFalse(g.shouldRestart(500_000, 1_000))
        assertFalse("chỉ nghẽn thoáng qua", g.shouldRestart(100_000, 2_500))
        var n = 0
        for (t in 3_000L..300_000L step 40) if (g.shouldRestart(500_000, t)) n++
        assertEquals(3, n)
    }
}
