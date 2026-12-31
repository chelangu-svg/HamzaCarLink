// ICCOA CarLink 手机端的 Kotlin 接口，协议本身在 rust/src/iccoa。不依赖 Android，在电脑上用本机编译的 Rust 库跑测试。
// 参照 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）v0.42，提交 0c999df。
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// 替身车机用原来的 Kotlin 实现，和 Rust 互相对照；:app 的模拟器测试也用它。
sourceSets["test"].kotlin.srcDir("src/sharedTest/kotlin")

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.protobuf:protobuf-java:3.25.5")
}

tasks.test {
    dependsOn(":rustHost")
    systemProperty("java.library.path", rootDir.resolve("rust/target/debug"))
}
