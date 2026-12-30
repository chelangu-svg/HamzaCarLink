/*
 * 触摸坐标的判定规则来自 AARE（https://github.com/prototux/AARE，GPL-3.0-or-later）的 TouchMapper。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.androidauto

import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType
import kotlin.math.abs

/** 一路视频的尺寸：整帧 [width]×[height]，车机实际显示的是去掉四周边距后的部分。 */
data class AaGeometry(val width: Int, val height: Int, val left: Int, val top: Int, val visibleWidth: Int, val visibleHeight: Int, val fps: Int) {

    /**
     * 车机触摸坐标换算成整帧里的比例位置。[panelWidth]×[panelHeight] 是车机申报的触摸屏：
     * 没有申报，或比可见区域大而比例相同，说明它报的就是可见区域的像素；否则按申报尺寸缩放。
     * [native] 是车机最大分辨率的可见区域，避免把“主动选了低分辨率”误认成前一种情况。
     */
    fun visibleFraction(x: Int, y: Int, panelWidth: Int, panelHeight: Int, native: Pair<Int, Int> = visibleWidth to visibleHeight): Pair<Float, Float> {
        val (nw, nh) = native
        val pixels = panelWidth <= 0 || panelHeight <= 0 || panelWidth > nw && panelHeight > nh &&
            abs(panelWidth.toFloat() / panelHeight - nw.toFloat() / nh) <= 0.01f * nw / nh
        val w = if (pixels) nw else panelWidth
        val h = if (pixels) nh else panelHeight
        return (x.toFloat() / w).coerceIn(0f, 1f) to (y.toFloat() / h).coerceIn(0f, 1f)
    }

    companion object {
        fun of(c: VideoConfiguration): AaGeometry {
            val (w, h) = size(c.codecResolution)
            // 边距大到不合理时当作没有，宁可边缘被挡也不能没有画面。
            val mw = c.widthMargin.takeIf { it in 0..w / 2 } ?: 0
            val mh = c.heightMargin.takeIf { it in 0..h * 2 / 3 } ?: 0
            var left = mw / 2; var top = mh / 2
            var vw = w - mw; var vh = h - mh
            if (c.hasUiConfig() && c.uiConfig.hasMargins()) {
                val m = c.uiConfig.margins
                if (m.left + m.right in 0..w / 2 && m.top + m.bottom in 0..h * 2 / 3) {
                    left = m.left; top = m.top; vw = w - m.left - m.right; vh = h - m.top - m.bottom
                }
            }
            return AaGeometry(w, h, left, top, vw and 1.inv(), vh and 1.inv(), if (c.frameRate == VideoFrameRateType.VIDEO_FPS_60) 60 else 30)
        }

        fun size(r: VideoCodecResolutionType): Pair<Int, Int> = when (r) {
            VideoCodecResolutionType.VIDEO_800x480 -> 800 to 480
            VideoCodecResolutionType.VIDEO_1280x720 -> 1280 to 720
            VideoCodecResolutionType.VIDEO_1920x1080 -> 1920 to 1080
            VideoCodecResolutionType.VIDEO_2560x1440 -> 2560 to 1440
            VideoCodecResolutionType.VIDEO_3840x2160 -> 3840 to 2160
            VideoCodecResolutionType.VIDEO_720x1280 -> 720 to 1280
            VideoCodecResolutionType.VIDEO_1080x1920 -> 1080 to 1920
            VideoCodecResolutionType.VIDEO_1440x2560 -> 1440 to 2560
            VideoCodecResolutionType.VIDEO_2160x3840 -> 2160 to 3840
        }

        /** 只用 H.264：不超过 1080P 里最清晰的一档，帧率按 [preferFps] 选最接近的。 */
        fun choose(configs: List<VideoConfiguration>, preferred: List<Int>, preferFps: Int): Int {
            val usable = configs.indices.filter {
                !configs[it].hasVideoCodecType() || configs[it].videoCodecType == MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
            }.ifEmpty { return preferred.firstOrNull() ?: 0 }
            val allowed = usable.filter { it in preferred }.ifEmpty { usable }
            val geometry = allowed.associateWith { of(configs[it]) }
            val small = allowed.filter { minOf(geometry.getValue(it).width, geometry.getValue(it).height) <= 1080 }.ifEmpty { allowed }
            return small.minWith(compareByDescending<Int> { geometry.getValue(it).run { width * height } }
                .thenBy { abs(geometry.getValue(it).fps - preferFps) })
        }
    }
}
