import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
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
    val debugGcHelperSrc = file("src/appleDebugFrameworkMain/kotlin")
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
        tvosArm64(),
        tvosSimulatorArm64(),
    ).forEach { target ->
        // Test-only AppleRuntimeGcHelper compiled into a standalone klib linked ONLY into DEBUG frameworks.
        val debugGcHelper = target.compilations.create("debugGcHelper") {
            defaultSourceSet.kotlin.srcDir(debugGcHelperSrc)
        }
        target.binaries.framework {
            baseName = "DialbirdCore"
            isStatic = false
            xcf.add(this)
            export(project.dependencies.project(":core-model"))
            export(project.dependencies.project(":core-player-api"))
            export(project.dependencies.project(":core-data"))
            if (buildType == NativeBuildType.DEBUG) {
                val gcCompile = debugGcHelper.compileTaskProvider
                linkTaskProvider.configure {
                    dependsOn(gcCompile)
                    toolOptions {
                        freeCompilerArgs.add(
                            gcCompile.flatMap { it.outputFile }.map { "-Xinclude=${it.absolutePath}" },
                        )
                    }
                }
            }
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

// A-CI-2: Device-only (iosArm64 + tvosArm64) Release XCFramework task for TestFlight,
// skipping simulator Release framework linking (~5-8 min saved per TestFlight build).
tasks.register<Exec>("assembleDialbirdCoreDeviceReleaseXCFramework") {
    group = "build"
    description = "Assembles device-only Release DialbirdCore.xcframework (iosArm64 + tvosArm64) for TestFlight."
    dependsOn("linkReleaseFrameworkIosArm64", "linkReleaseFrameworkTvosArm64")
    val iosFw = layout.buildDirectory.dir("bin/iosArm64/releaseFramework/DialbirdCore.framework")
    val tvosFw = layout.buildDirectory.dir("bin/tvosArm64/releaseFramework/DialbirdCore.framework")
    val outDir = layout.buildDirectory.dir("XCFrameworks/deviceRelease/DialbirdCore.xcframework")
    inputs.dir(iosFw)
    inputs.dir(tvosFw)
    outputs.dir(outDir)
    doFirst {
        val target = outDir.get().asFile
        target.deleteRecursively()
        target.parentFile.mkdirs()
        val args = mutableListOf(
            "xcodebuild", "-create-xcframework",
            "-framework", iosFw.get().asFile.absolutePath,
        )
        val iosDsym = iosFw.get().asFile.parentFile.resolve("DialbirdCore.framework.dSYM")
        if (iosDsym.isDirectory) {
            args.addAll(listOf("-debug-symbols", iosDsym.absolutePath))
        }
        args.addAll(listOf("-framework", tvosFw.get().asFile.absolutePath))
        val tvosDsym = tvosFw.get().asFile.parentFile.resolve("DialbirdCore.framework.dSYM")
        if (tvosDsym.isDirectory) {
            args.addAll(listOf("-debug-symbols", tvosDsym.absolutePath))
        }
        args.addAll(listOf("-output", target.absolutePath))
        commandLine(args)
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
