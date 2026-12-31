// Rust 协议核心的 Kotlin 接口：不依赖 Android，在电脑上用本机编译的 Rust 库跑测试。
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

// 替身服务端同时给 :fakecarwith 用。
sourceSets["test"].kotlin.srcDir("src/sharedTest/kotlin")

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    dependsOn(":rustHost")
    systemProperty("java.library.path", rootDir.resolve("rust/target/debug"))
}
