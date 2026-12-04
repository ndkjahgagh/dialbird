import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

group = "com.dialbird.windows.spike"
version = "0.1.0"

kotlin {
    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xexpect-actual-classes")
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.androidx.room.runtime)
            implementation(libs.androidx.sqlite.bundled)
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(compose.material3)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.jna)
                implementation(libs.jna.platform)
            }
        }
    }
}

dependencies {
    add("kspDesktop", libs.androidx.room.compiler)
}

room {
    schemaDirectory("$projectDir/schemas")
}

compose.desktop {
    application {
        mainClass = "com.dialbird.windows.spike.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.AppImage)
            packageName = "DialbirdDesktop"
            packageVersion = "1.0.0"
        }
    }
}

val desktopJarTask = tasks.named<Jar>("desktopJar")
val jpackageInputDir = layout.buildDirectory.dir("jpackage-input")
val jpackageMetaDir = layout.buildDirectory.dir("jpackage-meta")
val appImageOutDir = layout.buildDirectory.dir("app-image")

val stageAppLibs by tasks.registering(Sync::class) {
    dependsOn(desktopJarTask)
    val runtimeCfg = configurations.named("desktopRuntimeClasspath")
    from(desktopJarTask.map { it.archiveFile })
    from(runtimeCfg)
    from(project.file(".tools/mpv-lgpl/libmpv-2.dll"))
    into(jpackageInputDir)
}

val generateLauncherProps by tasks.registering {
    dependsOn(desktopJarTask)
    val mainJarName = desktopJarTask.map { it.archiveFile.get().asFile.name }
    val outFile = jpackageMetaDir.map { it.file("agent-launcher.properties") }
    inputs.property("mainJarName", mainJarName)
    outputs.file(outFile)
    doLast {
        val f = outFile.get().asFile
        f.parentFile.mkdirs()
        f.writeText(
            """
            main-class=com.dialbird.windows.spike.agent.DvrAgentMainKt
            main-jar=${mainJarName.get()}
            win-console=true
            """.trimIndent() + "\n"
        )
    }
}

val createSpikeAppImage by tasks.registering(Exec::class) {
    dependsOn(stageAppLibs, generateLauncherProps)
    val javaHome = System.getProperty("java.home")
    val jpackageExe = file("$javaHome/bin/jpackage.exe")
    val mainJarName = desktopJarTask.map { it.archiveFile.get().asFile.name }
    val inputDirFile = jpackageInputDir.get().asFile
    val outDirFile = appImageOutDir.get().asFile
    val agentPropsFile = jpackageMetaDir.get().file("agent-launcher.properties").asFile

    inputs.dir(jpackageInputDir)
    inputs.file(agentPropsFile)
    outputs.dir(appImageOutDir)

    doFirst {
        if (!jpackageExe.isFile) {
            error("jpackage.exe not found at ${jpackageExe.absolutePath}")
        }
        val targetAppDir = File(outDirFile, "DialbirdDesktop")
        if (targetAppDir.exists()) {
            targetAppDir.deleteRecursively()
        }
        outDirFile.mkdirs()

        commandLine(
            jpackageExe.absolutePath,
            "--type", "app-image",
            "--name", "DialbirdDesktop",
            "--app-version", "1.0.0",
            "--vendor", "DialbirdSpike",
            "--input", inputDirFile.absolutePath,
            "--dest", outDirFile.absolutePath,
            "--main-jar", mainJarName.get(),
            "--main-class", "com.dialbird.windows.spike.MainKt",
            "--add-launcher", "dialbird-dvr-agent=${agentPropsFile.absolutePath}",
            "--java-options", "-Xmx1536m",
            "--java-options", "-XX:+UseG1GC"
        )
    }
}

val printRuntimeClasspath by tasks.registering {
    dependsOn(desktopJarTask)
    doLast {
        val cp = listOf(desktopJarTask.get().archiveFile.get().asFile.absolutePath) +
            configurations.named("desktopRuntimeClasspath").get().files.map { it.absolutePath }
        val cpFile = layout.buildDirectory.file("runtime-classpath.txt").get().asFile
        cpFile.parentFile.mkdirs()
        cpFile.writeText(cp.joinToString(";"))
        println("Wrote classpath (${cp.size} entries) to ${cpFile.absolutePath}")
    }
}
