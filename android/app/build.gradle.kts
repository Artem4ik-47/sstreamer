plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The version follows the git history, so every commit/update gets a higher number:
// versionCode = number of commits, versionName = 0.2.<commits> (+ "+" while there are uncommitted changes).
fun git(vararg args: String): String? = runCatching {
    providers.exec { commandLine("git", *args); workingDir = rootDir }.standardOutput.asText.get().trim()
}.getOrNull()

val commitCount = git("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 1
val dirty = !git("status", "--porcelain", "--untracked-files=no", "--", ".").isNullOrBlank()

android {
    namespace = "dev.sstreamer.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "dev.sstreamer.app"
        minSdk = 26
        targetSdk = 36
        versionCode = commitCount
        versionName = "0.2.$commitCount" + if (dirty) "+" else ""
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
}
