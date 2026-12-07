import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes -PappVersionName=1.2.3 (from the git tag) and -PappVersionCode=<run number + 100>,
// so every CI build has a higher versionCode than the one before (Android refuses downgrades).
val appVersionName = (project.findProperty("appVersionName") as String?) ?: "2.0.0"
val appVersionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 2

// Release signing: a stable key of your own, from environment variables (CI: repository secrets,
// see README-fa.md and scripts/make-release-key.sh). Without them the build falls back to the debug key.
val releaseStore = System.getenv("HADI_KEYSTORE_FILE")?.takeIf { it.isNotBlank() && file(it).exists() }

android {
    namespace = "com.hark.vpn"
    // Latest stable Android SDK: Android 17, API 37, minor release 37.2 (the current Compose needs 37.1+).
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        // Same id as before, so this version installs as an update of the old Hadi VPN.
        applicationId = "com.hark.vpn"
        // libv2ray.aar (gomobile -androidapi 24) and Arman's core (built for API 24) need 24.
        minSdk = 24
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("HADI_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HADI_KEY_ALIAS") ?: "hadi"
                keyPassword = System.getenv("HADI_KEY_PASSWORD") ?: System.getenv("HADI_KEYSTORE_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // R8 is off on purpose: gomobile's JNI bindings are looked up by name.
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = false
            signingConfig = if (releaseStore != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Native libraries are extracted at install time. Required: Arman's core
            // (lib/<abi>/libarmancore.so) is an executable that the app starts from
            // its native library folder, which only exists when they are extracted.
            useLegacyPackaging = true
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // libv2ray.aar is downloaded into app/libs by the GitHub workflow (pinned tag + sha256).
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    // ProxyController: the in-app Firefox sign-in page goes through Arman's sign-in proxy.
    implementation("androidx.webkit:webkit:1.17.1")

    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
}
