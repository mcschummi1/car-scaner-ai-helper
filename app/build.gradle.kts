import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.sebialex.agent"
    compileSdk = 36

    defaultConfig {
        // Own identity, distinct from the upstream Agent app (com.sebialex.agent), so both can
        // sit side by side and this app never offers to "update" the other one.
        applicationId = "com.mcschummi1.carscaneraihelper"
        // 28 (Android 9) so the Galaxy J3 2017 (stock max Android 9) can install the app.
        // Everything Android 9-11 lacks (blur via RenderEffect, API 31) is guarded at runtime.
        minSdk = 28
        targetSdk = 37
        // CI passes VERSION_CODE (the run number) so every build is accepted as an update over the last.
        versionCode = (findProperty("VERSION_CODE") as String? ?: System.getenv("VERSION_CODE"))?.toIntOrNull() ?: 1
        versionName = (findProperty("VERSION_NAME") as String? ?: System.getenv("VERSION_NAME")) ?: "0.1.0"
        vectorDrawables { useSupportLibrary = true }
    }

    // Device flavors: build-time tuning presets. The universal flavor reads the device's real
    // specs at runtime instead (see DeviceTuner). Ordering of optimization effort:
    // s24 = s22 > universal > j3 > a71.
    flavorDimensions += "device"
    productFlavors {
        create("s24") {
            dimension = "device"
            // Galaxy S24 (Exynos 2400, 8 GB RAM): fastest polling, full history, local AI allowed.
            buildConfigField("long", "POLL_INTERVAL_MS", "250L")
            buildConfigField("int", "HISTORY_SAMPLES", "1200")
            buildConfigField("boolean", "ECO_MODE", "false")
            buildConfigField("boolean", "LOCAL_MODEL_DEFAULT", "true")
        }
        create("s22") {
            dimension = "device"
            // Galaxy S22 (Exynos 2200, 8 GB RAM): same as s24.
            buildConfigField("long", "POLL_INTERVAL_MS", "250L")
            buildConfigField("int", "HISTORY_SAMPLES", "1200")
            buildConfigField("boolean", "ECO_MODE", "false")
            buildConfigField("boolean", "LOCAL_MODEL_DEFAULT", "true")
        }
        create("universal") {
            dimension = "device"
            // Any phone: conservative defaults; DeviceTuner widens them at runtime on fast devices.
            buildConfigField("long", "POLL_INTERVAL_MS", "300L")
            buildConfigField("int", "HISTORY_SAMPLES", "900")
            buildConfigField("boolean", "ECO_MODE", "false")
            buildConfigField("boolean", "LOCAL_MODEL_DEFAULT", "true")
        }
        create("j3") {
            dimension = "device"
            // Galaxy J3 2017 (Exynos 7570, 2 GB RAM, Android 9, 32-bit userland): eco preset.
            // Local model only when the ROM actually exposes an arm64 ABI (checked at runtime).
            buildConfigField("long", "POLL_INTERVAL_MS", "500L")
            buildConfigField("int", "HISTORY_SAMPLES", "400")
            buildConfigField("boolean", "ECO_MODE", "true")
            buildConfigField("boolean", "LOCAL_MODEL_DEFAULT", "false")
        }
        create("a71") {
            dimension = "device"
            // Galaxy A71 (Snapdragon 730, 6-8 GB RAM): mid preset; rooted device does heavy work in Termux.
            buildConfigField("long", "POLL_INTERVAL_MS", "400L")
            buildConfigField("int", "HISTORY_SAMPLES", "700")
            buildConfigField("boolean", "ECO_MODE", "true")
            buildConfigField("boolean", "LOCAL_MODEL_DEFAULT", "false")
        }
    }

    // A stable key makes builds from any machine install over each other. It comes from the
    // environment (CI decodes the KEYSTORE_BASE64 secret) or Gradle properties; the keystore is never
    // committed. Without it the release build falls back to the debug key, so forks and local builds work.
    fun signingValue(name: String): String? = (findProperty(name) as String? ?: System.getenv(name))?.takeIf { it.isNotBlank() }
    val keystorePath = signingValue("KEYSTORE_PATH")
    val releaseSigning = if (keystorePath != null && file(keystorePath).isFile) {
        signingConfigs.create("release") {
            storeFile = file(keystorePath)
            storePassword = signingValue("KEYSTORE_PASSWORD")
            keyAlias = signingValue("KEY_ALIAS")
            keyPassword = signingValue("KEY_PASSWORD") ?: signingValue("KEYSTORE_PASSWORD")
        }
    } else null

    buildTypes {
        release {
            signingConfig = releaseSigning ?: signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs { pickFirsts += "**/liblitertlm_jni.so" }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Kotlin 2.2 turned the old android.kotlinOptions {} block into an error.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // LiteRT-LM (and the kotlin-stdlib/kotlin-reflect it pulls in) is built with a newer
        // Kotlin than this project. Its metadata is read fine with this flag, exactly as Google's
        // own AI Edge Gallery app does with the same library version.
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

dependencies {
    implementation(project(":obd-diagnostics"))
    // Health Connect (Samsung Health syncs watch data here): heart rate for car_pulse.
    // alpha08, not 1.1.0: 1.1.0's AAR metadata demands AGP 8.9.1, this project pins 8.8.2.
    implementation("androidx.health.connect:connect-client:1.1.0-alpha08")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.security.crypto)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.litertlm.android)
    // On-device image generation (the MediaPipe Image Generator task; its transitive
    // tasks-core brings the MPImage + BitmapExtractor classes the generator's API uses).
    implementation("com.google.mediapipe:tasks-vision-image-generator:0.10.26.1")
    // Shizuku: the agent's shell commands can run with ADB (shell uid) privileges when the user
    // opts in — package grants, appops, system services — behind the Shizuku app on the phone.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:aidl:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.pdfbox.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
