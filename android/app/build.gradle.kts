import com.android.build.api.variant.HostTestBuilder
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val keystoreProps = Properties()
val defaultLocalProps = File(System.getProperty("user.home"), ".dialbird-playstore-keystore/keystore.properties")
val keystorePropsFile = System.getenv("DIALBIRD_KEYSTORE_PROPS")
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: localProps.getProperty("release.keystore.props")
        ?.takeIf { it.isNotBlank() }
        ?.let { file(it) }
    ?: defaultLocalProps
if (keystorePropsFile.exists()) {
    keystorePropsFile.inputStream().use { keystoreProps.load(it) }
}

val enableAbiSplits = providers.gradleProperty("dialbirdAbiSplits").orNull?.equals("true", ignoreCase = true) == true
val debugAppIdSuffix = providers.gradleProperty("dialbirdDebugAppIdSuffix").orNull?.trim().orEmpty()
val customSeedFilePath = providers.gradleProperty("dialbirdCustomSeedFile").orNull?.trim().orEmpty()
val allowCustomSeedApk = providers.gradleProperty("dialbirdAllowCustomSeedApk").orNull?.equals("true", ignoreCase = true) == true
val customSeedAssetsDir = layout.buildDirectory.dir("generated/customSeedAssets")
// Single source of truth (android/gradle.properties); also feeds core-model DialbirdBuildConstants and the desktop packageVersion.
val dialbirdVersionName: String = providers.gradleProperty("dialbirdVersionName").get().trim()
val dialbirdVersionCode: Int = providers.gradleProperty("dialbirdVersionCode").get().trim().toInt()

android {
    namespace = "com.dialbird.app"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.dialbird.app"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = if (providers.gradleProperty("dialbirdApi28Preview").orNull == "true") 28 else 29
        targetSdk = 36
        versionCode = dialbirdVersionCode
        versionName = dialbirdVersionName
        buildConfigField("boolean", "HAS_CUSTOM_SEED", customSeedFilePath.isNotEmpty().toString())

        if (!enableAbiSplits) {
            ndk {
                abiFilters.clear()
                abiFilters += "armeabi-v7a"
                abiFilters += "arm64-v8a"
            }
        }
    }

    if (enableAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = false
            }
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }?.let {
                    storeFile = file(it)
                }
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // Every supported Android version verifies v2/v3, so the v1 JAR signature would only add size.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            if (providers.gradleProperty("dialbirdApi28Preview").orNull == "true") {
                versionNameSuffix = "-fire-tv-preview.1"
            }
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isPseudoLocalesEnabled = true
            if (debugAppIdSuffix.isNotEmpty()) {
                applicationIdSuffix = debugAppIdSuffix
            }
            if (!enableAbiSplits) {
                ndk {
                    abiFilters.clear()
                    abiFilters += "armeabi-v7a"
                    abiFilters += "arm64-v8a"
                    abiFilters += "x86_64"
                }
            }
        }

        // Exercise the production optimizer on test devices without changing release signing
        // or the app ID and data directory of an existing local candidate installation.
        if (providers.gradleProperty("dialbirdBuildCandidate").orNull == "true") {
            create("candidate") {
                initWith(getByName("release"))
                applicationIdSuffix = ".candidate"
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += "release"
                isDebuggable = false
                if (!enableAbiSplits) ndk.abiFilters += "x86_64"
            }
        }
    }

    androidResources {
        localeFilters += listOf("en", "es", "zh-rCN", "b+zh+Hans", "hi", "ar", "pt-rBR", "fr")
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "NewerVersionAvailable", "UnsafeOptInUsageError")
        error += setOf(
            "StringFormatMatches",
            "StringFormatCount",
            "RtlHardcoded",
            "MissingTranslation",
            "ExtraTranslation",
        )
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += "lib/*/libc++_shared.so"
            // Project JNI inputs carry the ARMv7 builds linked for 16 KiB pages.
            for (soname in listOf("libass.so", "libasskt.so", "libdovi_android.so", "libplayer.so")) {
                pickFirsts += "lib/armeabi-v7a/$soname"
            }
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.kotlin_module"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "DebugProbesKt.bin"
            excludes += "kotlin-tooling-metadata.json"
            excludes += "org/bouncycastle/pqc/**"
            excludes += "org/bouncycastle/x509/CertPathReviewerMessages*"
        }
    }

    testOptions {
        unitTests.all {
            it.systemProperty("dialbird.appDir", projectDir.absolutePath)
            it.systemProperty("dialbird.androidDir", rootProject.projectDir.absolutePath)
        }
    }

    sourceSets {
        getByName("androidTest").assets.directories.add("../core-data/schemas")
        if (providers.gradleProperty("dialbirdReleaseSourceOffer").orNull == "true") {
            getByName("release").assets.directories.add(rootProject.file(".gradle/lgpl/assets").absolutePath)
        }
        if (customSeedFilePath.isNotEmpty()) {
            getByName("main").assets.directories.add(customSeedAssetsDir.get().asFile.absolutePath)
        }
    }
}

