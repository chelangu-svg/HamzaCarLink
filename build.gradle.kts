plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.google.protobuf") version "0.9.4" apply false
}

// Rust 协议核心（rust/）。需要 rustup、cargo-ndk 和 NDK，见 docs/编译.md。
tasks.register<Exec>("rustHost") {
    description = "编译给电脑上单元测试用的 Rust 库"
    workingDir = file("rust")
    commandLine("cargo", "build", "--lib", "--locked")
}

fun rustAndroid(name: String, vararg abis: String) = tasks.register<Exec>(name) {
    description = "编译手机用的 Rust 库：${abis.joinToString()}"
    workingDir = file("rust")
    val ndk = System.getenv("ANDROID_NDK_HOME") ?: System.getenv("ANDROID_HOME")?.let { sdk -> file("$sdk/ndk").listFiles()?.maxByOrNull { it.name }?.path }
    if (ndk != null) environment("ANDROID_NDK_HOME", ndk)
    commandLine(listOf("cargo", "ndk") + abis.flatMap { listOf("-t", it) } +
        listOf("-P", "29", "-o", layout.buildDirectory.dir("rust/$name").get().asFile.path, "build", "--release", "--locked"))
}
// 模拟器测试用 x86_64，正式包只带手机用的 arm64；在模拟器上试正式包时传 -PemulatorRelease。
rustAndroid("rustDebug", "arm64-v8a", "x86_64")
rustAndroid("rustRelease", if (providers.gradleProperty("emulatorRelease").isPresent) "x86_64" else "arm64-v8a")
