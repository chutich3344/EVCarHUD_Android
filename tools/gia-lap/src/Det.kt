// Bản rút gọn các kiểu trong Detector.kt (file thật cần Android và ONNX Runtime). Sửa Detection ở Detector.kt thì sửa cả ở đây.
package com.kevin.evcarhud
class Detection(
    val cls: Int, val score: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float,
    val id: Int = -1, val vx: Float = 0f, val vy: Float = 0f,
    val fresh: Boolean = true,      // false: lần quét vừa rồi không thấy, đang giữ vị trí cũ
    val cut: Boolean = false,       // hộp bị mép vùng quét cắt mất một phần: bề ngang không còn đúng
    val light: Int = 0              // màu đèn giao thông: 0 chưa rõ, 1 đỏ, 2 vàng, 3 xanh
)
const val SIGN_BASE = 100
fun isSpeedSign(c: Int) = c > SIGN_BASE && c <= SIGN_BASE + 130
fun clsName(c: Int) = "x$c"
