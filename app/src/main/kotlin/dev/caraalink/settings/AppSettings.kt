package dev.caraalink.settings

import android.content.Context
import androidx.preference.PreferenceManager
import dev.caraalink.link.TouchCalibration
import dev.caraalink.phone.PhoneBrand
import dev.caraalink.source.SourceId
import dev.caraalink.video.ScaleMode
import dev.caraalink.wireless.RememberedCar

/** 全部设置项。界面直接调用这里的读写方法；连接中修改的画面类设置在下次连接时生效。 */
object AppSettings {

    /** 画面送到哪里。有线连接时实际协议以插上的车机为准。 */
    enum class Output(val title: String) { AUTO("自动"), CARBITLINK("CarBitLink"), ICCOA("无线 CarLink"), ANDROID_AUTO("Android Auto 车机"),
        CARPLAY_WIRELESS("无线 CarPlay"), CARPLAY_WIRED("有线 CarPlay"), LOCAL("本机显示");

        val isCarPlay get() = this == CARPLAY_WIRELESS || this == CARPLAY_WIRED
    }
    enum class ResolutionMode { AUTO, CUSTOM }
    /** 车联声音由谁播放。 */
    enum class AudioOutput { AUTO, APP, NATIVE_ONLY }
    enum class AaAudioRoute { BT_PREFERRED, DEVICE_ONLY, PHONE_DIRECT }
    enum class CarOrientation { AUTO, LANDSCAPE, PORTRAIT }
    enum class AaFillMode { FIT, FILL }

    private fun prefs(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun wirelessCar(context: Context): RememberedCar? {
        val p = prefs(context)
        val address = p.getString("wireless_car_address", null) ?: return null
        return RememberedCar(p.getString("wireless_car_name", null) ?: address, address)
    }

    fun setWirelessCar(context: Context, car: RememberedCar?) = prefs(context).edit()
        .putString("wireless_car_name", car?.name).putString("wireless_car_address", car?.address).apply()

    fun resolutionMode(context: Context): ResolutionMode =
        when (prefs(context).getString("video_resolution_mode", "auto")) {
            "custom" -> ResolutionMode.CUSTOM
            else -> ResolutionMode.AUTO
        }

    /** Only meaningful when [resolutionMode] is CUSTOM; null falls back to AUTO behavior. */
    fun customResolution(context: Context): Pair<Int, Int>? {
        val w = prefs(context).getString("video_resolution_custom_width", null)?.toIntOrNull()
        val h = prefs(context).getString("video_resolution_custom_height", null)?.toIntOrNull()
        return if (w != null && h != null) w to h else null
    }

    /**
     * Shape of the actual head unit panel -- picks which AA resolution set
     * is valid. Defaults to AUTO, which goes by what the car itself reported
     * in its `CONFIG_CAPTURE` ([dev.caraalink.link.CarScreenInfo]); the
     * manual landscape/portrait options stay for when that hasn't happened
     * yet (e.g. the on-phone preview before ever connecting to a car) or the
     * car is wrong/unavailable.
     */
    fun carOrientation(context: Context): CarOrientation =
        when (prefs(context).getString("car_orientation", "auto")) {
            "landscape" -> CarOrientation.LANDSCAPE
            "portrait" -> CarOrientation.PORTRAIT
            else -> CarOrientation.AUTO
        }

    fun frameRate(context: Context): Int =
        frameRateOverride(context) ?: 30

    /**
     * Auto-detect replicates the exact formula CarDisplay.attach() already
     * uses for the car's own virtual display -- scaled off the video's own
     * [width]x[height], not the phone's screen density (that sized the car
     * home screen correctly; the phone's own density has nothing to do with
     * how big things render on the car's panel). Manual is a straight AA
     * `density` value.
     */
    fun videoDpi(context: Context, width: Int, height: Int): Int {
        if (videoDpiAuto(context)) {
            return (minOf(width, height) / 720f * 213).toInt().coerceIn(120, 320)
        }
        return manualVideoDpi(context)
    }

    /** True if the auto-DPI formula is in use; false means a manual value was set. */
    fun videoDpiAuto(context: Context): Boolean = prefs(context).getBoolean("video_dpi_auto", true)

    fun manualVideoDpi(context: Context): Int =
        prefs(context).getString("video_dpi_manual", "160")?.toIntOrNull() ?: 160

    fun audioSampleRateHz(context: Context): Int =
        prefs(context).getString("audio_sample_rate", "48000")?.toIntOrNull() ?: 48000

    fun audioStereo(context: Context): Boolean =
        prefs(context).getBoolean("audio_stereo", true)

    fun autoReconnectUsb(context: Context): Boolean =
        prefs(context).getBoolean("auto_reconnect_usb", true)

    fun verboseLogging(context: Context): Boolean =
        prefs(context).getBoolean("debug_verbose_logging", false)

    fun debugOverlay(context: Context): Boolean =
        prefs(context).getBoolean("debug_overlay", false)

    fun autoSaveCrashLog(context: Context): Boolean =
        prefs(context).getBoolean("auto_save_crash_log", true)

    /**
     * When on (default), `AaServiceDiscovery.configFromSettings()` computes
     * `width_margin`/`height_margin` automatically from the car's real
     * reported screen size (CarScreenInfo) vs. the chosen AA resolution's
     * aspect ratio, instead of leaving it at 0 (plain letterbox/pillarbox)
     * or requiring a manually-typed debug value. The per-side-vs-total
     * semantics of the wire field are still unconfirmed (claude/roadmap.md)
     * -- turn this off if a live test shows the crop going the wrong way.
     */
    fun aaAutoCrop(context: Context): Boolean =
        prefs(context).getBoolean("aa_auto_crop", true)

    /**
     * Separate from Custom resolution (which is an exact owner-typed WxH):
     * a one-tap "send AA a smaller frame" toggle. AA's own adaptive bitrate
     * is out of our control (confirmed: no bitrate field in its
     * VideoConfiguration proto at all -- see AaServiceDiscovery docs), so
     * the one lever left for blockiness is fewer pixels per frame at the
     * same bitrate. Only applies to the plain auto-resolution path --
     * Custom resolution still wins outright when it's set.
     */
    fun videoDownscale720p(context: Context): Boolean =
        prefs(context).getBoolean("video_downscale_720p", true)

    /** Moves every install once onto 720p at 30 fps, which tested much faster than 1080p at 60. */
    fun applyFastVideoDefaults(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("fast_video_defaults", false)) return
        p.edit().putBoolean("video_downscale_720p", true)
            .putBoolean("fast_video_defaults", true).apply()
    }

