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
val relStorePath = releaseKeyProps.getProperty("storeFile")?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("TONE_KEYSTORE_PATH")?.trim()?.takeIf { it.isNotEmpty() }
val relStorePass = releaseKeyProps.getProperty("storePassword")?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("TONE_KEYSTORE_PASSWORD")?.trim()?.takeIf { it.isNotEmpty() }
val relKeyAlias = releaseKeyProps.getProperty("keyAlias")?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("TONE_KEY_ALIAS")?.trim()?.takeIf { it.isNotEmpty() }
val relKeyPass = releaseKeyProps.getProperty("keyPassword")?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("TONE_KEY_PASSWORD")?.trim()?.takeIf { it.isNotEmpty() }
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
    namespace = "ru.gsmbridge.client"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.gsmbridge.client"
        minSdk = 29
        targetSdk = 34
        versionCode = 25
        versionName = "1.1.0"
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
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val allowDebugRelease = (findProperty("allowDebugReleaseSigning")?.toString()?.equals("true", ignoreCase = true) == true)
            signingConfig = signingConfigs.findByName("release")
                ?: if (allowDebugRelease) signingConfigs.getByName("debug") else null
        }
    }

    afterEvaluate {
        val allowDebugRelease = (findProperty("allowDebugReleaseSigning")?.toString()?.equals("true", ignoreCase = true) == true)
        tasks.matching { it.name.contains("Release", ignoreCase = true) && (it.name.startsWith("assemble") || it.name.startsWith("bundle") || it.name.startsWith("package")) }.configureEach {
            doFirst {
                if (!hasReleaseKey && !allowDebugRelease) {
                    throw GradleException(
                        "Release signing key is missing. Configure TONE_KEYSTORE_* / keystore.properties or pass -PallowDebugReleaseSigning=true explicitly."
                    )
                }
            }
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
        getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/assets/cfWorker"))
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        isTransitive = true
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.13")
}

val syncCfWorkerAsset by tasks.registering(Copy::class) {
    from(File(repoRootDir, "cf-relay/src/index.js"))
    into(layout.buildDirectory.dir("generated/assets/cfWorker"))
    rename { "cf-relay-worker.js" }
}

tasks.named("preBuild") {
    dependsOn(syncCfWorkerAsset)
}
