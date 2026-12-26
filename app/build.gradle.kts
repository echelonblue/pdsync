plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}
android {
    namespace = "nl.pdsync.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "nl.pdsync.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Set by scripts/build-release.sh; without them the release APK stays unsigned.
    val keystore = providers.environmentVariable("PDSYNC_KEYSTORE").orNull
    if (keystore != null) {
        val password = providers.environmentVariable("PDSYNC_KEY_PASSWORD").get()
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = password
            keyAlias = "pdsync"
            keyPassword = password
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }
    // R8 removes unused Java and Kotlin code and resources. Names are kept, see proguard-rules.pro.
    buildTypes.getByName("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging { resources.excludes += setOf("META-INF/LICENSE*", "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/licenses/**") }
}
dependencies {
    implementation(project(":sync"))
    // The plain 0.39.0 build uses Rust crypto, as 0.35.0-rust did, so it brings no second Go runtime next to the
    // one in crypto-android.
    implementation("me.proton.drive:sdk:0.39.0")
    implementation("me.proton.core:crypto-android:37.1.0")
    // PGP for the keys. crypto-android asks for an older one (2.9.0); SDK 0.35.0-rust raised it to this.
    runtimeOnly("me.proton.crypto:android-golib:2.10.0-2")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.browser:browser:1.9.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
