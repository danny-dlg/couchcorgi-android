import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Not in git: the address the app opens, and the key that signs updates.
val local = Properties().apply { rootProject.file("release.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }

android {
    namespace = "app.streambridge"
    compileSdk = 35
    buildToolsVersion = "34.0.0"
    defaultConfig {
        // -Ptesters makes the edition for the testers' server. It is an app of its own, so it fits next to the one for home.
        val testers = hasProperty("testers")
        applicationId = if (testers) "app.streambridge.testers" else "app.streambridge"
        manifestPlaceholders["label"] = if (testers) "CouchCorgi Testers" else "CouchCorgi"
        manifestPlaceholders["scheme"] = if (testers) "streambridge-testers" else "streambridge"
        minSdk = 26
        targetSdk = 35
        versionCode = (findProperty("testCode") as String?)?.toInt() ?: 14  // raise for every release, or nobody is offered it
        versionName = "1.12.1"
        buildConfigField("String", "SERVER", "\"${findProperty("testServer") ?: local.getProperty("server", "")}\"")
        buildConfigField("String", "WAS", "\"${findProperty("wasServer") ?: ""}\"")  // the address before that, see Moved.kt
    }
    signingConfigs {
        create("release") {
            if (local.containsKey("keystore")) {
                storeFile = rootProject.file(local.getProperty("keystore"))
                storePassword = local.getProperty("password")
                keyAlias = "streambridge"
                keyPassword = local.getProperty("password")
            }
        }
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("release") } }
    buildFeatures { buildConfig = true }
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "armeabi-v7a", "x86_64"); isUniversalApk = true } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // The connection to a server at home is large. Unpacked libraries make a much smaller download.
    packaging { jniLibs.useLegacyPackaging = true; jniLibs.excludes += listOf("lib/x86/*", "lib/armeabi/*", "lib/mips*/*"); resources.excludes += listOf("META-INF/*", "darwin-*/**", "win32-*/**", "linux-*/**") }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.0")
    implementation("androidx.media3:media3-session:1.9.0")
    implementation("androidx.media3:media3-ui:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")  // WebDAV; Android's own client refuses its methods
    // The connection to a CouchCorgi Server at home, see Tunnel.kt.
    implementation("computer.iroh:iroh-android:2.0.0") { exclude("net.java.dev.jna", "jna") }
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    // Sound formats many phones lack: Dolby, DTS, TrueHD. GPL-3.0.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
}

configurations.all { exclude("computer.iroh", "iroh-jvm") }  // the libraries for desktop computers
