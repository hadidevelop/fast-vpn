import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = "3.9.2"
val appVersionCode = 1013

// Where the GPL source of this version is published.
val sourceUrl = "https://github.com/hadidevelop/fast-vpn/releases"

// Release key from the environment only. Without it a release build fails;
// there is no fallback to the debug key.
val releaseStore = System.getenv("FASTVPN_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val wantsRelease = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
if (wantsRelease && (releaseStore == null || !file(releaseStore).exists() || System.getenv("FASTVPN_KEYSTORE_PASSWORD").isNullOrEmpty())) {
    throw GradleException("Release signing needs FASTVPN_KEYSTORE_FILE and FASTVPN_KEYSTORE_PASSWORD")
}

android {
    namespace = "com.fastvpn.app"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.fastvpn.app"
        minSdk = 24
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "SOURCE_URL", "\"$sourceUrl\"")
    }

    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("FASTVPN_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FASTVPN_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "fastvpn"
                keyPassword = System.getenv("FASTVPN_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: System.getenv("FASTVPN_KEYSTORE_PASSWORD")
                // v1 + v2 + v3: some OEM installers on old Android still want v1.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // R8: smaller and faster on armv7. What is reached by name is
            // kept in proguard-rules.pro (the WebView bridge, the manifest's
            // components, any gomobile/JNI library put in libs/). JSON is
            // read with org.json and string keys, so nothing there needs it.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isDebuggable = false
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86_64")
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
            // libfastcore.so is an executable started from nativeLibraryDir, so libs must be extracted.
            useLegacyPackaging = true
            // The core is built for armeabi-v7a, arm64-v8a and x86_64 only; keep
            // any x86 library a dependency brings out of the universal APK.
            excludes += setOf("lib/x86/**")
        }
    }

    testOptions {
        // UpdateLogicTest needs no Android; stubs answer defaults.
        unitTests.isReturnDefaultValues = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = true
        // Newer library versions are not a build error.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    // ProcessLifecycleOwner: a ready update installs when the app leaves the screen.
    implementation("androidx.lifecycle:lifecycle-process:2.11.0")
    // The update download, as a foreground worker that outlives the screen.
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    // Installs the Baseline Profile (src/main/baseline-prof.txt and the
    // libraries' own) on installs outside Play, for a faster first start.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.webkit:webkit:1.17.1")
    implementation("com.google.zxing:core:3.5.3")
    // The home-screen widget (connect / disconnect and the state).
    implementation("androidx.glance:glance-appwidget:1.2.0")

    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
}
