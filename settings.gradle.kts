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
// 只用于模拟器端到端测试的替身 CarWith，不要装到真手机上。
include(":fakecarwith")
