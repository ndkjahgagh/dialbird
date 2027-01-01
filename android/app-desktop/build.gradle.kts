import java.util.zip.ZipFile
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.internal.os.OperatingSystem
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

// Compose 1.13's JetBrains runtime forwarding JARs contain only metadata, but
// have the same filenames as the AndroidX implementations in jpackage's flat input.
configurations.implementation {
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime")
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime-saveable")
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-player-api"))
    implementation(project(":core-data"))
    implementation(project(":core-vm"))
    implementation(project(":shared-ui"))
    implementation(project(":dvr-agent"))

    implementation(libs.cmp.runtime)
    implementation(libs.cmp.runtime.saveable)
    implementation(libs.cmp.foundation)
    implementation(libs.cmp.material3)
    implementation(libs.cmp.ui)
    implementation(libs.cmp.components.resources)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.coroutines.swing)
}

// Modular desktop build helpers (canonical GPL scanner, Linux/macOS native inventory & notice rewriting, JAR trimming).
apply(from = "gradle/desktop-lgpl-scanner.gradle.kts")
apply(from = "gradle/desktop-native-inventory.gradle.kts")
apply(from = "gradle/desktop-jar-trimming.gradle.kts")

@Suppress("UNCHECKED_CAST")
val repoRootDir = extra["repoRootDir"] as File?
@Suppress("UNCHECKED_CAST")
val findGplMarkersInBinary = extra["findGplMarkersInBinary"] as (File) -> List<String>
@Suppress("UNCHECKED_CAST")
val expectedMpvLibraryNames = extra["expectedMpvLibraryNames"] as (OperatingSystem) -> List<String>
@Suppress("UNCHECKED_CAST")
val candidateMpvDirs = extra["candidateMpvDirs"] as (OperatingSystem) -> List<File>
@Suppress("UNCHECKED_CAST")
val resolveCachedMpvFile = extra["resolveCachedMpvFile"] as (OperatingSystem) -> File?
@Suppress("UNCHECKED_CAST")
val resolveCachedMpvDir = extra["resolveCachedMpvDir"] as (OperatingSystem) -> File?
@Suppress("UNCHECKED_CAST")
val runLinuxNativeClosureArray = extra["runLinuxNativeClosure"] as (Array<String>) -> List<String>
@Suppress("UNCHECKED_CAST")
val resolveNativeDependencyClosure = extra["resolveNativeDependencyClosure"] as (File, OperatingSystem) -> List<File>
@Suppress("UNCHECKED_CAST")
val packagedMpvLibraries = extra["packagedMpvLibraries"] as (OperatingSystem) -> List<File>
@Suppress("UNCHECKED_CAST")
val finalizeStagedLinuxMpvDir = extra["finalizeStagedLinuxMpvDir"] as (File, Boolean) -> Unit
@Suppress("UNCHECKED_CAST")
val finalizeStagedMacMpvDir = extra["finalizeStagedMacMpvDir"] as (File) -> Unit

@Suppress("UNCHECKED_CAST")
val normalizeNativeArch = extra["normalizeNativeArch"] as (String?) -> String
@Suppress("UNCHECKED_CAST")
val generateLinuxNativeInventoryJson = extra["generateLinuxNativeInventoryJson"] as
    (File, File, String, String, String?, Map<String, Map<*, *>>?) -> List<Triple<String, String, String>>
@Suppress("UNCHECKED_CAST")
val generateMacNativeInventoryJson = extra["generateMacNativeInventoryJson"] as
    (File, File, String, String, String?) -> List<Triple<String, String, String>>
@Suppress("UNCHECKED_CAST")
val rewriteStagedNoticesForLinux = extra["rewriteStagedNoticesForLinux"] as (File, String) -> Unit
@Suppress("UNCHECKED_CAST")
val rewriteStagedNoticesForMac = extra["rewriteStagedNoticesForMac"] as (File, String) -> Unit
@Suppress("UNCHECKED_CAST")
val verifyStagedOsLicenses = extra["verifyStagedOsLicenses"] as (File, OperatingSystem, String, Boolean) -> Unit
@Suppress("UNCHECKED_CAST")
val loadLinuxPinnedSha256Set = extra["loadLinuxPinnedSha256Set"] as () -> Map<String, Map<*, *>>?
@Suppress("UNCHECKED_CAST")
val verifyAndWriteLinuxSourceOfferIfProvided = extra["verifyAndWriteLinuxSourceOfferIfProvided"] as (File) -> Unit
@Suppress("UNCHECKED_CAST")
val verifyAndWriteMacSourceOfferIfProvided = extra["verifyAndWriteMacSourceOfferIfProvided"] as (File) -> Unit