composeCompiler {
    // State slicing (A2): treat read-only collections and a few immutable third-party value types
    // as stable so screens taking UI-state sub-objects can skip. See compose_stability.conf for
    // the immutability contract.
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_stability.conf"))
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-player-api"))
    implementation(project(":core-data"))
    implementation(project(":core-vm"))
    implementation(project(":shared-ui"))
    constraints {
        implementation(libs.bouncycastle.provider) {
            because("G-L2: pin current BouncyCastle JCA provider for SMBJ")
        }
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.biometric)
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)
    implementation(libs.androidx.window)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.extractor)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.session)
    implementation(files("libs/libmpv-lgpl-0.41.0-3.aar"))
    implementation(libs.exoplayer.hdr.utils) {
        exclude(group = "androidx.media3")
    }
    implementation(libs.libass.media)
    implementation(libs.libass.kt)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.coil3.compose)
    implementation(libs.coil3.network.okhttp)
    implementation(libs.zxing.core)
    implementation(libs.smbj)
    implementation(libs.slf4j.nop)
    implementation(libs.tukaani.xz)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(libs.junit)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.arch.core.testing)
}

val ensureLgplLibmpvAar = tasks.register("ensureLgplLibmpvAar") {
    val targetFile = layout.projectDirectory.file("libs/libmpv-lgpl-0.41.0-3.aar").asFile
    val expectedSha256 = "f5e44d6e4f6fb3db3785d088f4c2728e59d26b5642b8271a4717c19ebaa8a7ab"
    val downloadUrl = "https://github.com/kunai974/libmpv-android-lgpl/releases/download/aar-0.41.0-3/libmpv-lgpl-0.41.0-3.aar"

    outputs.file(targetFile)

    doLast {
        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        targetFile.parentFile?.mkdirs()
        var downloadedNow = false
        if (!targetFile.isFile || targetFile.length() == 0L) {
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.download.tmp")
            logger.lifecycle("Downloading LGPL libmpv AAR from $downloadUrl ...")
            try {
                URI(downloadUrl).toURL().openConnection().apply {
                    connectTimeout = 20_000
                    readTimeout = 120_000
                }.getInputStream().use { input ->
                    tmpFile.outputStream().buffered().use { output ->
                        input.copyTo(output)
                    }
                }
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                downloadedNow = true
            } catch (e: Exception) {
                tmpFile.delete()
                throw GradleException("Failed to download LGPL libmpv AAR from $downloadUrl: ${e.message}", e)
            }
        }

        val actualSha256 = sha256Hex(targetFile)
        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            if (downloadedNow) {
                targetFile.delete()
            }
            throw GradleException(
                "LGPL libmpv AAR SHA-256 mismatch at ${targetFile.path}! expected=$expectedSha256 actual=$actualSha256",
            )
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(ensureLgplLibmpvAar)
}

if (customSeedFilePath.isNotEmpty()) {
    val seedSourceFile = file(customSeedFilePath)
    if (!seedSourceFile.isFile) {
        throw GradleException("dialbirdCustomSeedFile does not exist: ${seedSourceFile.path}")
    }
    val prepareCustomSeedAssets = tasks.register<Copy>("prepareCustomSeedAssets") {
        from(seedSourceFile)
        into(customSeedAssetsDir)
        rename { "dialbird_custom_seed.json" }
    }
    tasks.matching {
        it.name == "preBuild" ||
            (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
            it.name.startsWith("lintAnalyze")
    }.configureEach {
        dependsOn(prepareCustomSeedAssets)
    }
} else {
    val purgeStaleCustomSeedOutputs = tasks.register("purgeStaleCustomSeedOutputs") {
        val seedAssetsDirFile = customSeedAssetsDir.get().asFile
        val apkOutputsDir = layout.buildDirectory.dir("outputs/apk").get().asFile
        val bundleOutputsDir = layout.buildDirectory.dir("outputs/bundle").get().asFile
        doLast {
            if (seedAssetsDirFile.exists()) {
                seedAssetsDirFile.deleteRecursively()
            }
            for (rootDir in listOf(apkOutputsDir, bundleOutputsDir)) {
                if (!rootDir.isDirectory) continue
                rootDir.walkTopDown()
                    .filter { it.isFile && (it.extension.equals("apk", ignoreCase = true) || it.extension.equals("aab", ignoreCase = true)) }
                    .forEach { archiveFile ->
                        val hasSeed = runCatching {
                            ZipFile(archiveFile).use { zf ->
                                zf.entries().asSequence().any { entry ->
                                    entry.name.substringAfterLast('/').equals("dialbird_custom_seed.json", ignoreCase = true)
                                }
                            }
                        }.getOrDefault(false)
                        if (hasSeed) {
                            val parent = archiveFile.parentFile
                            archiveFile.delete()
                            if (parent != null && parent.isDirectory) {
                                val remainingApks = parent.listFiles { f -> f.isFile && f.extension.equals("apk", ignoreCase = true) }
                                if (remainingApks != null && remainingApks.isEmpty()) {
                                    File(parent, "output-metadata.json").delete()
                                }
                            }
                        }
                    }
            }
        }
    }
    tasks.matching {
        it.name == "preBuild" ||
            (it.name.startsWith("merge") && it.name.endsWith("Assets"))
    }.configureEach {
        dependsOn(purgeStaleCustomSeedOutputs)
    }
}

val verifyNoUnintendedCustomSeed = tasks.register("verifyNoUnintendedCustomSeed") {
    val hasSeed = customSeedFilePath.isNotEmpty()
    val allowSeedApk = allowCustomSeedApk
    doLast {
        if (hasSeed && !allowSeedApk) {
            throw GradleException(
                "Refusing to package release artifact with -PdialbirdCustomSeedFile set without explicit -PdialbirdAllowCustomSeedApk=true.",
            )
        }
    }
}

val verifyNoBundleCustomSeed = tasks.register("verifyNoBundleCustomSeed") {
    val hasSeed = customSeedFilePath.isNotEmpty()
    doLast {
        if (hasSeed) {
            throw GradleException("Play Store App Bundles (AAB) must NEVER be built with -PdialbirdCustomSeedFile!")
        }
    }
}

val verifyReleaseBuildConfig = tasks.register("verifyReleaseBuildConfig") {
    doLast {
        if (!keystorePropsFile.exists()) {
            throw GradleException("Release build requires DIALBIRD_KEYSTORE_PROPS, local.properties release.keystore.props, or ~/.dialbird-playstore-keystore/keystore.properties.")
        }
        val requiredKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        val missing = requiredKeys.filter { keystoreProps.getProperty(it).isNullOrBlank() }
        if (missing.isNotEmpty()) {
            throw GradleException("Release keystore.properties is missing required keys: ${missing.joinToString(", ")}")
        }
        val storePath = keystoreProps.getProperty("storeFile").trim()
        if (!file(storePath).isFile) {
            throw GradleException("Release keystore file does not exist at configured storeFile path.")
        }
    }
}

// The keystore & custom-seed gates guard ALL tasks that package, assemble, bundle, sign, or
// publish a shippable release or candidate artifact — including per-ABI split tasks
// (e.g. assembleArm64-v8aRelease, packageArm64-v8aRelease, validateSigningArm64-v8aRelease,
// assembleCandidate, packageCandidate) and universal APKs built from the bundle.
// Non-shipping release tasks such as lintRelease, testReleaseUnitTest, and minifyReleaseWithR8
// must run for contributors and CI without access to the private upload keystore.
fun isShippingTaskPrefix(taskName: String): Boolean =
    taskName.startsWith("assemble") ||
        (taskName.startsWith("package") && !taskName.endsWith("Resources") && !taskName.endsWith("Assets")) ||
        (
            taskName.startsWith("bundle") &&
                !taskName.endsWith("ClassesToCompileJar") &&
                !taskName.endsWith("ClassesToRuntimeJar") &&
                !taskName.endsWith("LocalLintAar") &&
                !taskName.endsWith("Resources")
        ) ||
        taskName.startsWith("sign") ||
        taskName.startsWith("validateSigning") ||
        taskName.startsWith("publish")

fun isReleaseShippingTask(taskName: String): Boolean =
    isShippingTaskPrefix(taskName) &&
        taskName.contains("Release") &&
        !taskName.contains("UnitTest") &&
        !taskName.contains("AndroidTest")

fun isCandidateShippingTask(taskName: String): Boolean =
    isShippingTaskPrefix(taskName) &&
        taskName.contains("Candidate") &&
        !taskName.contains("UnitTest") &&
        !taskName.contains("AndroidTest")

androidComponents {
    // AGP only enables unit tests for the instrumented build type by default.
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
    if (customSeedFilePath.isNotEmpty() && allowCustomSeedApk) {
        onVariants { variant ->
            variant.outputs.forEach { output ->
                val current = output.outputFileName.get()
                if (current.startsWith("app-")) {
                    output.outputFileName.set("app-custom-seed-" + current.removePrefix("app-"))
                }
            }
        }
    }

    onVariants(selector().withBuildType("release")) { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercase() }
        tasks.matching { task ->
            isShippingTaskPrefix(task.name) &&
                task.name.contains(capName) &&
                !task.name.contains("UnitTest") &&
                !task.name.contains("AndroidTest")
        }.configureEach {
            dependsOn(verifyReleaseBuildConfig, verifyNoUnintendedCustomSeed)
        }
    }
    onVariants(selector().withBuildType("candidate")) { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercase() }
        tasks.matching { task ->
            isShippingTaskPrefix(task.name) &&
                task.name.contains(capName) &&
                !task.name.contains("UnitTest") &&
                !task.name.contains("AndroidTest")
        }.configureEach {
            dependsOn(verifyNoUnintendedCustomSeed)
        }
    }
}

tasks.configureEach {
    if (customSeedFilePath.isNotEmpty() &&
        (name.contains("Bundle", ignoreCase = true) || name.startsWith("bundle", ignoreCase = true))
    ) {
        dependsOn(verifyNoBundleCustomSeed)
    }
    if (isReleaseShippingTask(name)) {
        dependsOn(verifyReleaseBuildConfig, verifyNoUnintendedCustomSeed)
    } else if (isCandidateShippingTask(name)) {
        dependsOn(verifyNoUnintendedCustomSeed)
    }
}
