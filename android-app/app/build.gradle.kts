import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.gradle.api.GradleException
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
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
val allowDebugReleaseSigning =
    (findProperty("allowDebugReleaseSigning")?.toString()?.equals("true", ignoreCase = true) == true)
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
gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any {
        it.project == project && it.name.contains("Release", ignoreCase = false) &&
            (it.name.startsWith("assemble") || it.name.startsWith("package") || it.name.startsWith("bundle"))
    }
    if (buildingRelease && !hasReleaseKey && !allowDebugReleaseSigning) {
        throw GradleException(
            "Refusing to sign a release APK with the debug keystore. Configure keystore.properties or " +
                "TONE_KEYSTORE_* env vars, or pass -PallowDebugReleaseSigning=true explicitly."
        )
    }
}

val syncMagiskServiceResource = tasks.register<Copy>("syncMagiskServiceResource") {
    from(rootProject.file("../magisk-module/service.sh"))
    into(layout.buildDirectory.dir("generated/magiskResources"))
    rename { "tone_service.sh" }
}

android {
    namespace = "ru.gsmbridge.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.gsmbridge.app"
        minSdk = 29
        targetSdk = 29
        versionCode = 29
        versionName = "1.1.4"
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
            signingConfig = signingConfigs.findByName("release")
                ?: if (allowDebugReleaseSigning) signingConfigs.getByName("debug") else null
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
        getByName("main").resources.srcDir(syncMagiskServiceResource.map { it.destinationDir })
    }

    lint {
        // Distributed via Magisk priv-app / sideload, not Google Play; targetSdk=29 is intentional.
        disable += "ExpiredTargetSdkVersion"
    }
}

tasks.matching {
    it.name.startsWith("process") && it.name.endsWith("JavaRes")
}.configureEach {
    dependsOn(syncMagiskServiceResource)
}

// WebRTC 1.3.10 allocates Android's AudioTrack during initPlayout even when
// setAudioPlayout(false) is active. Replace that pre-call track on WebRTC's
// worker thread right before play() once the GSM call is ACTIVE.
abstract class PlayoutStartTransform : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == "org.webrtc.audio.WebRtcAudioTrack"

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            private var starts = 0

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "startPlayout" || descriptor != "()Z") return delegate
                starts++
                return object : MethodVisitor(Opcodes.ASM9, delegate) {
                    override fun visitCode() {
                        super.visitCode()
                        // this.audioTrack = AfterAnswerTrack.beforePlay(this, this.audioTrack)
                        val owner = "org/webrtc/audio/WebRtcAudioTrack"
                        val track = "Landroid/media/AudioTrack;"
                        repeat(3) { super.visitVarInsn(Opcodes.ALOAD, 0) }
                        super.visitFieldInsn(Opcodes.GETFIELD, owner, "audioTrack", track)
                        super.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "ru/gsmbridge/app/AfterAnswerTrack",
                            "beforePlay",
                            "(Ljava/lang/Object;${track})$track",
                            false
                        )
                        super.visitFieldInsn(Opcodes.PUTFIELD, owner, "audioTrack", track)
                    }

                    override fun visitMaxs(maxStack: Int, maxLocals: Int) {
                        super.visitMaxs(maxOf(3, maxStack), maxLocals)
                    }
                }
            }

            override fun visitEnd() {
                check(starts == 1) { "Unexpected WebRTC startPlayout implementation (found $starts)" }
                super.visitEnd()
            }
        }
}

androidComponents.onVariants { variant ->
    variant.instrumentation.transformClassesWith(
        PlayoutStartTransform::class.java,
        InstrumentationScope.ALL
    ) {}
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
