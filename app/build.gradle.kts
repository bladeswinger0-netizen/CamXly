plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.camxly.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.camxly.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 6
        versionName = "2.10.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    // Native RAW+ engine needs an x86_64 Linux NDK (GitHub Actions). On-device
    // builds (Termux) skip it automatically; force with -PwithNative=true/false.
    val nativeProp = providers.gradleProperty("withNative").orNull
    val onAndroidHost = System.getProperty("os.arch").orEmpty().let { it.contains("aarch64") || it.contains("arm") } ||
        System.getenv("TERMUX_VERSION") != null || System.getProperty("java.vendor").orEmpty().contains("Android")
    val withNative = nativeProp?.toBoolean() ?: !onAndroidHost
    if (withNative) {
        ndkVersion = "27.0.12077973"
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    val cx = "1.6.2"  // 1.5.1 and older can crash in bindToLifecycle() on some Android 17 phones; Extensions need 1.6+
    implementation("androidx.camera:camera-core:$cx")
    implementation("androidx.camera:camera-camera2:$cx")
    implementation("androidx.camera:camera-lifecycle:$cx")
    implementation("androidx.camera:camera-video:$cx")
    implementation("androidx.camera:camera-view:$cx")
    implementation("androidx.camera:camera-extensions:$cx")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
}