val linuxReleaseChannelUrl = extra["linuxReleaseChannelUrl"] as String
val linuxSourceArchivePattern = extra["linuxSourceArchivePattern"] as String?
val linuxSourceMaterialsZip = extra["linuxSourceMaterialsZip"] as String?
val linuxSourceMaterialsSha256 = extra["linuxSourceMaterialsSha256"] as String?
val linuxSourceUrl = extra["linuxSourceUrl"] as String?
val linuxRequirePinnedInventory = extra["linuxRequirePinnedInventory"] as Boolean
val linuxNativeInventoryFile = extra["linuxNativeInventoryFile"] as File?

val macosReleaseChannelUrl = extra["macosReleaseChannelUrl"] as String
val macosSourceArchivePattern = extra["macosSourceArchivePattern"] as String?
val macosSourceMaterialsZip = extra["macosSourceMaterialsZip"] as String?
val macosSourceMaterialsSha256 = extra["macosSourceMaterialsSha256"] as String?
val macosSourceUrl = extra["macosSourceUrl"] as String?

val desktopRuntimeJars = extra["desktopRuntimeJars"] as FileCollection
val repackagedDesktopJars = extra["repackagedDesktopJars"] as FileCollection
val trimmedDesktopJars = extra["trimmedDesktopJars"] as FileCollection
@Suppress("UNCHECKED_CAST")
val verifyPackagedDesktopJars = extra["verifyPackagedDesktopJars"] as (Collection<File>) -> Unit
@Suppress("UNCHECKED_CAST")
val stripLinuxLibrary = extra["stripLinuxLibrary"] as (File, File) -> Unit

fun runLinuxNativeClosure(vararg args: String): List<String> = runLinuxNativeClosureArray(arrayOf(*args))

fun resolveCachedTestMediaDir(): File? = repoRootDir?.let { root ->
    listOf(
        File(root, "windows/.tools/test-media"),
        File(root, "windows/test-media"),
    ).firstOrNull { it.isDirectory }
}

// Render from the same vector paths as AWT using the configured JDK, without external image tools.
val desktopArtworkDir = layout.buildDirectory.dir("generated/desktop-artwork")
val artworkLauncher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
val generateDesktopArtwork = tasks.register<Exec>("generateDesktopArtwork") {
    val generator = layout.projectDirectory.file("src/packaging/java/GenerateDesktopArtwork.java")
    val renderer = tasks.named<JavaCompile>("compileJava").flatMap { it.destinationDirectory }
    inputs.file(generator)
    inputs.dir(renderer)
    outputs.dir(desktopArtworkDir)
    commandLine(
        artworkLauncher.get().executablePath.asFile.absolutePath,
        "-Djava.awt.headless=true",
        "-cp", renderer.get().asFile.absolutePath,
        generator.asFile.absolutePath,
        desktopArtworkDir.get().asFile.absolutePath,
    )
}

