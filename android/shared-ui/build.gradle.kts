import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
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
        namespace = "com.dialbird.shared.ui"
        compileSdk {
            version = release(37) { minorApiLevel = 2 }
        }
        withHostTest {}
        minSdk = if (providers.gradleProperty("dialbirdApi28Preview").orNull == "true") 28 else 29
        androidResources.enable = true
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core-model"))
            api(project(":core-player-api"))
            api(project(":core-data"))
            api(project(":core-vm"))
            implementation(libs.cmp.runtime)
            implementation(libs.cmp.runtime.saveable)
            implementation(libs.cmp.foundation)
            implementation(libs.cmp.material3)
            implementation(libs.cmp.ui)
            api(libs.cmp.components.resources)
            api(libs.coil3.compose)
        }
        getByName("jvmAndAndroidMain") {
            dependencies {
                api(libs.coil3.network.okhttp)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
            }
        }
        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.appcompat)
            implementation(libs.androidx.lifecycle.runtime.ktx)
            implementation(libs.androidx.lifecycle.runtime.compose)
            implementation(libs.androidx.biometric)
            implementation(libs.androidx.window)
            implementation(libs.kotlinx.coroutines.android)
        }
        jvmMain.dependencies {
            implementation(libs.cmp.material)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.cmp.ui.test)
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "com.dialbird.shared.ui.generated.resources"
    generateResClass = always
}

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("app/compose_stability.conf"))
}
