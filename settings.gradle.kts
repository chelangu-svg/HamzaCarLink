pluginManagement {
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
