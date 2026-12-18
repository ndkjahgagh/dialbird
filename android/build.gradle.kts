buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // C03: Pin R8 >= 8.13.25 to avoid AGP 8.10.1's bundled R8 8.10.24 register-allocation
        // miscompile when inlining StreamFieldCipher.Companion.newKey() into SyncRepository.
        classpath("com.android.tools:r8:8.13.25")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.androidx.room) apply false
    alias(libs.plugins.skie) apply false
}
