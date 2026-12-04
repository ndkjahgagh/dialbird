import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-player-api"))
    implementation(project(":core-data"))
    implementation(project(":core-vm"))
    implementation(project(":shared-ui"))
    implementation(project(":dvr-agent"))

    implementation(compose.desktop.currentOs)
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.material3)
    implementation(compose.ui)
    implementation(compose.components.resources)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.okhttp)
    implementation(libs.zxing.core)
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.coroutines.swing)
}

val repoRootDir = rootProject.layout.projectDirectory.asFile.parentFile

fun resolveCachedMpvDir(): File? = listOf(
    File(repoRootDir, "windows/.tools/mpv-lgpl"),
    File(repoRootDir, "spikes/windows-mpv-dvr/.tools/mpv-lgpl"),
).firstOrNull { File(it, "libmpv-2.dll").isFile }

fun resolveCachedTestMediaDir(): File? = listOf(
    File(repoRootDir, "windows/test-media"),
    File(repoRootDir, "spikes/windows-mpv-dvr/test-media"),
).firstOrNull { it.isDirectory }

compose.desktop {
    application {
        mainClass = "com.dialbird.app.windows.desktop.DesktopMainKt"
        jvmArgs("-Xmx1536m")

        nativeDistributions {
            targetFormats(TargetFormat.AppImage)
            packageName = "DialbirdDesktop"
            packageVersion = "1.0.0"
            vendor = "Dialbird"
            description = "Dialbird Live TV, Multi-View & DVR for Windows"
            includeAllModules = false
            modules(
                "java.base",
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                "java.net.http",
                "java.security.jgss",
                "java.sql",
                "java.xml",
                "jdk.crypto.ec",
                "jdk.unsupported",
            )
            windows {
                dirChooser = true
                perUserInstall = true
                val ico = File(repoRootDir, "windows/packaging/Assets/DialbirdDesktop.ico")
                if (ico.isFile) {
                    iconFile.set(ico)
                }
            }
        }
    }
}

val stageDesktopJpackageInput by tasks.registering(Sync::class) {
    dependsOn(tasks.named("jar"), ":dvr-agent:jar")
    into(layout.buildDirectory.dir("jpackage-input"))
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
    val licensesDir = file("src/main/resources/licenses")
    if (licensesDir.isDirectory) {
        from(licensesDir) {
            into("licenses")
        }
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    resolveCachedMpvDir()?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
    resolveCachedTestMediaDir()?.let { dir ->
        systemProperty("dialbird.testMedia.dir", dir.absolutePath)
    }
}

tasks.withType<JavaExec>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    resolveCachedMpvDir()?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
}
