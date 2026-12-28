import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        val cleanText = keystorePropsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        cleanText.reader().use { load(it) }
    }
}
val releaseStoreFilePath = keystoreProps.getProperty("storeFile")?.trim().orEmpty()
val releaseStoreFile = if (releaseStoreFilePath.isNotBlank()) {
    rootProject.file(releaseStoreFilePath)
} else {
    null
}
if (keystorePropsFile.exists() && (releaseStoreFile == null || !releaseStoreFile.exists())) {
    error("keystore.properties exists but storeFile is missing or invalid: '$releaseStoreFilePath'")
}

android {
    namespace = "com.watchreader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.watchreader"
        // minSdk 26 covers Huawei Watch 2 (Wear OS Android 8.0), Huawei Watch Kids (8.1-11),
        // Huawei Watch 3/4/4 Pro Android-APK runtime (10-12), and OPPO/Xiaomi/Samsung/Pixel watches
        minSdk = 26
        targetSdk = 34
        versionCode = 33
        versionName = "2.2.8"

        // Strip unused AndroidX locales to keep smartwatch APK compact
        resourceConfigurations += listOf("zh", "zh-rCN", "en")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val storeFilePath = keystoreProps.getProperty("storeFile")
            if (!storeFilePath.isNullOrBlank()) {
                storeFile = rootProject.file(storeFilePath)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val hasReleaseKey = !keystoreProps.getProperty("storeFile").isNullOrBlank()
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/README.md",
                "META-INF/NOTICE*",
                "META-INF/LICENSE*",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json"
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    // Core AndroidX (Zero GMS dependencies)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")

    // Compose UI & Foundation
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")

    // Wear OS Compose (Pure AndroidX, works on both Wear OS and ColorOS Watch / AOSP watches)
    implementation("androidx.wear.compose:compose-material:1.4.0")
    implementation("androidx.wear.compose:compose-foundation:1.4.0")
    implementation("androidx.wear.compose:compose-navigation:1.4.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Room persistence
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // DataStore Preferences
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Lightweight HTML/XHTML text extraction for EPUB (avoids heavy WebView on watches)
    implementation("org.jsoup:jsoup:1.18.1")

    // Phase 2: Lightweight embedded LAN HTTP server & pure-Java QR code generator
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")

    // Phase 3: Lightweight HTTP client, JSON parser & pure-Java sandboxed JS engine for Legado @js/<js> rules
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.mozilla:rhino:1.7.15")

    // Debug tooling
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
