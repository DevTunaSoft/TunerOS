plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.devtunasoft.tuneros"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.devtunasoft.tuneros"
        minSdk = 26
        targetSdk = 35
        // Single source of truth for the release version. Bump ONLY here;
        // README, HANDOFF and release notes must quote these two values.
        versionCode = 1
        versionName = "0.1.0-alpha"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        release {
            // R8 code rewriting + resource shrinking, guarded by app/proguard-rules.pro.
            // Verified 2026-12-11 (see evidence/release-signing-2026-12-11.md):
            // production sources in :app/:core use no reflection, JNI,
            // Class.forName, getIdentifier or serialization framework; the only
            // name lookup is RecordingState.valueOf(String), whose enum values
            // are kept by the keep-rules. Media3 ships consumer rules.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // No signingConfig = UNSIGNED release APK by design. Do not commit
            // keystores, keys or passwords. Signing is injected at release time
            // from CI secrets / env vars (see the release checklist in the
            // evidence file). Unsigned APKs cannot be installed directly;
            // sign before any distribution.
        }
    }
}
dependencies {
    implementation(project(":core"))
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    testImplementation("junit:junit:4.13.2")
}
