import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val museGadgetSdkVersion = "v0.4.0"

// Speaker model for voice match: 3D-Speaker CAM++ (Apache-2.0), fetched at build time and pinned by hash.
val speakerModelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/" +
    "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
val speakerModelSha256 = "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b"

abstract class DownloadSpeakerModel : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun download() {
        val part = File(temporaryDir, "speaker.onnx")
        val connection = URI(url.get()).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 60_000
        }
        connection.getInputStream().use { input -> part.outputStream().use { input.copyTo(it) } }
        val actual = MessageDigest.getInstance("SHA-256").digest(part.readBytes()).joinToString("") { "%02x".format(it) }
        check(actual == sha256.get()) { "Speaker model checksum mismatch: $actual" }
        part.copyTo(outputDir.file("speaker.onnx").get().asFile, overwrite = true)
        part.delete()
    }
}

val downloadSpeakerModel = tasks.register<DownloadSpeakerModel>("downloadSpeakerModel") {
    url.set(speakerModelUrl)
    sha256.set(speakerModelSha256)
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(downloadSpeakerModel, DownloadSpeakerModel::outputDir)
}

android {
    namespace = "jp.nuits.echomuse"
    compileSdk = 35

    defaultConfig {
        applicationId = "jp.nuits.echomuse"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "SPEAKER_MODEL_SHA256", "\"$speakerModelSha256\"")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "MUSE_GADGET_SDK_VERSION", "\"$museGadgetSdkVersion\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkVersion")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$museGadgetSdkVersion")
    // Later versions embed a Microsoft telemetry endpoint. Check before upgrading.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
