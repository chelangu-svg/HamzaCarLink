package dev.caraalink.ui

import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.WirelessPhase
import dev.caraalink.wireless.RememberedCar

/** 首页大卡片的内容。[step] 是已点亮的进度段数，共 [HomeUi.STEPS] 段。 */
data class HomeUi(val title: String, val detail: String, val step: Int, val active: Boolean, val problem: Boolean = false) {
    companion object { const val STEPS = 4 }
}

fun homeUi(s: ConnectionSnapshot): HomeUi {
    val source = s.sourceStatus
    return when {
        s.phase == ConnectionPhase.STREAMING -> HomeUi(
            "已连接", source ?: "正在向车机传输画面",
            if (source?.contains("传输中") == true) 4 else 3, active = true)
        s.wireless == WirelessPhase.SEARCHING -> HomeUi("正在查找车机", "请让车机停留在手机互联页面，并靠近车机", 1, true)
        s.wireless == WirelessPhase.CONNECTING -> HomeUi("正在连接", "正在与 ${s.target?.name ?: "车机"} 建立无线连接", 2, true)
        s.wireless == WirelessPhase.RECONNECTING -> HomeUi("正在重连", "无线连接中断，正在找回 ${s.target?.name ?: "车机"}", 1, true)
        s.link == CarLink.CABLE && s.phase == ConnectionPhase.ERROR -> HomeUi("正在重试", s.lastError ?: "连接中断", 1, true, problem = true)
        s.link == CarLink.CABLE -> HomeUi("正在连接", "已识别 ${s.carName ?: s.accessoryManufacturer ?: "车机"}，正在协商", 2, true)
        s.wireless == WirelessPhase.NOT_FOUND -> HomeUi("没有找到车机", "确认车机已打开手机互联页面，再试一次", 0, false, true)
        s.wireless == WirelessPhase.FAILED -> HomeUi("连接失败", "车机没有响应无线连接请求", 0, false, true)
        s.wireless == WirelessPhase.WIFI_OFF -> HomeUi("请打开 Wi-Fi", "无线连接需要打开 Wi-Fi，不必加入任何网络", 0, false, true)
        s.phase == ConnectionPhase.ERROR -> HomeUi("未连接", s.lastError ?: "上次连接异常结束", 0, false, true)
        else -> HomeUi("未连接", "选好来源和连接方式后点“开始连接”", 0, false)
    }
}

/** 重试时找上次那台，而不是悄悄换成记住的那台。 */
fun carToRetry(snapshot: ConnectionSnapshot, remembered: RememberedCar?): RememberedCar? = snapshot.target ?: remembered

/** 打开应用时自动连接记住的车机；已有连接或正在尝试时不打扰。 */
fun shouldAutoConnect(snapshot: ConnectionSnapshot, hasRememberedCar: Boolean): Boolean =
    hasRememberedCar && snapshot.link == CarLink.NONE && !snapshot.phase.isCarConnected() && snapshot.wireless in setOf(
        WirelessPhase.IDLE, WirelessPhase.NOT_FOUND, WirelessPhase.FAILED, WirelessPhase.WIFI_OFF,
    )

/** Activity 重建会再收到一次旧的插入事件，不能因此重启正在进行的有线会话。 */
fun isRepeatedAttach(redelivered: Boolean, snapshot: ConnectionSnapshot): Boolean =
    redelivered && snapshot.link == CarLink.CABLE

fun ConnectionPhase.isCarConnected(): Boolean =
    this == ConnectionPhase.ATTACHED || this == ConnectionPhase.STREAMING || this == ConnectionPhase.RECONNECTING
