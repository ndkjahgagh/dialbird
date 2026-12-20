import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.skie)
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") {
                withCompilations { it.target.name == "android" }
                withJvm()
            }
        }
    }

    jvmToolchain(17)

    android {
        namespace = "com.dialbird.core.vm"
        compileSdk {
            version = release(37) { minorApiLevel = 2 }
        }
        withHostTest {}
        minSdk = if (providers.gradleProperty("dialbirdApi28Preview").orNull == "true") 28 else 29
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    val xcf = XCFramework("DialbirdCore")
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
        tvosArm64(),
        tvosSimulatorArm64(),
    ).forEach { target ->
        target.binaries.framework {
            baseName = "DialbirdCore"
            isStatic = false
            xcf.add(this)
            export(project.dependencies.project(":core-model"))
            export(project.dependencies.project(":core-player-api"))
            export(project.dependencies.project(":core-data"))
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core-model"))
            api(project(":core-player-api"))
            api(project(":core-data"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.okio)
            implementation(libs.kotlinx.atomicfu)
        }
        getByName("jvmAndAndroidMain") {
            dependencies {
                api(libs.okhttp)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.androidx.sqlite.bundled)
        }
    }
}

// H46: Embed DialbirdCore PrivacyInfo.xcprivacy into every assembled XCFramework slice.
tasks.matching {
    it.name.startsWith("assembleDialbirdCore") && it.name.endsWith("XCFramework")
}.configureEach {
    val privacyManifest = rootProject.file("../apple/DialbirdCore/PrivacyInfo.xcprivacy")
    val xcfRoot = layout.buildDirectory.dir("XCFrameworks")
    doLast {
        if (privacyManifest.isFile) {
            xcfRoot.get().asFile.walkTopDown()
                .filter { it.isDirectory && it.name == "DialbirdCore.framework" }
                .forEach { fwDir ->
                    privacyManifest.copyTo(fwDir.resolve("PrivacyInfo.xcprivacy"), overwrite = true)
                }
        }
    }
}
