import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // AGP is already on the root classpath (declared there with `apply false`); requesting a
    // version here too would fail resolution with "already on the classpath with an unknown version".
    id("com.android.library")
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.sebialex.agent.obd"
    compileSdk = 34

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Deliberately dependency-light: platform Bluetooth APIs, HttpURLConnection and raw SQLite
// only (plus kotlinx-serialization for the JSON profiles). No Retrofit/OkHttp/Room.
dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