compose.desktop {
    application {
        mainClass = "com.dialbird.app.windows.desktop.DesktopMainKt"
        jvmArgs("-Xmx1536m", "-Dfile.encoding=UTF-8")
        if (OperatingSystem.current().isWindows) {
            // Enable the Java Access Bridge (jdk.accessibility) so screen readers can reach the Compose UI
            // without the user running `jabswitch -enable`. Windows only: the provider does not exist elsewhere.
            jvmArgs("-Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge")
        }

        nativeDistributions {
            val os = OperatingSystem.current()
            val hostFormats = when {
                os.isMacOsX -> listOf(TargetFormat.Dmg, TargetFormat.Pkg)
                os.isWindows -> emptyList()
                os.isLinux -> listOf(TargetFormat.Deb, TargetFormat.Rpm)
                else -> emptyList()
            }
            if (hostFormats.isNotEmpty()) {
                targetFormats(*hostFormats.toTypedArray())
            }
            packageName = "DialbirdDesktop"
            // Single source of truth: android/gradle.properties (dialbirdVersionName).
            packageVersion = providers.gradleProperty("dialbirdVersionName").get().trim()
            vendor = "Dialbird"
            description = "Dialbird Live TV, Multi-View & DVR for Desktop"
            appResourcesRootDir.set(layout.buildDirectory.dir("desktop-app-resources"))
            includeAllModules = false
            modules(
                "java.base",
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                "java.security.jgss",
                "java.xml",
                "jdk.charsets",
                "jdk.crypto.ec",
                // Java Access Bridge (NVDA/JAWS/Narrator) and SunMSCAPI "Windows-ROOT" KeyStore exist only in Windows JDKs.
                *(if (os.isWindows) arrayOf("jdk.accessibility", "jdk.crypto.mscapi") else emptyArray()),
                "jdk.localedata",
                "jdk.unsupported",
            )
            windows {
                dirChooser = true
                perUserInstall = true
                iconFile.set(desktopArtworkDir.map { it.file("DialbirdDesktop.ico") })
            }
            macOS {
                bundleID = "com.dialbird.desktop"
                packageName = "DialbirdDesktop"
                iconFile.set(desktopArtworkDir.map { it.file("DialbirdDesktop.icns") })
                val macEntitlements = project.file("src/main/packaging/macos-entitlements.plist")
                if (macEntitlements.isFile) {
                    entitlementsFile.set(macEntitlements)
                    runtimeEntitlementsFile.set(macEntitlements)
                }
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>Dialbird discovers and streams from HDHomeRun, Plex, Dispatcharr, Jellyfin, and LAN DVR devices on your local network.</string>
                        <key>NSBonjourServices</key>
                        <array>
                            <string>_dialbird-dvr._tcp</string>
                            <string>_dialbird-clone._tcp</string>
                            <string>_googlecast._tcp</string>
                        </array>
                    """.trimIndent()
                }
            }
            linux {
                packageName = "dialbird-desktop"
                iconFile.set(desktopArtworkDir.map { it.file("DialbirdDesktop.png") })
            }
        }
    }
}

// Single source of truth for shared runtime assets: android/app/src/main/assets plus canonical GPL marker JSON.
val desktopBundledAssetNames = listOf("default_sports_config.json", "lan_editor.html", "lan_remote.html")
val desktopBundledAssetFiles = desktopBundledAssetNames.map { rootProject.file("app/src/main/assets/$it") }
val canonicalGplMarkersFile = rootProject.file("scripts/gpl-prohibited-markers.json")

tasks.named<ProcessResources>("processResources") {
    from(desktopBundledAssetFiles) {
        into("dialbird")
    }
    from(canonicalGplMarkersFile) {
        into("dialbird")
    }
    doFirst {
        val missing = (desktopBundledAssetFiles + canonicalGplMarkersFile).filter { !it.isFile || it.length() <= 0L }
        if (missing.isNotEmpty()) {
            throw GradleException("Missing shared desktop asset(s): ${missing.joinToString { it.absolutePath }}")
        }
    }
}

val verifyDesktopBundledAssets = tasks.register("verifyDesktopBundledAssets") {
    group = "verification"
    description = "Verifies the desktop jar contains dialbird/default_sports_config.json, dialbird/lan_editor.html, dialbird/lan_remote.html, and dialbird/gpl-prohibited-markers.json."
    val jarTask = tasks.named<Jar>("jar")
    dependsOn(jarTask)
    inputs.files(jarTask.map { it.archiveFile })
    doLast {
        val jarFile = jarTask.get().archiveFile.get().asFile
        val expectedAssets = desktopBundledAssetNames + "gpl-prohibited-markers.json"
        val entries = ZipFile(jarFile).use { zip ->
            expectedAssets.associateWith { name -> zip.getEntry("dialbird/$name")?.size ?: -1L }
        }
        val bad = entries.filterValues { it <= 0L }.keys
        if (bad.isNotEmpty()) {
            throw GradleException(
                "REFUSING TO PACKAGE: ${jarFile.name} is missing bundled asset(s): ${bad.joinToString { "dialbird/$it" }}",
            )
        }
        logger.lifecycle("Desktop bundled assets verified in ${jarFile.name}: ${entries.keys.joinToString { "dialbird/$it" }}")
    }
}

// -----------------------------------------------------------------------------
// License verification, LGPL preflight & platform-specific resource staging
// -----------------------------------------------------------------------------

val desktopPackageVersion: String = providers.gradleProperty("dialbirdVersionName").get().trim()

val desktopNoticesName = "THIRD-PARTY-NOTICES.txt"
val commonDesktopLicenseFiles = listOf(
    desktopNoticesName,
    "Apache-2.0.txt",
    "LGPL-2.1.txt",
    "LGPL-3.0.txt",
    "LGPL-3.0-GPL-reference.txt",
    "OFL-IBM-Plex-Sans.txt",
)
val windowsNativeInventoryFileName = "WINDOWS-NATIVE-INVENTORY.json"
val linuxNativeInventoryFileName = "LINUX-NATIVE-INVENTORY.json"
val macosNativeInventoryFileName = "MACOS-NATIVE-INVENTORY.json"
val linuxNativeOfferFileName = "LINUX-NATIVE-SOURCE-OFFER.txt"
val macosNativeOfferFileName = "MACOS-NATIVE-SOURCE-OFFER.txt"
val requiredDesktopLicenseFiles = commonDesktopLicenseFiles + listOf(
    windowsNativeInventoryFileName,
    linuxNativeOfferFileName,
    macosNativeOfferFileName,
)

val verifyDesktopLicenses = tasks.register("verifyDesktopLicenses") {
    group = "verification"
    description = "Verifies all required desktop open-source license and inventory files exist and GPL-3.0.txt is absent."
    doLast {
        val licensesDir = file("src/main/resources/licenses")
        if (!licensesDir.isDirectory) {
            throw GradleException("Required desktop licenses directory missing: ${licensesDir.absolutePath}")
        }
        val forbiddenGpl = File(licensesDir, "GPL-3.0.txt")
        if (forbiddenGpl.exists() || licensesDir.listFiles()?.any { it.name.equals("GPL-3.0.txt", ignoreCase = true) } == true) {
            throw GradleException("REFUSING TO PACKAGE: Forbidden GPL-3.0.txt found at ${forbiddenGpl.absolutePath}")
        }
        for (req in requiredDesktopLicenseFiles) {
            val f = File(licensesDir, req)
            if (!f.isFile || f.length() <= 0L) {
                throw GradleException("Missing or empty required desktop license file: ${f.absolutePath}")
            }
        }
        val noticesFile = File(licensesDir, "THIRD-PARTY-NOTICES.txt")
        val noticesText = noticesFile.readText(Charsets.UTF_8)
        if (noticesText.contains("TODO(", ignoreCase = true) ||
            noticesText.contains("TODO:", ignoreCase = true) ||
            noticesText.contains("release blocker", ignoreCase = true)
        ) {
            throw GradleException("REFUSING TO PACKAGE: Unresolved TODO or release blocker found in ${noticesFile.absolutePath}")
        }
        if (!noticesText.contains("https://github.com/ndkjahgagh/dialbird/releases")) {
            throw GradleException("REFUSING TO PACKAGE: Expected release channel URL missing in ${noticesFile.absolutePath}")
        }
        if (!noticesText.contains("WINDOWS-NATIVE-INVENTORY.json")) {
            throw GradleException("REFUSING TO PACKAGE: Expected WINDOWS-NATIVE-INVENTORY.json reference missing in ${noticesFile.absolutePath}")
        }
        logger.lifecycle("Desktop licenses verified (${requiredDesktopLicenseFiles.size} required files present, zero GPL-3.0.txt, notices clean).")
    }
}

val verifyLgplMpvPreflight = tasks.register("verifyLgplMpvPreflight") {
    group = "verification"
    description = "Verifies LGPL libmpv discovery and absence of GPL markers for the host desktop OS."
    dependsOn(verifyDesktopLicenses)
    doLast {
        val os = OperatingSystem.current()
        val allowMissing = providers.gradleProperty("dialbird.requireBundledMpv")
            .orNull?.equals("false", ignoreCase = true) == true
        val resolved = resolveCachedMpvFile(os)
        if (resolved == null) {
            val expected = expectedMpvLibraryNames(os).joinToString(" or ")
            val searched = candidateMpvDirs(os).joinToString(", ") { it.absolutePath }
            val msg = "LGPL libmpv preflight ($os): $expected not found. Searched: $searched. " +
                "Set -Pdialbird.mpv.dir=<dir> / DIALBIRD_MPV_DIR or stage under ${os.familyName.lowercase()}/.tools/mpv-lgpl."
            if (!allowMissing) {
                throw GradleException(msg)
            } else {
                logger.lifecycle("WARNING: $msg")
            }
            return@doLast
        }
        val filesToScan = resolveNativeDependencyClosure(resolved, os)
        for (libFile in filesToScan) {
            val gplMarkers = findGplMarkersInBinary(libFile)
            if (gplMarkers.isNotEmpty()) {
                throw GradleException(
                    "REFUSING TO PACKAGE: Found forbidden GPL/nonfree marker(s) ${gplMarkers.joinToString(", ")} in ${libFile.absolutePath}",
                )
            }
        }
        logger.lifecycle(
            "LGPL libmpv preflight passed ($os): ${resolved.absolutePath} " +
                "(scanned ${filesToScan.size} closure library file(s): ${filesToScan.joinToString(", ") { it.name }})",
        )
    }
}

val stagePackagedMpvResources = tasks.register<Sync>("stagePackagedMpvResources") {
    if (OperatingSystem.current().isLinux) {
        inputs.property("requirePinnedInventory", linuxRequirePinnedInventory)
        linuxNativeInventoryFile?.let { inputs.file(it) }
        linuxSourceMaterialsZip?.let { inputs.file(File(it)) }
    } else if (OperatingSystem.current().isMacOsX) {
        macosSourceMaterialsZip?.let { inputs.file(File(it)) }
    }
    dependsOn(verifyLgplMpvPreflight, verifyDesktopLicenses)
    inputs.property("packageVersion", desktopPackageVersion)
    inputs.property("linuxReleaseChannelUrl", linuxReleaseChannelUrl)
    inputs.property("linuxSourceArchivePattern", linuxSourceArchivePattern ?: "")
    inputs.property("linuxSourceUrl", linuxSourceUrl ?: "")
    inputs.property("linuxSourceSha", linuxSourceMaterialsSha256 ?: "")
    inputs.property("macosReleaseChannelUrl", macosReleaseChannelUrl)
    inputs.property("macosSourceArchivePattern", macosSourceArchivePattern ?: "")
    inputs.property("macosSourceUrl", macosSourceUrl ?: "")
    inputs.property("macosSourceSha", macosSourceMaterialsSha256 ?: "")
    val os = OperatingSystem.current()
    val osSubdir = when {
        os.isWindows -> "windows"
        os.isMacOsX -> "macos"
        else -> "linux"
    }
    into(layout.buildDirectory.dir("desktop-app-resources/$osSubdir"))
    from(provider { packagedMpvLibraries(os) })
    if (os.isWindows) {
        from(file("src/main/resources/licenses/$windowsNativeInventoryFileName")) {
            into("licenses")
        }
    } else if (os.isLinux) {
        from(file("src/main/resources/licenses/$linuxNativeOfferFileName")) {
            into("licenses")
        }
    } else if (os.isMacOsX) {
        from(file("src/main/resources/licenses/$macosNativeOfferFileName")) {
            into("licenses")
        }
    }
    doLast {
        val osLicDir = File(destinationDir, "licenses")
        if (os.isLinux) {
            val pins = loadLinuxPinnedSha256Set()
            finalizeStagedLinuxMpvDir(destinationDir, pins != null)
            verifyAndWriteLinuxSourceOfferIfProvided(File(osLicDir, linuxNativeOfferFileName))
            generateLinuxNativeInventoryJson(
                destinationDir,
                File(osLicDir, linuxNativeInventoryFileName),
                desktopPackageVersion,
                linuxReleaseChannelUrl,
                linuxSourceArchivePattern,
                pins,
            )
        } else if (os.isMacOsX) {
            finalizeStagedMacMpvDir(destinationDir)
            verifyAndWriteMacSourceOfferIfProvided(File(osLicDir, macosNativeOfferFileName))
            generateMacNativeInventoryJson(
                destinationDir,
                File(osLicDir, macosNativeInventoryFileName),
                desktopPackageVersion,
                macosReleaseChannelUrl,
                macosSourceArchivePattern,
            )
        }
        verifyStagedOsLicenses(osLicDir, os, "desktop-app-resources/$osSubdir/licenses", false)
    }
}

val desktopNoticesSource = file("src/main/resources/licenses/$desktopNoticesName")
val desktopNoticesOutput = layout.buildDirectory.file("generated/desktop-notices/$desktopNoticesName")
val desktopHostOs = OperatingSystem.current()
val generateDesktopNotices = tasks.register("generateDesktopNotices") {
    inputs.file(desktopNoticesSource)
    inputs.property("desktopHostOs", System.getProperty("os.name"))
    inputs.property("releaseChannelUrl", if (desktopHostOs.isMacOsX) macosReleaseChannelUrl else linuxReleaseChannelUrl)
    outputs.file(desktopNoticesOutput)
    doLast {
        val output = desktopNoticesOutput.get().asFile
        desktopNoticesSource.copyTo(output, overwrite = true)
        when {
            desktopHostOs.isLinux -> rewriteStagedNoticesForLinux(output, linuxReleaseChannelUrl)
            desktopHostOs.isMacOsX -> rewriteStagedNoticesForMac(output, macosReleaseChannelUrl)
            else -> Unit
        }
    }
}

sourceSets.named("main") {
    resources.exclude("licenses/$desktopNoticesName")
}
tasks.named<ProcessResources>("processResources") {
    from(generateDesktopNotices) { into("licenses") }
}

fun verifyDesktopNoticeCopies(jarFile: File, staged: File) {
    val expected = desktopNoticesOutput.get().asFile.readBytes()
    require(expected.isNotEmpty() && staged.readBytes().contentEquals(expected)) {
        "Desktop notices differ from the generated resource: $staged"
    }
    ZipFile(jarFile).use { zip ->
        val path = "licenses/$desktopNoticesName"
        val entry = zip.entries().asSequence().singleOrNull { it.name == path }
            ?: throw GradleException("Expected exactly one $path in $jarFile")
        require(zip.getInputStream(entry).use { it.readBytes() }.contentEquals(expected)) {
            "Desktop JAR notices differ from $staged"
        }
    }
}

val stagePackagedLicenseResources = tasks.register<Sync>("stagePackagedLicenseResources") {
    dependsOn(verifyDesktopLicenses)
    into(layout.buildDirectory.dir("desktop-app-resources/common/licenses"))
    from(generateDesktopNotices)
    from(file("src/main/resources/licenses")) {
        include(commonDesktopLicenseFiles)
        exclude(windowsNativeInventoryFileName, linuxNativeOfferFileName, macosNativeOfferFileName, desktopNoticesName)
    }
    doLast {
        for (req in commonDesktopLicenseFiles) {
            val staged = File(destinationDir, req)
            if (!staged.isFile || staged.length() <= 0L) {
                throw GradleException("Missing or empty staged license file in desktop-app-resources/common/licenses: ${staged.absolutePath}")
            }
        }
        for (osSpecific in listOf(windowsNativeInventoryFileName, linuxNativeOfferFileName, macosNativeOfferFileName)) {
            val forbidden = File(destinationDir, osSpecific)
            if (forbidden.exists()) {
                throw GradleException(
                    "REFUSING TO PACKAGE: $osSpecific must not be staged in common/licenses: ${forbidden.absolutePath}",
                )
            }
        }
    }
}

val stagedDesktopNotices = layout.buildDirectory.file("desktop-app-resources/common/licenses/$desktopNoticesName")
val desktopAppJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
verifyDesktopBundledAssets.configure {
    dependsOn(stagePackagedLicenseResources)
    inputs.file(stagedDesktopNotices)
    doLast {
        verifyDesktopNoticeCopies(desktopAppJar.get().asFile, stagedDesktopNotices.get().asFile)
    }
}

val stageDesktopJpackageInput = tasks.register<Sync>("stageDesktopJpackageInput") {
    dependsOn(generateDesktopArtwork)
    if (OperatingSystem.current().isLinux) {
        inputs.property("requirePinnedInventory", linuxRequirePinnedInventory)
        linuxNativeInventoryFile?.let { inputs.file(it) }
        linuxSourceMaterialsZip?.let { inputs.file(File(it)) }
    } else if (OperatingSystem.current().isMacOsX) {
        macosSourceMaterialsZip?.let { inputs.file(File(it)) }
    }
    dependsOn(tasks.named("jar"), ":dvr-agent:jar", verifyLgplMpvPreflight, verifyDesktopLicenses, verifyDesktopBundledAssets)
    inputs.property("packageVersion", desktopPackageVersion)
    inputs.property("linuxReleaseChannelUrl", linuxReleaseChannelUrl)
    inputs.property("linuxSourceArchivePattern", linuxSourceArchivePattern ?: "")
    inputs.property("linuxSourceUrl", linuxSourceUrl ?: "")
    inputs.property("linuxSourceSha", linuxSourceMaterialsSha256 ?: "")
    inputs.property("macosReleaseChannelUrl", macosReleaseChannelUrl)
    inputs.property("macosSourceArchivePattern", macosSourceArchivePattern ?: "")
    inputs.property("macosSourceUrl", macosSourceUrl ?: "")
    inputs.property("macosSourceSha", macosSourceMaterialsSha256 ?: "")
    into(layout.buildDirectory.dir("jpackage-input"))
    from(tasks.named("jar"))
    from(desktopRuntimeJars - repackagedDesktopJars)
    from(trimmedDesktopJars)
    from(stagePackagedLicenseResources) { into("licenses") }
    val os = OperatingSystem.current()
    if (os.isWindows) {
        from(file("src/main/resources/licenses/$windowsNativeInventoryFileName")) {
            into("licenses")
        }
    } else if (os.isLinux) {
        from(file("src/main/resources/licenses/$linuxNativeOfferFileName")) {
            into("licenses")
        }
        from(provider { packagedMpvLibraries(os) })
    } else if (os.isMacOsX) {
        from(file("src/main/resources/licenses/$macosNativeOfferFileName")) {
            into("licenses")
        }
        from(provider { packagedMpvLibraries(os) })
    } else {
        from(provider { packagedMpvLibraries(os) })
    }
    doLast {
        val stagedLicDir = File(destinationDir, "licenses")
        if (os.isLinux) {
            val pins = loadLinuxPinnedSha256Set()
            finalizeStagedLinuxMpvDir(destinationDir, pins != null)
            verifyAndWriteLinuxSourceOfferIfProvided(File(stagedLicDir, linuxNativeOfferFileName))
            generateLinuxNativeInventoryJson(
                destinationDir,
                File(stagedLicDir, linuxNativeInventoryFileName),
                desktopPackageVersion,
                linuxReleaseChannelUrl,
                linuxSourceArchivePattern,
                pins,
            )
        } else if (os.isMacOsX) {
            finalizeStagedMacMpvDir(destinationDir)
            verifyAndWriteMacSourceOfferIfProvided(File(stagedLicDir, macosNativeOfferFileName))
            generateMacNativeInventoryJson(
                destinationDir,
                File(stagedLicDir, macosNativeInventoryFileName),
                desktopPackageVersion,
                macosReleaseChannelUrl,
                macosSourceArchivePattern,
            )
        }
        verifyPackagedDesktopJars(destinationDir.listFiles().orEmpty().toList())
        verifyDesktopNoticeCopies(
            File(destinationDir, desktopAppJar.get().asFile.name),
            File(stagedLicDir, desktopNoticesName),
        )
        verifyStagedOsLicenses(stagedLicDir, os, "jpackage-input/licenses", true)
    }
}

// Dedicated -Xmx384m headless `dialbird-dvr-agent` jpackage launcher for Linux & macOS (parity with Windows build-msix.ps1).
val unixDvrAgentLauncherPropsFile = layout.buildDirectory.file("packaging/dialbird-dvr-agent.properties")
val writeUnixDvrAgentLauncherProps = tasks.register("writeUnixDvrAgentLauncherProps") {
    group = "build"
    description = "Writes jpackage --add-launcher properties for the headless -Xmx384m dialbird-dvr-agent launcher on Linux/macOS."
    inputs.property("isMacOsX", desktopHostOs.isMacOsX)
    outputs.file(unixDvrAgentLauncherPropsFile)
    doLast {
        val out = unixDvrAgentLauncherPropsFile.get().asFile
        out.parentFile.mkdirs()
        val extraMacFlag = if (desktopHostOs.isMacOsX) " -Dapple.awt.UIElement=true" else ""
        out.writeText(
            "main-class=com.dialbird.app.windows.agent.DvrAgentMainKt\n" +
                "java-options=-Dfile.encoding=UTF-8 -Xmx384m -Djava.awt.headless=true$extraMacFlag\n",
            Charsets.US_ASCII,
        )
    }
}

tasks.withType<AbstractJPackageTask>().configureEach {
    dependsOn(generateDesktopArtwork)
    if (desktopHostOs.isLinux || desktopHostOs.isMacOsX) {
        dependsOn(writeUnixDvrAgentLauncherProps)
        freeArgs.addAll(provider {
            if (targetFormat == TargetFormat.AppImage || !appImage.isPresent) {
                listOf("--add-launcher", "dialbird-dvr-agent=${unixDvrAgentLauncherPropsFile.get().asFile.absolutePath}")
            } else {
                emptyList()
            }
        })
    }
    val linuxPackage = when (targetFormat) {
        TargetFormat.Deb -> Triple("--deb-depends", "--normalize-deb", "deb")
        TargetFormat.Rpm -> Triple("--rpm-requires", "--normalize-rpm", "rpm")
        else -> null
    }
    if (linuxPackage != null) {
        val (dependsFlag, normalizeFlag, extension) = linuxPackage
        freeArgs.addAll(provider {
            listOf("--linux-package-deps", runLinuxNativeClosure(dependsFlag).single())
        })
        doLast {
            val packageDir = destinationDir.asFile.get()
            val packages = packageDir.walkTopDown().filter { it.isFile && it.extension == extension }.toList()
            for (pkg in packages) {
                runLinuxNativeClosure(normalizeFlag, pkg.absolutePath)
            }
        }
    }
}

// First-class portable Linux .tar.gz archive matching verify_linux_inventory.py layout (`DialbirdDesktop/...`).
tasks.register<Tar>("packageLinuxPortableTarGz") {
    group = "compose desktop"
    description = "Packages the Linux createDistributable app-image as a portable .tar.gz archive."
    dependsOn("createDistributable")
    compression = Compression.GZIP
    archiveFileName.set("DialbirdDesktop-$desktopPackageVersion-linux-${normalizeNativeArch(System.getProperty("os.arch"))}-portable.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("compose/binaries/main/portable"))
    from(layout.buildDirectory.dir("compose/binaries/main/app")) {
        include("DialbirdDesktop/**")
    }
}

// The Compose plugin registers its packaging tasks in its own afterEvaluate, which runs before this one.
afterEvaluate {
    val jpackageTaskNames = tasks.withType<AbstractJPackageTask>().names
        .filterNot { "Release" in it }
    if (jpackageTaskNames.isEmpty()) {
        throw GradleException("Found no Compose packaging task to give the trimmed runtime jars to")
    }
    for (taskName in jpackageTaskNames) {
        tasks.named<AbstractJPackageTask>(taskName) {
            val runtimeFiles = project.files(files.from.toList())
            files.setFrom(runtimeFiles - repackagedDesktopJars, trimmedDesktopJars)
            doFirst { verifyPackagedDesktopJars(files.files) }
        }
    }
}

tasks.withType<AbstractJLinkTask>().configureEach {
    // The languages the app offers. Under any other system language, dates and language names appear in English.
    freeArgs.add("--include-locales=en,es,fr,pt,hi,ar,zh")
    if (desktopHostOs.isLinux) {
        val symbolsDir = layout.buildDirectory.dir("native-symbols/$name").get().asFile
        outputs.dir(symbolsDir)
        doLast {
            val libjvm = File(destinationDir.asFile.get(), "lib/server/libjvm.so")
            if (!libjvm.isFile) throw GradleException("REFUSING TO PACKAGE: the runtime image has no ${libjvm.absolutePath}")
            stripLinuxLibrary(libjvm, symbolsDir)
        }
    }
}

tasks.matching {
    it.name.startsWith("package") ||
        it.name.startsWith("createDistributable") ||
        it.name == "prepareAppResources"
}.configureEach {
    dependsOn(verifyDesktopLicenses, verifyLgplMpvPreflight, stagePackagedMpvResources, stagePackagedLicenseResources, verifyDesktopBundledAssets)
}

tasks.named("check").configure {
    dependsOn(verifyDesktopLicenses, verifyDesktopBundledAssets)
}

tasks.withType<Test>().configureEach {
    dependsOn(stagePackagedLicenseResources, generateDesktopArtwork)
    inputs.dir(desktopArtworkDir)
    systemProperty("dialbird.test.artworkDir", desktopArtworkDir.get().asFile.absolutePath)
    inputs.file(stagedDesktopNotices)
    systemProperty("dialbird.test.stagedNotices", stagedDesktopNotices.get().asFile.absolutePath)
    systemProperty("file.encoding", "UTF-8")
    if (providers.gradleProperty("dialbird.testHeadless").orNull == "true") {
        systemProperty("java.awt.headless", "true")
    }
    if (System.getenv("CI") == "true" && desktopHostOs.isMacOsX) {
        testLogging {
            events("started", "passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
        }
    }
    resolveCachedMpvDir(OperatingSystem.current())?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
    val demo = rootProject.file("shared-ui/src/commonMain/composeResources/files/dialbird-demo.mp4")
    val transportStream = rootProject.file("app/src/androidTest/assets/multiview-av.ts")
    inputs.files(demo, transportStream)
    systemProperty("dialbird.testMedia.demo", demo.absolutePath)
    systemProperty("dialbird.testMedia.ts", transportStream.absolutePath)
    resolveCachedTestMediaDir()?.let { dir ->
        inputs.files(dir.listFiles().orEmpty().filter { it.name.matches(Regex("test_1080p60_ch[1-4]\\.ts")) })
        systemProperty("dialbird.testMedia.dir", dir.absolutePath)
    }
}

// Runs the native desktop tests in plain JVMs that must exit cleanly after the packaged libmpv is torn down.
// Linux only, and it needs a display (xvfb-run in CI).
val exitGateClasspath = sourceSets["test"].runtimeClasspath
tasks.register<Exec>("linuxDesktopExitGate") {
    group = "verification"
    description = "Checks that JVMs exit cleanly after native desktop playback teardown on Linux."
    dependsOn(stagePackagedMpvResources, stagePackagedLicenseResources)
    inputs.files(exitGateClasspath)
    workingDir(projectDir)
    environment("DIALBIRD_MPV_DIR", layout.buildDirectory.dir("desktop-app-resources/linux").get().asFile.absolutePath)
    environment("DIALBIRD_STAGED_NOTICES", stagedDesktopNotices.get().asFile.absolutePath)
    commandLine("bash", rootProject.file("scripts/linux-desktop-exit-gate.sh").absolutePath)
    doFirst {
        environment("CLASSPATH", exitGateClasspath.asPath)
    }
}

tasks.withType<JavaExec>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    resolveCachedMpvDir(OperatingSystem.current())?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
}
