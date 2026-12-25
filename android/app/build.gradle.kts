import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Where the app finds its server: local.properties (not in git) or -Psalesfinder.server=...
val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
fun setting(key: String) = (project.findProperty(key) as String?) ?: local.getProperty(key)

android {
    namespace = "com.salesfinder.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.salesfinder.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // The API runs on a PC, reached over Tailscale (tailnet-only HTTPS). Without a setting: a server on
        // the PC the phone is plugged into (`adb reverse tcp:8000 tcp:8000`).
        val server = setting("salesfinder.server") ?: "http://127.0.0.1:8000"
        buildConfigField("String", "SERVER", "\"$server\"")
        // The PC's fixed Tailscale address, for phones whose Tailscale doesn't resolve the name
        // (e.g. a machine shared from another account, with Tailscale DNS off).
        val serverIp = setting("salesfinder.serverIp") ?: ""
        buildConfigField("String", "SERVER_IP", "\"$serverIp\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { t ->
                t.maxHeapSize = "1536m"
                listOf("qa.server", "qa.shots", "qa.list").forEach { k -> (project.findProperty(k) as String?)?.let { t.systemProperty(k, it) } }
                // Walks the app against a running server: only when asked for, never as part of the tests
                if (project.findProperty("qa.server") == null) t.exclude("**/QaWalkTest*")
                if (project.findProperty("qa.list") == null) t.exclude("**/ListSyncServerTest*")
            }
        }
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

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")

    // Barcode scanning: CameraX preview + ML Kit's bundled model (works offline,
    // no Play-services model download). The same camera stack will read receipts.
    implementation("androidx.camera:camera-camera2:1.5.2")
    implementation("androidx.camera:camera-lifecycle:1.5.2")
    implementation("androidx.camera:camera-view:1.5.2")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")  // "which store am I in", app open only
    implementation("org.osmdroid:osmdroid-android:6.1.20")   // store location map (OpenStreetMap tiles, no API key)
    implementation("androidx.exifinterface:exifinterface:1.3.7")  // receipt photo orientation

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    // Screens rendered on the PC (Robolectric), so they can be checked without a phone
    testImplementation(composeBom)
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
