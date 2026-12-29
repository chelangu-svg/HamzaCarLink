// 替身 CarWith：包名、入口和端口与小米 CarWith 相同，画面由真实编码器产生。
// 只给模拟器端到端测试用。真手机上已有系统签名的同名应用，装不上也不应该装。
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fakecarwith"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.miui.carlink"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "fake"
    }
    flavorDimensions += "role"
    productFlavors {
        create("carwith") { dimension = "role" }
        create("maps") { dimension = "role"; applicationId = "com.google.android.apps.maps" }
    }
    sourceSets["main"].kotlin.srcDir("../carlife/src/sharedTest/kotlin")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { implementation(project(":carlife")) }
