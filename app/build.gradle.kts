plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tvhome.launcher"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.tvhome.launcher"
        minSdk = 24
        targetSdk = 31
        // The CI run number, so the launcher's own updater can tell a newer build (see Updater)
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "1.0.$versionCode"
    }
    // One fixed debug key in the repo, so every CI build can update the installed launcher in place
    // (a fresh runner key each build forced an uninstall, which wiped favorites and settings)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // adb client: lets the launcher run system-user commands on this TV (see TvSystem)
    implementation("dev.mobile:dadb:1.2.10")
    // QR codes (the party page's address on the DJ screen)
    implementation("com.google.zxing:core:3.5.3")
    // Orbit's top-left PiP card plays Bizflix's mirrored stream itself (this TV has no system PiP)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    // Hidden Android classes DjEngine subclasses (audio focus referee); compile-only, the TV's own are used at run time
    compileOnly(files("libs/hidden-stubs.jar"))
}
