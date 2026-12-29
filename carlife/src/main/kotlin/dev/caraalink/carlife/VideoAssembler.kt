/*
 * CarLife 4.1 本机接入（车机侧角色）。
 * 协议事实与状态机移植自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

import java.io.ByteArrayOutputStream

/** 一帧完整画面（Annex-B）。[isKey] 的帧必定自带 SPS/PPS，可以直接拿去初始化解码器。 */
class AccessUnit(val data: ByteArray, val isKey: Boolean)

/**
 * 把视频通道的字节流重组成完整的帧。视频包的边界不等于帧边界，一帧可能分在几个包里，
 * 一个包里也可能有几帧。这里按 H.264 起始码切 NAL，再按切片头判断帧边界。
 */
class VideoAssembler(private val onSize: (Int, Int) -> Unit = { _, _ -> }, private val onUnit: (AccessUnit) -> Unit) {
    private var buf = ByteArray(256 * 1024)
    private var len = 0
    /** 当前 NAL 的起始码位置，-1 表示还没同步。 */
    private var nalStart = -1
    private var scan = 0

    private val unit = ByteArrayOutputStream()
    private var unitHasVcl = false
    private var unitHasIdr = false
    private var unitHasSps = false
    private var unitHasPps = false
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    fun reset() {
        len = 0; nalStart = -1; scan = 0
        clearUnit()
        sps = null; pps = null
    }

    fun feed(data: ByteArray) {
        if (len + data.size > MAX_BUFFER) {
            // 正常码流的单个 NAL 不会这么大，说明已经失步，从头再找起始码。
            len = 0; nalStart = -1; scan = 0
            clearUnit()
            if (data.size > MAX_BUFFER) return
        }
        if (len + data.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + data.size))
        System.arraycopy(data, 0, buf, len, data.size)
        len += data.size
        split()
        flushIfTrailingStartsNewUnit()
    }

    /** 画面静止时最后一帧后面没有数据，超时后由调用方催一次，避免一直慢一帧。 */
    fun flush() {
        if (nalStart < 0 || len - nalStart <= startCodeLen(nalStart)) return
        onNal(buf.copyOfRange(nalStart, len))
        len = 0; nalStart = -1; scan = 0
        emit()
    }

    val hasPending: Boolean get() = nalStart >= 0 && len - nalStart > startCodeLen(nalStart)

    private fun split() {
        var i = scan
        while (i + 3 <= len) {
            if (buf[i + 2] > 1) { i += 3; continue }
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 1) {
                // 四字节起始码前面的那个 0 属于起始码，不属于上一个 NAL。
                val start = if (i > 0 && buf[i - 1].toInt() == 0 && i - 1 >= maxOf(nalStart, 0)) i - 1 else i
                if (nalStart >= 0 && start > nalStart) onNal(buf.copyOfRange(nalStart, start))
                nalStart = start
                i += 3
            } else i++
        }
        scan = maxOf(i, 0).coerceAtMost(maxOf(len - 2, 0))
        if (nalStart > 0) {
            System.arraycopy(buf, nalStart, buf, 0, len - nalStart)
            len -= nalStart; scan = maxOf(scan - nalStart, startCodeLen(0)); nalStart = 0
        } else if (nalStart == 0) {
            scan = maxOf(scan, startCodeLen(0))
        }
    }

    private fun startCodeLen(at: Int) = if (buf[at + 2].toInt() == 1) 3 else 4

    /** 后一帧的头已经到了，上一帧就完整了，不必等后一帧收完。 */
    private fun flushIfTrailingStartsNewUnit() {
        if (nalStart < 0 || !unitHasVcl) return
        val h = nalStart + startCodeLen(nalStart)
        if (h + 1 < len && startsNewUnit(buf[h].toInt() and 0x1F, buf[h + 1].toInt())) emit()
    }

    /** 切片头第一个字段 first_mb_in_slice 用 ue(v) 编码，值为 0 时最高位是 1。 */
    private fun startsNewUnit(type: Int, next: Int) = when (type) {
        6, 7, 8, 9 -> true
        1, 5 -> next and 0x80 != 0
        else -> false
    }

    private fun onNal(nal: ByteArray) {
        val h = if (nal[2].toInt() == 1) 3 else 4
        if (nal.size <= h) return
        val type = nal[h].toInt() and 0x1F
        if (unitHasVcl && startsNewUnit(type, if (nal.size > h + 1) nal[h + 1].toInt() else 0)) emit()
        when (type) {
            7 -> {
                if (sps?.contentEquals(nal) != true) {
                    // 换了 SPS，旧 PPS 就不能再配着用。
                    pps = null
                    SpsInfo.parse(nal, h)?.let { onSize(it.width, it.height) }
                }
                sps = nal; unitHasSps = true
            }
            8 -> { pps = nal; unitHasPps = true }
            5 -> { unitHasVcl = true; unitHasIdr = true }
            1 -> unitHasVcl = true
        }
        unit.write(nal)
    }

    private fun emit() {
        if (unitHasVcl) {
            var data = unit.toByteArray()
            var usable = true
            if (unitHasIdr && !(unitHasSps && unitHasPps)) {
                val s = sps
                val p = pps
                if (s != null && p != null) data = s + p + data else usable = false
            }
            if (usable) onUnit(AccessUnit(data, unitHasIdr))
            clearUnit()
        }
    }

    private fun clearUnit() {
        unit.reset()
        unitHasVcl = false; unitHasIdr = false; unitHasSps = false; unitHasPps = false
    }

    private companion object { const val MAX_BUFFER = 4 * 1024 * 1024 }
}

