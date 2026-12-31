package dev.caraalink.link

/** 车机坐标到画布坐标的线性修正，按画布宽高归一化，换分辨率后依然有效。 */
data class TouchCalibration(val scaleX: Float = 1f, val offsetX: Float = 0f, val scaleY: Float = 1f, val offsetY: Float = 0f) {
    val isIdentity get() = this == IDENTITY

    fun apply(x: Float, y: Float): Pair<Float, Float> =
        (x * scaleX + offsetX).coerceIn(0f, 1f) to (y * scaleY + offsetY).coerceIn(0f, 1f)

    /** 先做 [first] 再做本修正，合成一步。 */
    fun after(first: TouchCalibration) = TouchCalibration(
        scaleX * first.scaleX, scaleX * first.offsetX + offsetX,
        scaleY * first.scaleY, scaleY * first.offsetY + offsetY,
    )

    companion object {
        val IDENTITY = TouchCalibration()

        /** 由两次点击求修正量。偏差离谱（点错了）时返回 null，不采用。 */
        fun fromTaps(target1: Pair<Float, Float>, tap1: Pair<Float, Float>, target2: Pair<Float, Float>, tap2: Pair<Float, Float>): TouchCalibration? {
            val dx = tap2.first - tap1.first
            val dy = tap2.second - tap1.second
            if (kotlin.math.abs(dx) < 0.1f || kotlin.math.abs(dy) < 0.1f) return null
            val sx = (target2.first - target1.first) / dx
            val sy = (target2.second - target1.second) / dy
            if (sx !in 0.5f..2f || sy !in 0.5f..2f) return null
            return TouchCalibration(sx, target1.first - tap1.first * sx, sy, target1.second - tap1.second * sy)
        }
    }
}

class PointerPos(val id: Int, val x: Float, val y: Float)

/** [action] 取值与 MotionEvent 的 ACTION_* 相同（不含下标）。 */
class PointerEvent(val action: Int, val index: Int, val points: List<PointerPos>)
