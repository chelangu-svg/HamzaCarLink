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

/**
 * 把车机一条条“某触点按下/移动/抬起”拼成 Android 的多指事件。
 * 单点模式下所有触点编号都当作同一根手指。
 */
class PointerTracker(private val multiTouch: Boolean) {
    private val down = LinkedHashMap<Int, PointerPos>()

    fun onTouch(action: Int, x: Float, y: Float, slot: Int): PointerEvent? {
        val id = if (multiTouch) slot.coerceIn(0, 9) else 0
        val pos = PointerPos(id, x, y)
        when (action) {
            DOWN -> {
                val repeat = id in down
                down[id] = pos
                // 漏掉抬起又来一次按下：单指时重新开始，多指时当作移动。
                if (repeat && down.size > 1) return event(MOVE, id)
                return event(if (down.size == 1) DOWN else POINTER_DOWN, id)
            }
            MOVE -> {
                if (id !in down) return null
                down[id] = pos
                return event(MOVE, id)
            }
            UP -> {
                if (id !in down) return null
                down[id] = pos
                val e = event(if (down.size == 1) UP else POINTER_UP, id)
                down.remove(id)
                return e
            }
        }
        return null
    }

    fun reset() = down.clear()

    private fun event(action: Int, id: Int): PointerEvent {
        val points = down.values.toList()
        return PointerEvent(action, if (action == MOVE) 0 else points.indexOfFirst { it.id == id }, points)
    }

    private companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
    }
}
