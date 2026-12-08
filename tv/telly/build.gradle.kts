import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// telly's address and the TVs' key stay out of git: tv/local.properties, from
// `sudo telly tv-link` on homehub.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val tellyUrl: String = local.getProperty("telly.url", "https://homehub:8094")
val tellyKey: String = local.getProperty("telly.key")
    ?: error("Set telly.key in tv/local.properties: run `sudo telly tv-link` on homehub")

android {
    namespace = "house.homehub.telly"
    compileSdk = 34

    defaultConfig {
        applicationId = "house.homehub.tv.telly"
        minSdk = 25 // Fire OS 6; the TVs run Fire OS 7 (Android 9)
        targetSdk = 34
        versionCode = 111
        versionName = "0.39.4"
        buildConfigField("String", "TELLY_URL", "\"$tellyUrl\"")
        buildConfigField("String", "TELLY_KEY", "\"$tellyKey\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug") // sideloaded, never on a store
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Media3 1.4 is the last to build against API 34, which is what homehub's SDK has.
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1") // Jellyfin's transcodes
    implementation("androidx.media3:media3-ui:1.4.1") // SubtitleView
    testImplementation("junit:junit:4.13.2")
}
