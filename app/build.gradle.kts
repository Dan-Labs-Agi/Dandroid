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
    namespace = "com.dash"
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
        versionCode = providers.environmentVariable("DASH_VERSION_CODE").orNull?.takeIf { it.isNotBlank() }?.toInt() ?: 27
        versionName = providers.environmentVariable("DASH_VERSION_NAME").orNull ?: "0.1.26"
        ndk { abiFilters += "arm64-v8a" }
        // For comparing builds: DASH_EFFORT=low sends that reasoning effort with every step. Normally the model decides.
        buildConfigField("String", "STEP_EFFORT", "\"${providers.environmentVariable("DASH_EFFORT").orNull?.takeIf { it in setOf("none", "low", "medium", "high") }.orEmpty()}\"")
        buildConfigField("String", "IOS_WAITLIST_URL", "\"${envKey("IOS_WAITLIST_URL", "._-=:/?&%#+~")}\"")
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
        // Debug builds carry these keys from the gitignored .env, so nobody has to paste one.
        // Release builds never embed them.
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "CLERK_PUBLISHABLE_KEY", "\"${envKey("CLERK_PUBLISHABLE_KEY", "._-=$")}\"")
            buildConfigField("String", "GEMINI_API_KEY", "\"${envKey("GEMINI_API_KEY")}\"")
            buildConfigField("String", "OPENROUTER_API_KEY", "\"${envKey("OPENROUTER_API_KEY")}\"")
            buildConfigField("String", "FISHAUDIO_API_KEY", "\"${envKey("FISHAUDIO_API_KEY")}\"")
            buildConfigField("String", "FIREWORKS_API_KEY", "\"${envKey("FIREWORKS_API_KEY")}\"")
            buildConfigField("String", "SARVAM_API_KEY", "\"${envKey("SARVAM_API_KEY")}\"")
        }
        release {
            // The production Clerk instance, clerk.danlab.dev. Publishable keys are public: they only
            // name that host.
            buildConfigField("String", "CLERK_PUBLISHABLE_KEY", "\"pk_live_Y2xlcmsuZGFubGFiLmRldiQ\"")
            buildConfigField("String", "GEMINI_API_KEY", "\"\"")
            buildConfigField("String", "OPENROUTER_API_KEY", "\"\"")
            buildConfigField("String", "FISHAUDIO_API_KEY", "\"\"")
            buildConfigField("String", "FIREWORKS_API_KEY", "\"\"")
            buildConfigField("String", "SARVAM_API_KEY", "\"\"")
        }
    }
    buildFeatures { buildConfig = true }
}

fun envKey(name: String, symbols: String = "._-"): String {
    val env = rootProject.file(".env")
    val fromFile = if (env.isFile) env.readText().removePrefix("\uFEFF").lines().firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.trim()?.trim('"')?.ifEmpty { null } else null
    val key = fromFile ?: providers.environmentVariable(name).orNull ?: ""
    check(key.all { it.isLetterOrDigit() || it in symbols }) { "Unexpected characters in $name" }
    return key
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 1.5.1 and later need a newer Kotlin compiler than this project uses.
    implementation("com.clerk:clerk-android-api:1.5.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
