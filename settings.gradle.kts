pluginManagement {
    // AGP 8.5.2 自带的 R8 会把一个很大的协程编成安卓拒绝加载的代码（VerifyError），所以单独指定新版。
    buildscript {
        repositories { google(); mavenCentral() }
        dependencies { classpath("com.android.tools:r8:8.13.25") }
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "HamzaCarLink"
include(":app")
include(":protocol")
include(":carlife")
// Android Auto 手机端协议，来自 AARE（GPL-3.0）。
include(":aap")
// ICCOA CarLink 手机端协议，来自 AionLink Open（GPL-3.0-or-later）。
include(":iccoa")
// CarPlay 输出，来自 hypercar-wired（GPL-3.0）。
include(":hypercar")
// 只用于模拟器端到端测试的替身 CarWith，不要装到真手机上。
include(":fakecarwith")