    /**
     * AA only offers 9 fixed resolutions (see AaServiceDiscovery), none of
     * which matches CarbitLink's own 2.67:1 panel (confirmed: 1920x720) --
     * so AA's video can never exactly fill that screen no matter which of
     * the 9 is picked. FIT (default) letterboxes/pillarboxes so nothing is
     * ever cropped; FILL scales up to cover the whole panel at the cost of
     * clipping some of AA's UI off the top/bottom or sides.
     */
    fun aaFillMode(context: Context): AaFillMode =
        when (prefs(context).getString("aa_fill_mode", "fit")) {
            "fill" -> AaFillMode.FILL
            else -> AaFillMode.FIT
        }

    fun aaAudioRoute(context: Context): AaAudioRoute =
        when (prefs(context).getString("aa_audio_route", "phone_direct")) {
            "device_only" -> AaAudioRoute.DEVICE_ONLY
            "bt_preferred" -> AaAudioRoute.BT_PREFERRED
            else -> AaAudioRoute.PHONE_DIRECT
        }

    // --- HamzaCarLink ---

    fun source(context: Context): SourceId = prefs(context).getString("source", null)?.let(SourceId::of) ?: PhoneBrand.defaultSource(context)
    fun setSource(context: Context, id: SourceId) = put(context, "source", id.key)

    /** 没选过时用自动；旧版本留下的“输出到本机”和“无线优先”照旧生效。 */
    fun output(context: Context): Output = prefs(context).let { p ->
        Output.entries.firstOrNull { it.name == p.getString("output", null) }
            ?: if (p.getBoolean("output_local", false)) Output.LOCAL else if (p.getBoolean("prefer_wireless", false)) Output.CARBITLINK else Output.AUTO
    }
    fun setOutput(context: Context, v: Output) = put(context, "output", v.name)

