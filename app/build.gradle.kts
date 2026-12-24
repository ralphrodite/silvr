import org.gradle.internal.os.OperatingSystem
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.silvr"
    compileSdk = 37

    val localSdk = rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { stream ->
        Properties().apply { load(stream) }.getProperty("sdk.dir")
    }
    val sdkRoot = sequenceOf(localSdk, System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
        .firstNotNullOfOrNull { it?.takeIf(String::isNotBlank)?.let(::file)?.takeIf { d -> d.isDirectory } }
    val defaultNdk = ndkVersion?.takeIf { it.isNotBlank() }?.let { v -> sdkRoot?.resolve("ndk/$v") }
    if (defaultNdk == null || !defaultNdk.isDirectory) {
        val envNdk = sequenceOf("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT")
            .mapNotNull { System.getenv(it)?.let(::file) }
            .firstOrNull { it.resolve("toolchains/llvm").isDirectory }
        val installedNdk = sdkRoot?.resolve("ndk")
            ?.listFiles()
            ?.filter { it.isDirectory && it.resolve("toolchains/llvm").isDirectory }
            ?.maxByOrNull { it.name }
        (envNdk ?: installedNdk)?.let { dir ->
            val srcProps = dir.resolve("source.properties")
            if (srcProps.isFile) {
                val rev = srcProps.inputStream().use { stream ->
                    Properties().apply { load(stream) }.getProperty("Pkg.Revision")
                }
                if (!rev.isNullOrBlank()) ndkVersion = rev
            }
            ndkPath = dir.absolutePath
        }
    }

    defaultConfig {
        applicationId = "app.silvr"
        minSdk = 29
        targetSdk = 36
        versionCode = providers.environmentVariable("APP_VERSION_CODE").orNull
            ?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        versionName = providers.environmentVariable("APP_VERSION_NAME").orNull
            ?.takeIf(String::isNotBlank) ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Silvr's film engine (libnegs.so) is arm64-only; skip unused x86/armeabi-v7a dependency libs.
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Release signing: prefers local keystore.properties (gitignored) or CI env vars,
            // falling back to the SDK debug key for local sideloaded development builds.
            val keystore = rootProject.file("keystore.properties")
            val envStore = System.getenv("SIGNING_STORE_FILE")?.takeIf(String::isNotBlank)
            when {
                keystore.exists() -> {
                    val props = Properties().apply { keystore.inputStream().use { load(it) } }
                    signingConfig = signingConfigs.create("release") {
                        storeFile = rootProject.file(props.getProperty("storeFile"))
                        storePassword = props.getProperty("storePassword")
                        keyAlias = props.getProperty("keyAlias")
                        keyPassword = props.getProperty("keyPassword")
                        enableV2Signing = true
                        enableV3Signing = true
                    }
                }
                envStore != null -> {
                    signingConfig = signingConfigs.create("release") {
                        storeFile = file(envStore)
                        storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                        keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                        keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                        enableV2Signing = true
                        enableV3Signing = true
                    }
                }
                else -> {
                    // Local dev builds: SDK debug key keeps roll data across debug/release installs.
                    signingConfig = signingConfigs.getByName("debug")
                }
            }
        }
        // Unminified AOT build for fast on-device iteration: non-debuggable so Android runs full
        // ART AOT speed (matching release RAW HDR merge speed), without R8 or resource shrinking.
        // Signed with the debug key so it installs over debug/personal release keeping the roll.
        create("fastRelease") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = false
        resValues = false
        aidl = false
        shaders = false
    }

    androidResources {
        // Border scans (34 MB), LUT PNGs, and optional drop-in shutter WAVs are kept uncompressed.
        noCompress += listOf("png", "wav")
    }

    lint {
        ignoreTestSources = true
        checkDependencies = false
        checkReleaseBuilds = false
    }

    testOptions {
        // android.util.Log and friends return defaults in JVM unit tests instead of throwing.
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        // The film engine (jniLibs/arm64-v8a/libnegs.so) is a program, not a library: it
        // must be extracted to nativeLibraryDir, the one app location Android lets us run.
        // Cargo already strips it (`strip = true` in third_party/negs/Cargo.toml), so skip
        // AGP's redundant 15 MB strip and symbol extraction passes.
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libnegs.so"
        }
    }
}

/**
 * Copies the negs data the engine reads (profiles, spectral tables, border scans) into the
 * APK's assets under negs/, with the engine's licences under negs/licenses/.
 */
abstract class NegsData : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val data: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val engineLicense: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rawlerLicense: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun copy() {
        fs.sync {
            from(data) { include("profiles/**", "luts/**", "filters/**", "presets/**", "borders/**", "*.txt") }
            from(engineLicense) { into("licenses"); rename { "negs-GPL-3.0.txt" } }
            from(rawlerLicense) { into("licenses"); rename { "rawler-LGPL-2.1.txt" } }
            into(outputDir.dir("negs"))
        }
        // A fingerprint of the data, so the app re-copies it only when it changed.
        val root = outputDir.dir("negs").get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }.forEach { file ->
            digest.update(file.relativeTo(root).invariantSeparatorsPath.toByteArray())
            digest.update(file.readBytes())
        }
        root.resolve("data.stamp").writeText(digest.digest().joinToString("") { byte -> "%02x".format(byte) })
    }
}

val negsData = tasks.register<NegsData>("negsData") {
    data.set(layout.projectDirectory.dir("../third_party/negs/data"))
    engineLicense.set(layout.projectDirectory.file("../third_party/negs/LICENSE"))
    rawlerLicense.set(layout.projectDirectory.file("../third_party/negs/vendor/rawler/LICENSE"))
}

// Opt-in slim dev assets (`-PslimAssets=true`, or `"-Psilvr.slimAssets=true"`): omits 62 MB of
// static negs data from debug/fastRelease APKs so on-device iteration reuses already-unpacked
// files/negs-data/ (see NegsEngine.unpackData). Full `release` builds always bundle everything.
val slimAssets = providers.gradleProperty("slimAssets")
    .orElse(providers.gradleProperty("silvr.slimAssets"))
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

androidComponents {
    onVariants { variant ->
        if (!slimAssets || variant.buildType == "release") {
            variant.sources.assets?.addGeneratedSourceDirectory(negsData, NegsData::outputDir)
        }
    }
}

/** Rebuilds the native arm64 film engine (Rust). Run after modifying third_party/negs. */
tasks.register<Exec>("buildEngine") {
    workingDir = rootProject.projectDir
    if (OperatingSystem.current().isWindows) {
        commandLine("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "tools/build/build_engine.ps1")
    } else {
        commandLine("bash", "tools/build/build_engine.sh")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    // Android's org.json is a stub on the JVM; unit tests need the real one.
    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
