import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Optional local-only input. CI and ordinary source builds contain no accessory identity.
val localAuthenticationAssets = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR")
    .orNull?.let { file(it).canonicalFile }

android {
    namespace = "com.shilapi.xcertplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.shihab.diplay"
        minSdk = 23
        targetSdk = 37
        versionCode = 40
        versionName = "0.2.21"

    }


    localAuthenticationAssets?.let { sourceSets.getByName("main").assets.srcDir(it) }

    signingConfigs {
        create("release") {
            storeFile = file(
                providers.environmentVariable("ANDROID_KEYSTORE_PATH")
                    .getOrElse("missing-release-keystore.jks"),
            )
            storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").getOrElse("")
            keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").getOrElse("")
            keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").getOrElse("")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".hudtest"
            versionNameSuffix = "-hud-test"
        }
        release {
            optimization {
                enable = false
            }
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        // Backports java.util.function, CompletableFuture etc. for Android 6 (API 23).
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(project(":common"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.app.projected)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Builds the native cpbridge helper (dongle/android/cpbridge.c) into the main assets, so every APK
// (debug and release) can run the rooted-phone dongle connection mode (CarPlayTransport.DONGLE)
// instead of using a hand-pushed /data/local/tmp copy.
// Best effort: when no NDK is found (e.g. a CI host without the NDK) it logs and skips, and the APK
// simply builds without the helper. Settings then does not offer the dongle mode
// (DongleRootHost.isSupported), and the debug test screen reports a clear error.
val cpbridgeAbi = "arm64-v8a"
val cpbridgeSource = rootProject.file("dongle/android/cpbridge.c")
val cpbridgeOutput = layout.projectDirectory.file("src/main/assets/dongle/cpbridge-$cpbridgeAbi")
val cpbridgeNdkHome: String? = providers.environmentVariable("ANDROID_NDK_HOME").orNull
    ?: providers.environmentVariable("ANDROID_NDK_ROOT").orNull
val cpbridgeSdkDir: String? = providers.environmentVariable("ANDROID_HOME").orNull
    ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
    ?: rootProject.file("local.properties").takeIf { it.isFile }?.let { lp ->
        Properties().apply { lp.inputStream().use { load(it) } }.getProperty("sdk.dir")
    }
val cpbridgeHostIsWindows = org.gradle.internal.os.OperatingSystem.current().isWindows
val cpbridgeHostTag = when {
    cpbridgeHostIsWindows -> "windows-x86_64"
    org.gradle.internal.os.OperatingSystem.current().isMacOsX -> "darwin-x86_64"
    else -> "linux-x86_64"
}
val buildCpbridge by tasks.registering {
    // Hoist everything the action needs into local, serializable values so the stored task action
    // does not capture the build script (a configuration-cache requirement).
    val sourceFile = cpbridgeSource
    val outputFile = cpbridgeOutput.asFile
    val ndkHome = cpbridgeNdkHome
    val sdkDir = cpbridgeSdkDir
    val hostIsWindows = cpbridgeHostIsWindows
    val hostTag = cpbridgeHostTag
    group = "build"
    description = "Compile dongle/android/cpbridge.c into the main assets (needs the Android NDK)."
    inputs.file(sourceFile)
    outputs.file(outputFile)
    doLast {
        val exe = if (hostIsWindows) "clang.exe" else "clang"
        val ndkRoots = buildList {
            ndkHome?.let { add(File(it)) }
            sdkDir?.let { sdk ->
                val ndkDir = File(sdk, "ndk")
                if (ndkDir.isDirectory) {
                    ndkDir.listFiles()?.filter { it.isDirectory }?.sortedBy { f -> f.name }?.forEach { add(it) }
                }
            }
        }
        val clang = ndkRoots.reversed()
            .map { File(it, "toolchains/llvm/prebuilt/$hostTag/bin/$exe") }
            .firstOrNull { it.isFile }
        if (clang == null) {
            logger.warn("buildCpbridge: no Android NDK clang found; skipping. The dongle mode helper " +
                "will be absent from the debug APK. Set ANDROID_NDK_HOME to build it.")
            return@doLast
        }
        outputFile.parentFile.mkdirs()
        val process = ProcessBuilder(
            clang.absolutePath,
            "--target=aarch64-linux-android29",
            "-static", "-O2",
            "-o", outputFile.absolutePath,
            sourceFile.absolutePath,
        ).redirectErrorStream(true).start()
        val compileLog = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (code != 0) throw GradleException("buildCpbridge: clang failed ($code):\n$compileLog")
        logger.lifecycle("buildCpbridge: wrote ${outputFile.name}")
    }
}
// Every task that reads the main assets must run after the helper is written, or Gradle 9 fails
// the build for an undeclared dependency: asset packaging and the lint model/analysis of every
// variant (release builds run lintVital too).
tasks.matching { task ->
    val name = task.name
    (name.startsWith("merge") && name.endsWith("Assets")) ||
        (name.startsWith("lint") && name.contains("Analyze")) ||
        (name.startsWith("generate") && name.contains("Lint") && name.endsWith("ReportModel"))
}.configureEach { dependsOn(buildCpbridge) }

// No implicit import. Only the two explicitly selected local runtime assets are allowed.
val credentialAssets = files(android.sourceSets.flatMap { source ->
    source.assets.directories.map { directory ->
        fileTree(directory) {
            include("**/offline-mfi/**", "**/*.pk8", "**/*.p7b", "**/*.key",
                "**/*.pem", "**/*.p12", "**/*.pfx", "**/*.jks", "**/*.keystore")
        }
    }
})
val rejectBundledCredentials by tasks.registering {
    group = "verification"
    description = "Reject unexpected credential files in APK assets."
    val filesToCheck = credentialAssets
    val allowed = localAuthenticationAssets?.let { dir ->
        listOf("identity.pk8", "certificate.p7b").map { dir.resolve("offline-mfi/$it").canonicalFile }.toSet()
    } ?: emptySet()
    inputs.files(filesToCheck)
    doLast {
        check(allowed.all { it.isFile }) { "Explicit local authentication assets are incomplete" }
        val unexpected = filesToCheck.files.filter { it.canonicalFile !in allowed }
        check(unexpected.isEmpty()) { "Unexpected credential files in APK assets" }
    }
}
tasks.named("preBuild") { dependsOn(rejectBundledCredentials) }

// Car-test packages must be standalone. Keep ordinary source/CI builds identity-free.
val verifyStandaloneAuthentication by tasks.registering {
    group = "verification"
    description = "Require the explicit runtime authentication input for a standalone car-test APK."
    val directory = localAuthenticationAssets
    doLast {
        check(directory != null) {
            "Standalone car builds require DIPLAY_AUTH_ASSETS_DIR; assembleDebug alone is source-only."
        }
        check(listOf("identity.pk8", "certificate.p7b").all {
            directory.resolve("offline-mfi/$it").let { file -> file.isFile && file.length() > 0 }
        }) { "Standalone CarPlay authentication files are missing or empty" }
    }
}
tasks.named("preBuild") { mustRunAfter(verifyStandaloneAuthentication) }
tasks.register("assembleStandaloneDebug") {
    group = "build"
    description = "Build a standalone car-test APK with explicitly provisioned authentication."
    dependsOn(verifyStandaloneAuthentication, "assembleDebug")
}
