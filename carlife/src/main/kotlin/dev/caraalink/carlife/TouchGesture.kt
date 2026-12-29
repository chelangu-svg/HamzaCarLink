/*
 * CarLife 4.1 本机接入（车机侧角色）。
 * 协议事实与状态机移植自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

data class TouchPoint(val id: Int, val x: Int, val y: Int)

enum class TouchAction { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

/**
 * 把一组触点变成控制通道消息。单指按下、移动、抬起各有自己的消息号；第二根手指落下后
 * 整个手势改用复合消息，协议最多带两个点。
 */
class TouchGesture {
    private var active = false
    private var compound = false
    private var last = 0 to 0
    private var primaryId = 0
    private var secondary: TouchPoint? = null

    /** [points] 是事件发生时仍按着的全部触点（抬起事件包含正在抬起的那个），[index] 是触发者的下标。 */
    fun accept(action: TouchAction, points: List<TouchPoint>, index: Int, width: Int, height: Int): List<Frame> {
        if (action == TouchAction.CANCEL || width < 2 || height < 2 || points.isEmpty()) return release()
        val pts = points.map { it.copy(x = it.x.coerceIn(0, width - 1), y = it.y.coerceIn(0, height - 1)) }
        val changed = pts.getOrNull(index)
        if (action == TouchAction.DOWN) {
            val out = release().toMutableList()
            active = true
            primaryId = pts[0].id
            last = pts[0].x to pts[0].y
            out += single(Msg.TOUCH_DOWN)
            return out
        }
        if (!active) return emptyList()
        val primary = pts.firstOrNull { it.id == primaryId }
        return when (action) {
            TouchAction.POINTER_DOWN -> {
                if (secondary != null || primary == null || changed == null || changed.id == primaryId) return emptyList()
                last = primary.x to primary.y
                secondary = changed
                compound = true
                listOf(compound(POINTER_DOWN or SECOND, changed))
            }
            TouchAction.MOVE -> {
                if (primary == null) return emptyList()
                last = primary.x to primary.y
                if (!compound) return listOf(single(Msg.TOUCH_MOVE))
                secondary = secondary?.let { s -> pts.firstOrNull { it.id == s.id } ?: s }
                listOf(compound(MOVE, secondary))
            }
            TouchAction.POINTER_UP -> {
                val second = secondary?.let { s -> pts.firstOrNull { it.id == s.id } ?: s } ?: return emptyList()
                if (primary == null || changed == null) return emptyList()
                last = primary.x to primary.y
                when (changed.id) {
                    second.id -> {
                        secondary = null
                        listOf(compound(POINTER_UP or SECOND, second))
                    }
                    primaryId -> {
                        // 对端只跟踪 0 号触点，剩下的手指要先收尾再以主触点的身份重新按下。
                        val out = mutableListOf(compound(POINTER_UP, second))
                        primaryId = second.id
                        secondary = null
                        last = second.x to second.y
                        out += compound(UP, null)
                        out += compound(DOWN, null)
                        out
                    }
                    else -> emptyList()
                }
            }
            TouchAction.UP -> {
                if (primary != null) last = primary.x to primary.y
                if (compound) finish(UP) else {
                    val up = single(Msg.TOUCH_UP)
                    reset()
                    listOf(up)
                }
            }
            else -> emptyList()
        }
    }

    /** 强制松手，发取消而不是抬起，免得按住的控件被误触发。 */
    fun release(): List<Frame> = if (active) finish(CANCEL) else emptyList()

    private fun finish(action: Int): List<Frame> {
        val out = mutableListOf<Frame>()
        secondary?.let { out += compound(POINTER_UP or SECOND, it) }
        out += compound(action, null)
        reset()
        return out
    }

    private fun reset() {
        active = false; compound = false; secondary = null
    }

    private fun single(type: Int) = Frame(type, ProtoWriter().varint(1, last.first).varint(2, last.second).build())

    private fun compound(action: Int, second: TouchPoint?): Frame {
        val w = ProtoWriter().varint(1, action).varint(2, last.first).varint(3, last.second)
        if (second != null) w.varint(4, second.x).varint(5, second.y)
        return Frame(Msg.TOUCH_COMPOUND, w.build())
    }

    private companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
        const val SECOND = 1 shl 8
    }
}
