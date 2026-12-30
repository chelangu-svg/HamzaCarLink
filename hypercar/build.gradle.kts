// CarPlay 输出（无线 + 有线），整套来自 hypercar-wired（GPL-3.0），见 NOTICE.md。
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.hypercar"
    compileSdk = 35

    defaultConfig {
        // 只在 Android 12 及以上调用，由应用在运行时判断。
        minSdk = 31
        consumerProguardFiles("proguard-rules.pro")
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "APPLICATION_ID", "\"io.github.hamzacarlink.app\"")
        // 远程车型资料按上游版本号判断是否适用，所以沿用上游的版本。
        buildConfigField("String", "VERSION_NAME", "\"0.2.0.18\"")
        buildConfigField("int", "VERSION_CODE", "10823")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.isIncludeAndroidResources = true }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
