// ICCOA CarLink 手机端协议：蓝牙引导消息、配对认证、控制通道、Wi-Fi Display 源和触摸回传。
// 源码来自 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）v0.42，提交 0c999df，
// 改了对外名称和线程名，去掉了 USB 和界面部分。
plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    compileOnly("org.json:json:20240303") // Android 自带
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.protobuf:protobuf-java:3.25.5")
}
