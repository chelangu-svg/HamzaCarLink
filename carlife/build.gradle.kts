// 纯 JVM 模块：不依赖 Android，协议部分可以在任何电脑上直接跑单元测试。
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
