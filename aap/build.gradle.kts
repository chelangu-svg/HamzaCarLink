// Android Auto 投屏协议的手机端：分帧、TLS、控制通道和各服务通道。
// 源码来自 AARE（https://github.com/prototux/AARE，GPL-3.0）的 aap 模块，提交 9a82bb0，去掉了无线部分。
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.google.protobuf")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:3.25.5" }
    generateProtoTasks {
        all().configureEach { builtins { named("java") { option("lite") } } }
    }
}

dependencies {
    api("com.google.protobuf:protobuf-javalite:3.25.5")
    testImplementation("junit:junit:4.13.2")
}
