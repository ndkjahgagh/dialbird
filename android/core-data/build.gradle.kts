import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

room {
    schemaDirectory("$projectDir/schemas")
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") {
                withAndroidTarget()
                withJvm()
            }
        }
    }

    jvmToolchain(17)

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()
    tvosArm64()
    tvosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":core-model"))
            api(project(":core-player-api"))
            api(libs.androidx.room.runtime)
            implementation(libs.ktor.http)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.okio)
            implementation(libs.kotlinx.atomicfu)
        }
        val jvmAndAndroidMain by getting {
            dependencies {
                api(libs.okhttp)
                implementation(libs.smbj)
                implementation(libs.tukaani.xz)
                implementation(libs.zxing.core)
            }
        }
        androidMain.dependencies {
            // Android keeps SMBJ's SLF4J output silent; desktop routes it to java.util.logging (jvmMain).
            implementation(libs.slf4j.nop)
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.security.crypto)
            implementation(libs.kotlinx.coroutines.android)
        }
        jvmMain.dependencies {
            // Desktop UI + DVR agent: SLF4J -> java.util.logging -> rotating <dataDir>/Logs files (DesktopDiagnosticsLogging).
            implementation(libs.slf4j.jdk14)
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.jna)
            implementation(libs.jna.platform)
        }
        appleMain.dependencies {
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.darwin)
            implementation(libs.androidx.sqlite.bundled)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.okio.fakefilesystem)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.androidx.sqlite.bundled)
        }
    }
}

android {
    namespace = "com.dialbird.core.data"
    compileSdk = 36

    defaultConfig {
        minSdk = if (providers.gradleProperty("dialbirdApi28Preview").orNull == "true") 28 else 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    constraints {
        for (configName in listOf(
            "implementation",
            "jvmAndAndroidMainImplementation",
            "androidMainImplementation",
            "jvmMainImplementation",
        )) {
            add(configName, "org.bouncycastle:bcprov-jdk18on:1.80") {
                because("G-L2: pin current BouncyCastle JCA provider for SMBJ")
            }
        }
    }
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspJvm", libs.androidx.room.compiler)
    add("kspIosArm64", libs.androidx.room.compiler)
    add("kspIosSimulatorArm64", libs.androidx.room.compiler)
    add("kspTvosArm64", libs.androidx.room.compiler)
    add("kspTvosSimulatorArm64", libs.androidx.room.compiler)
}