class SpsInfo(val width: Int, val height: Int) {
    companion object {
        /** 从 SPS 读实际画面尺寸。[headerAt] 是 NAL 头字节的位置。解析失败返回 null。 */
        fun parse(nal: ByteArray, headerAt: Int): SpsInfo? = runCatching {
            val rbsp = unescape(nal, headerAt + 1)
            val r = Bits(rbsp)
            val profile = r.u(8)
            r.u(16)
            r.ue()
            var chroma = 1
            if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128)) {
                chroma = r.ue()
                if (chroma == 3) r.u(1)
                r.ue(); r.ue(); r.u(1)
                if (r.u(1) == 1) repeat(if (chroma != 3) 8 else 12) { i ->
                    if (r.u(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
            r.ue()
            when (r.ue()) {
                0 -> r.ue()
                1 -> { r.u(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
            }
            r.ue(); r.u(1)
            val mbW = r.ue() + 1
            val mapH = r.ue() + 1
            val frameOnly = r.u(1)
            if (frameOnly == 0) r.u(1)
            r.u(1)
            var w = mbW * 16
            var h = (2 - frameOnly) * mapH * 16
            if (r.u(1) == 1) {
                val cropX = if (chroma == 0 || chroma == 3) 1 else 2
                val cropY = (if (chroma == 1) 2 else 1) * (2 - frameOnly)
                val l = r.ue(); val rt = r.ue(); val t = r.ue(); val b = r.ue()
                w -= (l + rt) * cropX
                h -= (t + b) * cropY
            }
            if (w in 16..8192 && h in 16..8192) SpsInfo(w, h) else null
        }.getOrNull()

        private fun unescape(b: ByteArray, from: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var zeros = 0
            for (i in from until b.size) {
                val v = b[i].toInt()
                if (zeros >= 2 && v == 3) { zeros = 0; continue }
                zeros = if (v == 0) zeros + 1 else 0
                out.write(v)
            }
            return out.toByteArray()
        }
    }

    private class Bits(private val b: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                v = (v shl 1) or ((b[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) { zeros++; check(zeros < 32) }
            return (1 shl zeros) - 1 + u(zeros)
        }
        fun se(): Int = ue().let { if (it and 1 == 1) (it + 1) / 2 else -(it / 2) }
    }
}
