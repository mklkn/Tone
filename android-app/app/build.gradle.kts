import org.gradle.api.GradleException
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val repoRootDir: File = rootProject.projectDir.parentFile
val releasePropsFile = File(repoRootDir, "keystore.properties")
val releaseKeyProps = Properties().apply {
    if (releasePropsFile.isFile) releasePropsFile.inputStream().use { load(it) }
}
val relStorePath = releaseKeyProps.getProperty("storeFile")?.trim()
    ?: System.getenv("TONE_KEYSTORE_PATH")?.trim()
val relStorePass = releaseKeyProps.getProperty("storePassword")?.trim()
    ?: System.getenv("TONE_KEYSTORE_PASSWORD")?.trim()
val relKeyAlias = releaseKeyProps.getProperty("keyAlias")?.trim()
    ?: System.getenv("TONE_KEY_ALIAS")?.trim()
val relKeyPass = releaseKeyProps.getProperty("keyPassword")?.trim()
    ?: System.getenv("TONE_KEY_PASSWORD")?.trim()
val resolvedStoreFile: File? = relStorePath?.takeIf { it.isNotBlank() }?.let { p ->
    val f = File(p)
    if (f.isAbsolute) f else File(repoRootDir, p)
}
val releaseKeyConfigured = releasePropsFile.isFile ||
    listOf(relStorePath, relStorePass, relKeyAlias, relKeyPass).any { !it.isNullOrBlank() }
val hasReleaseKey = resolvedStoreFile != null &&
    resolvedStoreFile.isFile &&
    !relStorePass.isNullOrBlank() &&
    !relKeyAlias.isNullOrBlank() &&
    !relKeyPass.isNullOrBlank()
if (releaseKeyConfigured && !hasReleaseKey) {
    throw GradleException(
        "Release keystore is configured (keystore.properties or TONE_KEYSTORE_*), " +
            "but keystore file (${resolvedStoreFile?.path ?: "missing storeFile"}) or credentials are missing/incomplete."
    )
}

android {
    namespace = "ru.gsmbridge.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.gsmbridge.app"
        minSdk = 29
        targetSdk = 29
        versionCode = 22
        versionName = "1.0.2"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
        }
        if (hasReleaseKey) {
            create("release") {
                storeFile = resolvedStoreFile!!
                storePassword = relStorePass
                keyAlias = relKeyAlias
                keyPassword = relKeyPass
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main").java.srcDir(rootProject.file("../shared"))
    }

    lint {
        // Distributed via Magisk priv-app / sideload, not Google Play; targetSdk=29 is intentional.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
