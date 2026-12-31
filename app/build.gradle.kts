import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** 正式签名来自不入库的 keystore.properties；没有时使用调试签名。 */
val releaseKeys = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

/** Short commit this build was made from, written to the diagnostic log. */
fun gitSha(): String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=10", "HEAD") }.standardOutput.asText.get().trim()
}.getOrDefault("unknown")

android {
    namespace = "dev.caraalink"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.hamzacarlink.app"
        minSdk = 29
        targetSdk = 34
        // -PtestVersionCode 只用来在本地验证应用内更新
        versionCode = providers.gradleProperty("testVersionCode").orNull?.toInt() ?: 23
        versionName = "1.7"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_REPO", "\"${providers.gradleProperty("updateRepo").getOrElse("")}\"")
        buildConfigField("String", "GIT_SHA", "\"${gitSha()}\"")
    }

    // 端到端测试借用 :aap 自带的模拟车机。
    sourceSets["test"].kotlin.srcDir("../aap/src/test/kotlin/net/prototux/aare/aap/sim")
    sourceSets["androidTest"].kotlin.srcDir("../aap/src/test/kotlin/net/prototux/aare/aap/sim")

    // 替身 CarLink 车机用的加密和帧格式。
    sourceSets["androidTest"].kotlin.srcDir("../iccoa/src/sharedTest/kotlin")

    sourceSets["debug"].jniLibs.srcDir(rootProject.layout.buildDirectory.dir("rust/rustDebug"))
    sourceSets["release"].jniLibs.srcDir(rootProject.layout.buildDirectory.dir("rust/rustRelease"))

    buildFeatures {
        buildConfig = true
        aidl = true
        compose = true
    }


    signingConfigs {
        // Committed on purpose (see .gitignore) so every debug build --
        // local, CI, anyone's machine -- signs with the same key. Without
        // this, each environment's auto-generated ~/.android/debug.keystore
        // differs, so swapping a locally-built APK for a CI-built one (or
        // vice versa) fails to install with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (releaseKeys != null) create("release") {
            storeFile = file(releaseKeys.getProperty("storeFile"))
            storePassword = releaseKeys.getProperty("storePassword")
            keyAlias = releaseKeys.getProperty("keyAlias")
            keyPassword = releaseKeys.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 没有配置正式签名时退回仓库自带的调试签名，编出来就能直接安装。
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Lets a test run AaSessionProbe's worker thread, which calls Log and Process.
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        // 协议核心用本机编译的 Rust 库。传 -PhostCore=<目录> 时，再加上 CarPlay 的协议核心，见 docs/编译.md。
        val hostCore = providers.gradleProperty("hostCore").orNull
        unitTests.all {
            it.dependsOn(":rustHost")
            it.systemProperty("java.library.path", listOfNotNull(rootDir.resolve("rust/target/debug").path, hostCore).joinToString(File.pathSeparator))
            hostCore?.let { dir -> it.systemProperty("hostCore", dir) }
        }
    }
}

tasks.configureEach {
    if (name == "mergeDebugJniLibFolders") dependsOn(":rustDebug")
    if (name == "mergeReleaseJniLibFolders") dependsOn(":rustRelease")
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":carlife"))
    implementation(project(":hypercar"))
    implementation(project(":iccoa"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    androidTestImplementation(project(":aap"))
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")

    testImplementation(project(":aap"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.mockito:mockito-core:5.11.0")
}