    fun preferWireless(context: Context): Boolean = prefs(context).getBoolean("prefer_wireless", false)
    fun setPreferWireless(context: Context, on: Boolean) = put(context, "prefer_wireless", on)

    /** 来源画面的短边上限，0 表示与车机一致。 */
    fun sourceShortEdge(context: Context): Int = prefs(context).getInt("source_short_edge", 0)
    fun setSourceShortEdge(context: Context, v: Int) = put(context, "source_short_edge", v)

    /** null 表示按车机要求。 */
    fun frameRateOverride(context: Context): Int? = prefs(context).getInt("frame_rate", 0).takeIf { it > 0 }
    fun setFrameRateOverride(context: Context, v: Int) = put(context, "frame_rate", v)

    fun bitrateOverrideKbps(context: Context): Int? = prefs(context).getInt("bitrate_kbps", 0).takeIf { it > 0 }
    fun setBitrateOverrideKbps(context: Context, v: Int) = put(context, "bitrate_kbps", v)

    fun hardwareEncoder(context: Context): Boolean = prefs(context).getBoolean("hardware_encoder", true)
    fun setHardwareEncoder(context: Context, on: Boolean) = put(context, "hardware_encoder", on)

    fun passthrough(context: Context): Boolean = prefs(context).getBoolean("passthrough", false)
    fun setPassthrough(context: Context, on: Boolean) = put(context, "passthrough", on)

    fun scaleMode(context: Context): ScaleMode =
        prefs(context).getString("scale_mode", null).let { v -> ScaleMode.entries.firstOrNull { it.name == v } ?: ScaleMode.FIT }
    fun setScaleMode(context: Context, v: ScaleMode) {
        put(context, "scale_mode", v.name)
        put(context, "aa_fill_mode", if (v == ScaleMode.FILL) "fill" else "fit")
    }

    fun audioOutput(context: Context): AudioOutput =
        prefs(context).getString("audio_output", null).let { v -> AudioOutput.entries.firstOrNull { it.name == v } ?: AudioOutput.AUTO }
    fun setAudioOutput(context: Context, v: AudioOutput) = put(context, "audio_output", v.name)

    fun autoConnect(context: Context): Boolean = prefs(context).getBoolean("auto_connect", true)
    fun setAutoConnect(context: Context, on: Boolean) = put(context, "auto_connect", on)
    fun setAutoReconnect(context: Context, on: Boolean) = put(context, "auto_reconnect_usb", on)

    /** 谷歌地图界面大小，百分比。 */
    fun appScale(context: Context): Int = prefs(context).getInt("app_scale", 100)
    fun setAppScale(context: Context, v: Int) = put(context, "app_scale", v)

    fun rootEnabled(context: Context): Boolean = prefs(context).getBoolean("root_enabled", false)
    fun setRootEnabled(context: Context, on: Boolean) = put(context, "root_enabled", on)

    fun multiTouch(context: Context): Boolean = prefs(context).getBoolean("multi_touch", false)
    fun setMultiTouch(context: Context, on: Boolean) = put(context, "multi_touch", on)

    fun setVerboseLogging(context: Context, on: Boolean) = put(context, "debug_verbose_logging", on)
    fun setDebugOverlay(context: Context, on: Boolean) = put(context, "debug_overlay", on)

    fun touchCalibration(context: Context): TouchCalibration {
        val p = prefs(context)
        return TouchCalibration(p.getFloat("touch_scale_x", 1f), p.getFloat("touch_offset_x", 0f),
            p.getFloat("touch_scale_y", 1f), p.getFloat("touch_offset_y", 0f))
    }
    fun setTouchCalibration(context: Context, c: TouchCalibration) = prefs(context).edit()
        .putFloat("touch_scale_x", c.scaleX).putFloat("touch_offset_x", c.offsetX)
        .putFloat("touch_scale_y", c.scaleY).putFloat("touch_offset_y", c.offsetY).apply()

    private fun put(context: Context, key: String, value: Any) = prefs(context).edit().apply {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            else -> putString(key, value.toString())
        }
    }.apply()
}
