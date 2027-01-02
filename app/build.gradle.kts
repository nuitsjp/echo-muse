import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val appVersion = "0.2.0"
val appVersionParts = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(appVersion)
    ?.groupValues?.drop(1)?.map(String::toInt)
    ?: error("appVersion must be X.Y.Z: $appVersion")
check(appVersionParts.all { it in 0..99 }) { "Each appVersion segment must be 0..99: $appVersion" }
val appVersionCode = appVersionParts[0] * 10_000 + appVersionParts[1] * 100 + appVersionParts[2]
check(appVersionCode >= 1) { "appVersionCode must be >= 1: $appVersion" }

val museGadgetSdkVersion = "v0.5.1"
val customWakeVersion = "v0.2.4"
// Unreleased main commits pinned on JitPack until formal SemVer release tags are published.
val museGadgetSdkArtifact = "6fb8620c48"
val customWakeArtifact = "1a066fdaa9"
val ortVersion = "1.24.3"

// Fetch immutable openWakeWord ONNX feature-extraction models & ONNX Runtime notices at build time
// so the app runs 100% offline on the device without bundling third-party ONNX weights in the library AAR.
val wakeAssets = layout.buildDirectory.dir("generated/wakeAssets")
val prepareWakeAssets = tasks.register("prepareWakeAssets") {
    val base = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"
    val ort = "https://raw.githubusercontent.com/microsoft/onnxruntime/v$ortVersion"
    val files = mapOf(
        "melspectrogram.onnx" to ("$base/melspectrogram.onnx" to
            "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f"),
        "embedding_model.onnx" to ("$base/embedding_model.onnx" to
            "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f"),
        "onnxruntime-LICENSE.txt" to ("$ort/LICENSE" to
            "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c"),
        "onnxruntime-ThirdPartyNotices.txt" to ("$ort/ThirdPartyNotices.txt" to
            "0e07b95f3a8d6230037707c5c4a2b554d12c4cb67369669ac255635528ffcee2"),
    )
    val offline = gradle.startParameter.isOffline
    val dir = wakeAssets.get().dir("wake").asFile
    val cache = rootProject.file(".gradle/wake-assets")
    inputs.property("assets", files.toString())
    outputs.dir(dir)
    doLast {
        dir.deleteRecursively()
        dir.mkdirs()
        cache.mkdirs()
        for ((name, source) in files) {
            val (url, sha) = source
            val cached = cache.resolve(sha)
            val bytes = if (cached.isFile) cached.readBytes() else {
                check(!offline) { "Build once online to acquire $name" }
                URI(url).toURL().openConnection().apply {
                    connectTimeout = 15000
                    readTimeout = 60000
                }.getInputStream().use { it.readBytes() }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            check(digest.joinToString("") { "%02x".format(it) } == sha) { "Invalid SHA-256 for $name" }
            if (!cached.isFile) cached.writeBytes(bytes)
            dir.resolve(name).writeBytes(bytes)
        }
    }
}

tasks.named("preBuild") { dependsOn(prepareWakeAssets) }

android {
    namespace = "jp.nuits.echomuse"
    compileSdk = 35
    sourceSets["main"].assets.directories.add(wakeAssets.get().asFile.absolutePath)

    defaultConfig {
        applicationId = "jp.nuits.echomuse"
        minSdk = 28
        targetSdk = 34
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("String", "APP_VERSION", "\"v$appVersion\"")
        buildConfigField("String", "MUSE_GADGET_SDK_VERSION", "\"$museGadgetSdkVersion\"")
        buildConfigField("String", "CUSTOM_WAKE_VERSION", "\"$customWakeVersion\"")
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

tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn("mergeDebugAssets")
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareWakeAssets)
    systemProperty(
        "echomuse.mergedWakeAssetsDir",
        layout.buildDirectory.dir("intermediates/assets/debug/mergeDebugAssets/wake").get().asFile.absolutePath,
    )
    systemProperty("echomuse.generatedWakeAssetsDir", wakeAssets.get().dir("wake").asFile.absolutePath)
    for (prop in listOf("wake.captures.dir", "wake.analysis.out", "wake.analysis.thresholds")) {
        System.getProperty(prop)?.let { systemProperty(prop, it) }
    }
    if (System.getProperty("wake.captures.dir") != null) {
        testLogging { showStandardStreams = true }
        outputs.upToDateWhen { false }
    }
}

dependencies {
    implementation("com.github.nuitsjp:echo-muse-custom-wake:$customWakeArtifact")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkArtifact")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$museGadgetSdkArtifact")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testRuntimeOnly("com.microsoft.onnxruntime:onnxruntime:$ortVersion")
}
