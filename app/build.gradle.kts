import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

plugins { id("com.android.application") }

fun fetchVerifiedZip(zip: File, hash: String, url: String, offline: Boolean) {
    fun verified(file: File): Boolean {
        val sha = MessageDigest.getInstance("SHA-256")
        file.forEachBlock(65536) { bytes, size -> sha.update(bytes, 0, size) }
        return HexFormat.of().formatHex(sha.digest()) == hash
    }

    if (zip.isFile && verified(zip)) return
    check(!offline) { "Missing or corrupt $zip. Run this task without --offline." }
    Files.createDirectories(zip.parentFile.toPath())
    val download = File.createTempFile("download-", ".zip", zip.parentFile)
    try {
        val source = URI(url).toURL().openConnection()
        source.connectTimeout = 15000
        source.readTimeout = 60000
        source.getInputStream().use { input -> download.outputStream().use(input::copyTo) }
        check(verified(download)) { "${zip.name} checksum mismatch. Download not cached." }
        Files.move(download.toPath(), zip.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally {
        download.delete()
    }
}

val qvacVersion = "0.27.0"
tasks.register("prepareQvac") {
    description = "Populate the local QVAC Maven repository before building the app."
    val repo = rootProject.file("third_party/qvac-maven")
    val zip = rootProject.file(".gradle/qvac/qvac-sdk-android-vision-$qvacVersion-maven.zip")
    val contents = zipTree(zip)
    val offline = gradle.startParameter.isOffline
    doLast {
        val modules = mapOf("android-vision" to "aar", "kotlin" to "jar", "kotlin-android" to "aar")
        if (modules.all { (name, type) ->
            val id = "qvac-sdk-$name"
            val base = "io/tether/$id/$qvacVersion/$id-$qvacVersion"
            listOf("pom", "module", type).all { repo.resolve("$base.$it").isFile }
        }) return@doLast

        fetchVerifiedZip(zip, "75df94f4179b3952b06d19e576a09a7d0357340eedd79621b58a73806ac3f0f4",
            "https://github.com/tetherto/qvac/releases/download/sdk-v$qvacVersion/${zip.name}", offline)
        contents.visit {
            if (!isDirectory) {
                val target = repo.resolve(path)
                if (!target.exists()) copyTo(target)
            }
        }
    }
}

// QVAC requests v0.2.+ for both JitPack modules. Use the versions from the working Android build.
configurations.configureEach {
    resolutionStrategy.force(
        "com.github.holepunchto.bare-kit-kotlin:bare-kit-kotlin:v0.2.10",
        "com.github.holepunchto.bare-stow-host-kotlin:bare-stow-host-kotlin:v0.2.4"
    )
}

// Keep the pinned model out of Git, but inside every APK for offline wake detection.
val wakeModel = "vosk-model-small-en-us-0.15"
val wakeHash = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
val wakeZip = rootProject.file(".gradle/voice/$wakeModel.zip")
val wakeAssets = layout.buildDirectory.dir("generated/wakeAssets")
val fetchWakeModel = tasks.register("fetchWakeModel") {
    inputs.property("sha256", wakeHash)
    outputs.file(wakeZip)
    val offline = gradle.startParameter.isOffline
    doLast {
        fetchVerifiedZip(wakeZip, wakeHash, "https://alphacephei.com/vosk/models/$wakeModel.zip", offline)
    }
}
val prepareWakeAssets = tasks.register<Sync>("prepareWakeAssets") {
    dependsOn(fetchWakeModel)
    from(zipTree(wakeZip)) {
        include("$wakeModel/**")
        eachFile { path = "wake-en-us-0.15/" + path.removePrefix("$wakeModel/") }
        includeEmptyDirs = false
    }
    into(wakeAssets)
}
tasks.named("preBuild") { dependsOn(prepareWakeAssets) }

android {
    namespace = "com.dandroid"
    compileSdk = 37
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    // Package native libraries unchanged so builds match with or without the NDK.
    packaging.jniLibs.keepDebugSymbols += "**/*.so"
    defaultConfig {
        applicationId = "com.dandroid"
        minSdk = 33
        targetSdk = 37
        // CI release builds pass these (see .github/workflows/release.yml); local builds keep the defaults.
        versionCode = providers.environmentVariable("DANDROID_VERSION_CODE").orNull?.takeIf { it.isNotBlank() }?.toInt() ?: 26
        versionName = providers.environmentVariable("DANDROID_VERSION_NAME").orNull ?: "0.1.25"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
        assets.directories.add(wakeAssets.get().asFile.absolutePath)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("DANDROID_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("prototype") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("DANDROID_PASSWORD").get()
            keyAlias = "dandroid"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("prototype")
        }
        // Debug builds carry the Gemini key from the gitignored .env, so glasses voice needs no
        // pasting. Release builds never embed it.
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "GEMINI_API_KEY", "\"${envKey("GEMINI_API_KEY")}\"")
            buildConfigField("String", "FISHAUDIO_API_KEY", "\"${envKey("FISHAUDIO_API_KEY")}\"")
        }
        release {
            buildConfigField("String", "GEMINI_API_KEY", "\"\"")
            buildConfigField("String", "FISHAUDIO_API_KEY", "\"\"")
        }
    }
    buildFeatures { buildConfig = true }
}

fun envKey(name: String): String {
    val env = rootProject.file(".env")
    val fromFile = if (env.isFile) env.readLines().firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.trim()?.trim('"') else null
    val key = fromFile ?: providers.environmentVariable(name).orNull ?: ""
    check(key.all { it.isLetterOrDigit() || it in "._-" }) { "Unexpected characters in $name" }
    return key
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    // On-device Sico-GUI inference (offline mode).
    implementation("io.tether:qvac-sdk-android-vision:$qvacVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
