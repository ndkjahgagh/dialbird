import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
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

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.generateKotlin", "true")
}

val enableAbiSplits = providers.gradleProperty("dialbirdAbiSplits").orNull?.equals("true", ignoreCase = true) == true

android {
    namespace = "com.dialbird.app"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.dialbird.app"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 29
        targetSdk = 36
        versionCode = 320
        versionName = "3.2.0"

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
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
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
            if (!enableAbiSplits) {
                ndk {
                    abiFilters.clear()
                    abiFilters += "armeabi-v7a"
                    abiFilters += "arm64-v8a"
                    abiFilters += "x86_64"
                }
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

    kotlinOptions {
        jvmTarget = "17"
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

    sourceSets {
        getByName("androidTest").assets.srcDirs("$projectDir/schemas")
    }
}

composeCompiler {
    // State slicing (A2): treat read-only collections and a few immutable third-party value types
    // as stable so screens taking UI-state sub-objects can skip. See compose_stability.conf for
    // the immutability contract. Kotlin 2.0.21 only has the singular property; after a 2.1+
    // upgrade this becomes stabilityConfigurationFiles.add(...).
    stabilityConfigurationFile = layout.projectDirectory.file("compose_stability.conf")
}

dependencies {
    constraints {
        implementation("org.bouncycastle:bcprov-jdk18on:1.80") {
            because("G-L2: pin current BouncyCastle JCA provider for SMBJ")
        }
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.biometric)
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)
    implementation("androidx.window:window:1.3.0")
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
    implementation(libs.jellyfin.media3.ffmpeg)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.coil.compose)
    implementation(libs.zxing.core)
    implementation(libs.gson)
    implementation(libs.smbj)
    implementation(libs.slf4j.nop)
    implementation(libs.tukaani.xz)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(libs.junit)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.arch.core.testing)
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

// The keystore gate guards only the tasks that package or sign a shippable release artifact
// (APK/AAB, including per-ABI splits and universal APKs built from the bundle). Non-shipping
// release tasks such as lintRelease, testReleaseUnitTest and R8 (minifyReleaseWithR8) must run
// for contributors and CI without access to the private upload keystore.
val releaseShippingTaskNames = setOf(
    "assembleRelease",
    "bundleRelease",
    "packageRelease",
    "packageReleaseBundle",
    "packageReleaseUniversalApk",
    "signReleaseBundle",
    "validateSigningRelease",
)
fun isReleaseShippingTask(taskName: String): Boolean =
    taskName in releaseShippingTaskNames ||
        (taskName.startsWith("sign") && taskName.contains("Release"))

tasks.configureEach {
    if (isReleaseShippingTask(name)) {
        dependsOn(verifyReleaseBuildConfig)
    }
}
