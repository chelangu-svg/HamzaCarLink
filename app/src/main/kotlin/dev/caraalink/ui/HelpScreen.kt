package dev.caraalink.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun HelpScreen(onBack: () -> Unit) = Page("连接帮助", onBack = onBack, bottom = 24) {
    HELP.forEach { (group, items) ->
        Section(group) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                items.forEach { (q, a) ->
                    Text(q, Modifier.padding(top = 8.dp), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Text(a, Modifier.padding(top = 3.dp, bottom = 8.dp), fontSize = 14.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private val HELP = listOf(
    "第一次使用" to listOf(
        "1. 准备 CarWith" to "手机设置 → 更多连接 → CarWith，打开开关，并在其中安装“CarLife 连接”插件，完成一次授权。菜单名称因 HyperOS 版本略有不同。",
        "2. 先在手机上试" to "输出协议选“本机显示”，点“打开本机显示”。能看到并点动 CarWith 界面，说明画面来源没有问题。",
        "3. 再试车机" to "车联来源选“测试画面”，输出选“自动”，用数据线连接车机。能看到网格并点出坐标，说明车机连接没有问题。",
        "4. 正式使用" to "来源换回“小米 CarWith”，重新连接。",
    ),
    "常见问题" to listOf(
        "“自动”会选哪种方式" to "插着线时，看车机报出的身份选亿连、QDLink 或 Android Auto；没插线时，在附近同时找亿连和 CarLink 车机，点哪台就用哪种。CarPlay 车机认不出来，要在输出协议里手动选。",
        "怎样连接 CarLink 车机" to "打开手机的蓝牙和 Wi-Fi，让车机停在 CarLink 连接页面，在“附近的车机”里点它，输入车机上显示的六位数字。目前只支持 Wi-Fi 直连的车机，每次连接都要重新输入。",
        "插上车机没有反应" to "换一根能传数据的线，并让车机停在亿连或手机互联页面。弹出选择应用时选“HamzaCarLink”并勾选始终。手机上如果装有亿连应用，请先停用或卸载，避免抢占连接。",
        "车机一直显示正在启动 CarWith" to "看手机通知栏有没有“点按启动 CarWith”。想免去这一步，在设置里允许悬浮窗和后台弹出界面。",
        "有画面没有声音" to "车载蓝牙要连着手机并选为音源。仍然没有声音，把“音频输出方式”改成“由HamzaCarLink播放”。",
        "声音出现两遍" to "把“音频输出方式”改成“由音乐应用直接播放”。",
        "触摸位置有偏差" to "车联来源选“测试画面”连接车机，点画面上的“触控校准”，依次点两个十字。",
        "息屏后中断" to "在设置的“后台运行”里关闭电池优化并允许自启动。",
    ),
)
