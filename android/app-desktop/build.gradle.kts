import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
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

    implementation(libs.cmp.material)
    implementation(libs.cmp.runtime)
    implementation(libs.cmp.runtime.saveable)
    implementation(libs.cmp.foundation)
    implementation(libs.cmp.material3)
    implementation(libs.cmp.ui)
    implementation(libs.cmp.components.resources)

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

val repoRootDir: File? = rootProject.layout.projectDirectory.asFile.canonicalFile.parentFile
    ?: runCatching { rootProject.layout.projectDirectory.asFile.toPath().toRealPath().parent?.toFile() }.getOrNull()

fun expectedMpvLibraryNames(os: org.gradle.internal.os.OperatingSystem = org.gradle.internal.os.OperatingSystem.current()): List<String> = when {
    os.isWindows -> listOf("libmpv-2.dll")
    os.isMacOsX -> listOf("libmpv.2.dylib", "libmpv.dylib")
    else -> listOf("libmpv.so.2", "libmpv.so")
}

fun candidateMpvDirs(os: org.gradle.internal.os.OperatingSystem = org.gradle.internal.os.OperatingSystem.current()): List<File> {
    val dirs = ArrayList<File>()
    providers.gradleProperty("dialbird.mpv.dir").orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { dirs.add(File(it)) }
    System.getProperty("dialbird.mpv.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { dirs.add(File(it)) }
    System.getenv("DIALBIRD_MPV_DIR")?.trim()?.takeIf { it.isNotEmpty() }?.let { dirs.add(File(it)) }
    when {
        os.isWindows -> if (repoRootDir != null) {
            dirs.add(File(repoRootDir, "windows/.tools/mpv-lgpl"))
        }
        os.isMacOsX -> {
            // M217 / L230: Homebrew mpv links GPL FFmpeg/x264/x265 and is refused by LGPL preflight;
            // only accept an explicit LGPL prefix via -Pdialbird.mpv.dir, DIALBIRD_MPV_DIR, or macos/.tools/mpv-lgpl.
            if (repoRootDir != null) {
                dirs.add(File(repoRootDir, "macos/.tools/mpv-lgpl"))
            }
        }
        else -> {
            if (repoRootDir != null) {
                dirs.add(File(repoRootDir, "linux/.tools/mpv-lgpl"))
            }
            dirs.add(File("/usr/lib/x86_64-linux-gnu"))
            dirs.add(File("/usr/lib/aarch64-linux-gnu"))
            dirs.add(File("/usr/local/lib"))
            dirs.add(File("/usr/lib"))
            dirs.add(File("/usr/lib64"))
        }
    }
    return dirs.distinctBy { it.absolutePath }
}

fun resolveCachedMpvFile(os: org.gradle.internal.os.OperatingSystem = org.gradle.internal.os.OperatingSystem.current()): File? {
    val names = expectedMpvLibraryNames(os)
    for (dir in candidateMpvDirs(os)) {
        for (name in names) {
            val f = File(dir, name)
            if (f.isFile) return f
        }
    }
    return null
}

fun resolveCachedMpvDir(os: org.gradle.internal.os.OperatingSystem = org.gradle.internal.os.OperatingSystem.current()): File? =
    resolveCachedMpvFile(os)?.parentFile

// -----------------------------------------------------------------------------
// Native libmpv discovery & single-pass Aho-Corasick LGPL binary scanner
// -----------------------------------------------------------------------------

val forbiddenGplMarkers = listOf(
    "libx264",
    "x264_encoder_open",
    "libx265",
    "x265_encoder_open",
    "librubberband",
    "rubberband_new",
    "libfdk_aac",
    "aacEncoder_Open",
    "fdk-aac",
    "libdvdcss",
    "dvdcss_open",
    "libvidstab",
    "libxvid",
    "libdavs2",
    "libxavs2",
    "libfrei0r",
    "This build of mpv is licensed under the GPL",
    "--enable-gpl",
    "--enable-nonfree",
    "-Dgpl=true",
)

val positiveLgplMarker = "-Dgpl=false"
val enabledFeaturesHeader = "List of enabled features:"
val enabledFeaturesRegex = Regex("List of enabled features:\\s*([^\\u0000\\r\\n]+)")

class SinglePassGplMarkerScanner(private val patterns: List<String>) {
    private val lowerByte = IntArray(256) { b -> if (b in 'A'.code..'Z'.code) b + 32 else b }
    private val transitions: IntArray
    private val outputMasks: LongArray

    init {
        require(patterns.size <= 62) { "At most 62 patterns supported in Long bitmask" }
        val nextList = ArrayList<IntArray>()
        val failList = ArrayList<Int>()
        val outList = ArrayList<Long>()
        fun newNode(): Int {
            val id = nextList.size
            nextList.add(IntArray(256) { -1 })
            failList.add(0)
            outList.add(0L)
            return id
        }
        newNode()
        patterns.forEachIndexed { idx, pattern ->
            var node = 0
            for (raw in pattern.toByteArray(Charsets.US_ASCII)) {
                val b = lowerByte[raw.toInt() and 0xFF]
                var nxt = nextList[node][b]
                if (nxt == -1) {
                    nxt = newNode()
                    nextList[node][b] = nxt
                }
                node = nxt
            }
            outList[node] = outList[node] or (1L shl idx)
        }
        val queue = ArrayDeque<Int>()
        for (c in 0 until 256) {
            val child = nextList[0][c]
            if (child != -1) {
                failList[child] = 0
                queue.add(child)
            } else {
                nextList[0][c] = 0
            }
        }
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            val failU = failList[u]
            for (c in 0 until 256) {
                val v = nextList[u][c]
                if (v != -1) {
                    val failV = nextList[failU][c]
                    failList[v] = failV
                    outList[v] = outList[v] or outList[failV]
                    queue.add(v)
                } else {
                    nextList[u][c] = nextList[failU][c]
                }
            }
        }
        val flat = IntArray(nextList.size * 256)
        for (i in nextList.indices) {
            System.arraycopy(nextList[i], 0, flat, i * 256, 256)
        }
        transitions = flat
        outputMasks = outList.toLongArray()
    }

    fun scan(file: File): List<String> {
        val buf = ByteArray(256 * 1024)
        var state = 0
        var foundMask = 0L
        val fullMask = (1L shl patterns.size) - 1L
        file.inputStream().use { inp ->
            while (true) {
                val read = inp.read(buf)
                if (read <= 0) break
                var s = state
                var mask = foundMask
                for (i in 0 until read) {
                    val b = lowerByte[buf[i].toInt() and 0xFF]
                    s = transitions[(s shl 8) or b]
                    val out = outputMasks[s]
                    if (out != 0L) mask = mask or out
                }
                state = s
                foundMask = mask
                if (foundMask == fullMask) break
            }
        }
        return patterns.indices.filter { (foundMask and (1L shl it)) != 0L }.map { patterns[it] }
    }
}

val gplMarkerScanner by lazy {
    SinglePassGplMarkerScanner(forbiddenGplMarkers + listOf(positiveLgplMarker, enabledFeaturesHeader))
}

fun hasGplEnabledFeatureTokenInBinary(file: File): Boolean {
    val tailLen = enabledFeaturesHeader.length + 2048
    val buf = ByteArray(256 * 1024 + tailLen)
    var carry = 0
    file.inputStream().use { inp ->
        while (true) {
            val read = inp.read(buf, carry, 256 * 1024)
            if (read <= 0) break
            val total = carry + read
            val text = String(buf, 0, total, Charsets.ISO_8859_1)
            val m = enabledFeaturesRegex.find(text)
            if (m != null) {
                val tokens = m.groupValues[1].trim().split(Regex("\\s+"))
                if ("gpl" in tokens) return true
            }
            carry = minOf(tailLen, total)
            System.arraycopy(buf, total - carry, buf, 0, carry)
        }
    }
    return false
}

fun findGplMarkersInBinary(file: File): List<String> {
    val matched = gplMarkerScanner.scan(file)
    val hasPositive = positiveLgplMarker in matched
    val hasFeatures = enabledFeaturesHeader in matched
    val hits = matched.filterTo(ArrayList()) { it != positiveLgplMarker && it != enabledFeaturesHeader }
    if (hasFeatures && hasGplEnabledFeatureTokenInBinary(file)) {
        hits.add("mpv-feature:gpl")
    }
    if (file.name.lowercase().startsWith("libmpv") && !hasPositive) {
        hits.add("missing:-Dgpl=false")
    }
    return hits
}

fun resolveCachedTestMediaDir(): File? = repoRootDir?.let { root ->
    listOf(
        File(root, "windows/.tools/test-media"),
        File(root, "windows/test-media"),
    ).firstOrNull { it.isDirectory }
}

compose.desktop {
    application {
        mainClass = "com.dialbird.app.windows.desktop.DesktopMainKt"
        jvmArgs("-Xmx1536m", "-Dfile.encoding=UTF-8")
        if (org.gradle.internal.os.OperatingSystem.current().isWindows) {
            // Enable the Java Access Bridge (jdk.accessibility) so screen readers can reach the Compose UI
            // without the user running `jabswitch -enable`. Windows only: the provider does not exist elsewhere.
            jvmArgs("-Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge")
        }

        nativeDistributions {
            val os = org.gradle.internal.os.OperatingSystem.current()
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
                "java.net.http",
                "java.security.jgss",
                "java.sql",
                "java.xml",
                // Java Access Bridge (NVDA/JAWS/Narrator) for the Compose semantics tree on Windows.
                "jdk.accessibility",
                "jdk.charsets",
                "jdk.crypto.ec",
                // SunMSCAPI "Windows-ROOT" KeyStore (OS trust store); the module only exists in Windows JDKs.
                *(if (os.isWindows) arrayOf("jdk.crypto.mscapi") else emptyArray()),
                "jdk.localedata",
                "jdk.unsupported",
            )
            windows {
                dirChooser = true
                perUserInstall = true
                val ico = repoRootDir?.let { File(it, "windows/packaging/Assets/DialbirdDesktop.ico") }
                if (ico != null && ico.isFile) {
                    iconFile.set(ico)
                }
            }
            macOS {
                bundleID = "com.dialbird.desktop"
                packageName = "DialbirdDesktop"
            }
            linux {
                packageName = "dialbird-desktop"
                iconFile.set(project.file("src/main/packaging/DialbirdDesktop.png"))
            }
        }
    }
}

// Single source of truth for shared runtime assets: android/app/src/main/assets. Desktop packages only the
// files it reads (sports/markets config and the LAN playlist editor), under the `dialbird/` classpath prefix.
val desktopBundledAssetNames = listOf("default_sports_config.json", "lan_editor.html")
val desktopBundledAssetFiles = desktopBundledAssetNames.map { rootProject.file("app/src/main/assets/$it") }

tasks.named<ProcessResources>("processResources") {
    from(desktopBundledAssetFiles) {
        into("dialbird")
    }
    doFirst {
        val missing = desktopBundledAssetFiles.filter { !it.isFile || it.length() <= 0L }
        if (missing.isNotEmpty()) {
            throw GradleException("Missing shared desktop asset(s): ${missing.joinToString { it.absolutePath }}")
        }
    }
}

val verifyDesktopBundledAssets = tasks.register("verifyDesktopBundledAssets") {
    group = "verification"
    description = "Verifies the desktop jar contains dialbird/default_sports_config.json and dialbird/lan_editor.html."
    val jarTask = tasks.named<Jar>("jar")
    dependsOn(jarTask)
    inputs.files(jarTask.map { it.archiveFile })
    doLast {
        val jarFile = jarTask.get().archiveFile.get().asFile
        val entries = ZipFile(jarFile).use { zip ->
            desktopBundledAssetNames.associateWith { name -> zip.getEntry("dialbird/$name")?.size ?: -1L }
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
// Licenses, native inventory staging & dependency closure helpers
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

fun normalizeNativeArch(rawArch: String? = System.getProperty("os.arch")): String {
    val norm = rawArch?.trim()?.lowercase().orEmpty()
    return when (norm) {
        "amd64", "x86_64", "x64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        "" -> "x86_64"
        else -> norm
    }
}

fun computeFileSha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    file.inputStream().use { inp ->
        while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun jsonStringLiteral(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
        }
    }
    append('"')
}

fun generateLinuxNativeInventoryJson(
    stagedDir: File,
    outputFile: File,
    packageVersion: String,
    releaseChannelUrl: String = "https://github.com/ndkjahgagh/dialbird/releases",
    sourceArchivePattern: String? = null,
    pinnedHashes: Map<String, Map<*, *>>? = null,
): List<Triple<String, String, String>> {
    val sonameRegex = Regex("""\(SONAME\).*?\[([^\]]+)]""")
    val stagedSoFiles = stagedDir.listFiles { f ->
        f.isFile && f.name.contains(".so") && !Files.isSymbolicLink(f.toPath())
    }?.sortedBy { it.name }.orEmpty()
    if (pinnedHashes != null && stagedSoFiles.size != pinnedHashes.size) {
        throw GradleException("Incomplete Linux native library set: expected " + pinnedHashes.size + ", staged " + stagedSoFiles.size)
    }
    val arch = normalizeNativeArch()
    val archivePattern = sourceArchivePattern?.takeIf { it.isNotBlank() }
        ?: "DialbirdDesktop-{version}-linux-$arch-lgpl-sources.zip"
    val noticesJson = (commonDesktopLicenseFiles + linuxNativeOfferFileName).sorted()
        .joinToString(",\n") { "    ${jsonStringLiteral(it)}" }
    val summary = ArrayList<Triple<String, String, String>>()
    val libsJson = stagedSoFiles.joinToString(",\n") { libFile ->
        val readelfLines = runBoundedToolOutput(listOf("readelf", "-d", libFile.absolutePath))
        val soname = readelfLines?.firstNotNullOfOrNull { sonameRegex.find(it)?.groupValues?.get(1) } ?: libFile.name
        val sha256 = computeFileSha256Hex(libFile)
        if (pinnedHashes != null && sha256.lowercase() !in pinnedHashes) {
            throw GradleException(
                "REFUSING TO PACKAGE: Staged Linux library ${libFile.name} (SHA-256 $sha256) is not listed in the pinned Linux native inventory.",
            )
        }
        val pinned = pinnedHashes?.get(sha256.lowercase())
        if (pinned != null && (pinned["filename"] != libFile.name || pinned["soname"] != soname ||
                (pinned["size_bytes"] as? Number)?.toLong() != libFile.length())) {
            throw GradleException("Linux native inventory metadata mismatch for " + libFile.name)
        }
        summary.add(Triple(libFile.name, soname, sha256))
        buildString {
            append("    {\n")
            append("      \"filename\": ").append(jsonStringLiteral(libFile.name)).append(",\n")
            append("      \"soname\": ").append(jsonStringLiteral(soname)).append(",\n")
            if (pinned != null) {
                for (field in listOf("component", "version", "license")) {
                    append("      \"").append(field).append("\": ")
                        .append(jsonStringLiteral(pinned[field] as String)).append(",\n")
                }
            }
            append("      \"size_bytes\": ").append(libFile.length()).append(",\n")
            append("      \"sha256\": ").append(jsonStringLiteral(sha256)).append("\n")
            append("    }")
        }
    }
    val json = buildString {
        append("{\n")
        append("  \"release_channel_url\": ").append(jsonStringLiteral(releaseChannelUrl)).append(",\n")
        append("  \"package_version\": ").append(jsonStringLiteral(packageVersion)).append(",\n")
        append("  \"platform\": \"linux\",\n")
        append("  \"arch\": ").append(jsonStringLiteral(arch)).append(",\n")
        append("  \"companion_source_archive_pattern\": ").append(jsonStringLiteral(archivePattern)).append(",\n")
        append("  \"notices\": [\n").append(noticesJson).append("\n  ],\n")
        append("  \"native_libraries\": [\n").append(libsJson).append("\n  ]\n")
        append("}\n")
    }
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(json, Charsets.UTF_8)
    return summary
}

fun generateMacNativeInventoryJson(
    stagedDir: File,
    outputFile: File,
    packageVersion: String,
    releaseChannelUrl: String = "https://github.com/ndkjahgagh/dialbird/releases",
): List<Triple<String, String, String>> {
    val stagedDylibs = stagedDir.listFiles { f ->
        f.isFile && f.name.endsWith(".dylib") && !Files.isSymbolicLink(f.toPath())
    }?.sortedBy { it.name }.orEmpty()
    val arch = normalizeNativeArch()
    val noticesJson = (commonDesktopLicenseFiles + macosNativeOfferFileName).sorted()
        .joinToString(",\n") { "    ${jsonStringLiteral(it)}" }
    val summary = ArrayList<Triple<String, String, String>>()
    val libsJson = stagedDylibs.joinToString(",\n") { libFile ->
        val otoolIdLines = runBoundedToolOutput(listOf("otool", "-D", libFile.absolutePath))
        val installName = otoolIdLines?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim() ?: "@loader_path/${libFile.name}"
        val sha256 = computeFileSha256Hex(libFile)
        summary.add(Triple(libFile.name, installName, sha256))
        buildString {
            append("    {\n")
            append("      \"filename\": ").append(jsonStringLiteral(libFile.name)).append(",\n")
            append("      \"install_name\": ").append(jsonStringLiteral(installName)).append(",\n")
            append("      \"size_bytes\": ").append(libFile.length()).append(",\n")
            append("      \"sha256\": ").append(jsonStringLiteral(sha256)).append("\n")
            append("    }")
        }
    }
    val json = buildString {
        append("{\n")
        append("  \"release_channel_url\": ").append(jsonStringLiteral(releaseChannelUrl)).append(",\n")
        append("  \"package_version\": ").append(jsonStringLiteral(packageVersion)).append(",\n")
        append("  \"platform\": \"macos\",\n")
        append("  \"arch\": ").append(jsonStringLiteral(arch)).append(",\n")
        append("  \"notices\": [\n").append(noticesJson).append("\n  ],\n")
        append("  \"native_libraries\": [\n").append(libsJson).append("\n  ]\n")
        append("}\n")
    }
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(json, Charsets.UTF_8)
    return summary
}

fun rewriteStagedNoticesForUnixDesktop(
    noticesFile: File,
    osLabel: String,
    mainLibName: String,
    inventoryFileName: String,
    offerFileName: String,
    runtimeDirDesc: String,
    releaseChannelUrl: String,
) {
    val text = noticesFile.readText(Charsets.UTF_8).replace("\r\n", "\n")
    val startMarker = "Windows libmpv-2.dll - exact versions and corresponding source"
    val endMarker = "ISC License\n-----------"
    val startIdx = text.indexOf(startMarker)
    val endIdx = if (startIdx >= 0) text.indexOf(endMarker, startIdx) else -1
    val unixSection = """
        $osLabel $mainLibName - exact versions and corresponding source
        -----------------------------------------------------------
        The $osLabel package bundles LGPL builds of libmpv ($mainLibName), FFmpeg,
        libplacebo, libass, and their non-base shared library closure alongside
        the application in $runtimeDirDesc.
        Corresponding source and dynamic library replacement (LGPLv2.1 Section 6(a) and
        LGPLv3 Section 4(d)(1)):
        - $inventoryFileName (packaged alongside this file in licenses/)
          records the exact SHA-256 digests and filenames for every bundled $osLabel
          native shared library in this build.
        - $offerFileName (packaged alongside this file in licenses/) contains the
          corresponding-source offer, download URL, and SHA-256 checksum for this
          release on $releaseChannelUrl.
        - Because $mainLibName is loaded dynamically via JNA from $runtimeDirDesc at runtime
          (not statically linked into the application), users may inspect or replace
          $mainLibName with a modified ABI-compatible LGPL build.


    """.trimIndent()
    require(startIdx >= 0 && endIdx > startIdx) { "Missing native library notice markers in $noticesFile" }
    val updated = (text.substring(0, startIdx) + unixSection + text.substring(endIdx))
        .replace("libmpv-2.dll / libmpv.2.dylib / libmpv.so.2", mainLibName)
        .replace(
            """- libbluray (including libudfread), FriBidi, LAME, libssh, libsoxr, and GNU libiconv
  (bundled inside the Windows LGPL libmpv-2.dll) - VideoLAN libbluray/libudfread,
  FriBidi, LAME, libssh, libsoxr, and GNU libiconv developers.
  Exact versions and source locations: see "Windows libmpv-2.dll - exact versions
  and corresponding source" below.""",
            """- Bundled $osLabel LGPL native closure libraries (libmpv, FFmpeg, libplacebo,
  FriBidi, and any non-base LGPL dependencies listed in licenses/$inventoryFileName).
  Exact $osLabel native library digests and source offer: see licenses/$inventoryFileName,
  licenses/$offerFileName, and "$osLabel $mainLibName - exact versions and corresponding source" below.""",
        )
        .replace(
            """  Exact Windows revision: see "Windows libmpv-2.dll - exact versions and
  corresponding source" below.""",
            """  Exact $osLabel native library digests and source offer: see licenses/$inventoryFileName,
  licenses/$offerFileName, and "$osLabel $mainLibName - exact versions and corresponding source" below.""",
        )
        .replace("FriBidi 1.0.18 (bundled in Windows LGPL libmpv-2.dll)", "FriBidi (bundled in $osLabel LGPL $mainLibName)")
    require(inventoryFileName in updated && offerFileName in updated &&
        windowsNativeInventoryFileName !in updated && "libmpv-2.dll" !in updated
    ) { "Incomplete $osLabel notices in $noticesFile" }
    noticesFile.writeText(updated, Charsets.UTF_8)
}

fun rewriteStagedNoticesForLinux(
    noticesFile: File,
    releaseChannelUrl: String = "https://github.com/ndkjahgagh/dialbird/releases",
) = rewriteStagedNoticesForUnixDesktop(
    noticesFile = noticesFile,
    osLabel = "Linux",
    mainLibName = "libmpv.so.2",
    inventoryFileName = linuxNativeInventoryFileName,
    offerFileName = linuxNativeOfferFileName,
    runtimeDirDesc = "lib/app/resources/",
    releaseChannelUrl = releaseChannelUrl,
)

fun rewriteStagedNoticesForMac(
    noticesFile: File,
    releaseChannelUrl: String = "https://github.com/ndkjahgagh/dialbird/releases",
) = rewriteStagedNoticesForUnixDesktop(
    noticesFile = noticesFile,
    osLabel = "macOS",
    mainLibName = "libmpv.2.dylib",
    inventoryFileName = macosNativeInventoryFileName,
    offerFileName = macosNativeOfferFileName,
    runtimeDirDesc = "Contents/app/resources/",
    releaseChannelUrl = releaseChannelUrl,
)

fun verifyStagedOsLicenses(
    stagedLicDir: File,
    os: org.gradle.internal.os.OperatingSystem,
    stageLabel: String,
    includeCommonFiles: Boolean = true,
) {
    if (includeCommonFiles) {
        for (req in commonDesktopLicenseFiles) {
            val staged = File(stagedLicDir, req)
            if (!staged.isFile || staged.length() <= 0L) {
                throw GradleException("Missing or empty staged common license file in $stageLabel: ${staged.absolutePath}")
            }
        }
    }
    val winInv = File(stagedLicDir, windowsNativeInventoryFileName)
    val linuxOffer = File(stagedLicDir, linuxNativeOfferFileName)
    val macOffer = File(stagedLicDir, macosNativeOfferFileName)
    when {
        os.isWindows -> {
            if (!winInv.isFile || winInv.length() <= 0L) {
                throw GradleException("Missing or empty $windowsNativeInventoryFileName in $stageLabel: ${winInv.absolutePath}")
            }
            if (linuxOffer.exists() || macOffer.exists()) {
                throw GradleException("REFUSING TO PACKAGE: Non-Windows offer file staged in Windows $stageLabel")
            }
        }
        os.isLinux -> {
            if (winInv.exists() || macOffer.exists()) {
                throw GradleException("REFUSING TO PACKAGE: Non-Linux license inventory/offer staged for Linux in $stageLabel")
            }
            val linuxInv = File(stagedLicDir, linuxNativeInventoryFileName)
            if (!linuxInv.isFile || linuxInv.length() <= 0L) {
                throw GradleException("Missing or empty $linuxNativeInventoryFileName in $stageLabel: ${linuxInv.absolutePath}")
            }
            if (!linuxOffer.isFile || linuxOffer.length() <= 0L) {
                throw GradleException("Missing or empty $linuxNativeOfferFileName in $stageLabel: ${linuxOffer.absolutePath}")
            }
        }
        os.isMacOsX -> {
            if (winInv.exists() || linuxOffer.exists()) {
                throw GradleException("REFUSING TO PACKAGE: Non-macOS license inventory/offer staged for macOS in $stageLabel")
            }
            val macInv = File(stagedLicDir, macosNativeInventoryFileName)
            if (!macInv.isFile || macInv.length() <= 0L) {
                throw GradleException("Missing or empty $macosNativeInventoryFileName in $stageLabel: ${macInv.absolutePath}")
            }
            if (!macOffer.isFile || macOffer.length() <= 0L) {
                throw GradleException("Missing or empty $macosNativeOfferFileName in $stageLabel: ${macOffer.absolutePath}")
            }
        }
        else -> {
            if (winInv.exists()) {
                throw GradleException("REFUSING TO PACKAGE: $windowsNativeInventoryFileName must not be staged for $os in $stageLabel")
            }
        }
    }
}

fun isSharedSystemLibraryDir(dir: File?, os: org.gradle.internal.os.OperatingSystem): Boolean {
    if (dir == null) return false
    val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).replace('\\', '/').trimEnd('/')
    return when {
        os.isWindows -> {
            val sysRoot = (System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:/Windows")
                .replace('\\', '/').trimEnd('/').lowercase()
            val low = canon.lowercase()
            low == "$sysRoot/system32" || low == "$sysRoot/syswow64"
        }
        os.isMacOsX -> canon in setOf("/opt/homebrew/lib", "/usr/local/lib", "/opt/local/lib")
        else -> canon in setOf("/usr/lib", "/usr/lib64", "/lib", "/lib64", "/usr/local/lib") ||
            canon.startsWith("/usr/lib/") ||
            canon.startsWith("/lib/")
    }
}

val linuxNativeClosureScript: File = rootProject.file("scripts/linux-native-closure.py")

fun runLinuxNativeClosure(vararg args: String): List<String> {
    val cmd = listOf("python3", linuxNativeClosureScript.absolutePath, *args)
    val output = Files.createTempFile("dialbird-linux-closure-", ".log")
    try {
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start()
        proc.outputStream.close()
        val finished = proc.waitFor(180L, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            val detail = runCatching { output.toFile().readText(Charsets.UTF_8).trim() }.getOrDefault("")
            throw GradleException(
                "Timed out running ${cmd.joinToString(" ")}" +
                    if (detail.isNotEmpty()) "\n$detail" else "",
            )
        }
        val lines = Files.readAllLines(output, Charsets.UTF_8)
        val exitCode = proc.exitValue()
        if (exitCode != 0) {
            val detail = lines.joinToString("\n").trim()
            throw GradleException(
                "linux-native-closure.py failed (exit $exitCode) for [${args.joinToString(" ")}]" +
                    if (detail.isNotEmpty()) ":\n$detail" else "",
            )
        }
        return lines.filter { it.isNotBlank() }
    } finally {
        Files.deleteIfExists(output)
    }
}

fun isCompanionMpvOrFfmpegLib(file: File): Boolean {
    val low = file.name.lowercase()
    return low.startsWith("libmpv") ||
        low.startsWith("mpv-") ||
        low.startsWith("libav") ||
        low.startsWith("avcodec") ||
        low.startsWith("avformat") ||
        low.startsWith("avutil") ||
        low.startsWith("libsw") ||
        low.startsWith("swresample") ||
        low.startsWith("swscale") ||
        low.startsWith("libpostproc") ||
        low.startsWith("postproc") ||
        low.startsWith("libplacebo") ||
        low.startsWith("libass")
}

fun runBoundedToolOutput(cmd: List<String>, timeoutSeconds: Long = 15L): List<String>? = runCatching {
    val output = Files.createTempFile("dialbird-native-inspect-", ".log")
    try {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            proc.outputStream.close()
            if (proc.waitFor(timeoutSeconds, TimeUnit.SECONDS) && proc.exitValue() == 0) {
                Files.readAllLines(output)
            } else {
                null
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    } finally {
        Files.deleteIfExists(output)
    }
}.getOrNull()

fun resolveNativeDependencyClosure(
    resolved: File,
    os: org.gradle.internal.os.OperatingSystem = org.gradle.internal.os.OperatingSystem.current(),
): List<File> {
    if (os.isLinux) {
        return runLinuxNativeClosure("--collect", resolved.absolutePath).map(::File)
    }
    val result = LinkedHashMap<String, File>()
    fun addFileIfValid(f: File) {
        if (f.isFile) {
            val canon = runCatching { f.canonicalFile }.getOrDefault(f)
            result.putIfAbsent(canon.path, canon)
        }
    }
    addFileIfValid(resolved)

    val parentDir = resolved.parentFile
    val sharedSystemDir = isSharedSystemLibraryDir(parentDir, os)
    if (!sharedSystemDir && parentDir != null) {
        parentDir.listFiles { f ->
            f.isFile && (
                f.name.endsWith(".dll", ignoreCase = true) ||
                    f.name.contains(".so") ||
                    f.name.endsWith(".dylib", ignoreCase = true)
                )
        }?.sortedBy { it.name }?.forEach(::addFileIfValid)
    }

    when {
        os.isMacOsX -> {
            val queue = ArrayDeque<File>()
            val visited = HashSet<String>()
            val rootCanon = runCatching { resolved.canonicalFile }.getOrDefault(resolved)
            queue.add(rootCanon)
            visited.add(rootCanon.path)
            var otoolAvailable = true
            val rpathSearchDirs = listOfNotNull(
                parentDir,
                File("/opt/homebrew/lib"),
                File("/usr/local/lib"),
                File("/opt/local/lib"),
            )
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                val otoolLines = runBoundedToolOutput(listOf("otool", "-L", current.absolutePath))
                if (otoolLines == null) {
                    if (current == rootCanon) otoolAvailable = false
                    continue
                }
                for (rawLine in otoolLines.drop(1)) {
                    val depPath = rawLine.trim().substringBefore(" (").trim()
                    if (depPath.isEmpty()) continue
                    if (depPath.startsWith("/System/Library/") || depPath.startsWith("/usr/lib/system/") || depPath.startsWith("/usr/lib/libSystem")) {
                        continue
                    }
                    val resolvedDep: File? = when {
                        depPath.startsWith("@loader_path/") -> current.parentFile?.let { File(it, depPath.removePrefix("@loader_path/")) }
                        depPath.startsWith("@executable_path/") -> current.parentFile?.let { File(it, depPath.removePrefix("@executable_path/")) }
                        depPath.startsWith("@rpath/") -> {
                            val rel = depPath.removePrefix("@rpath/")
                            rpathSearchDirs.map { File(it, rel) }.firstOrNull { it.isFile }
                        }
                        depPath.startsWith("/") -> File(depPath)
                        else -> null
                    }
                    if (resolvedDep != null && resolvedDep.isFile) {
                        val depCanon = runCatching { resolvedDep.canonicalFile }.getOrDefault(resolvedDep)
                        addFileIfValid(depCanon)
                        if (visited.add(depCanon.path)) {
                            queue.add(depCanon)
                        }
                    }
                }
            }
            if (!otoolAvailable && sharedSystemDir && parentDir != null) {
                parentDir.listFiles { f ->
                    f.isFile && f.name.endsWith(".dylib", ignoreCase = true) && isCompanionMpvOrFfmpegLib(f)
                }?.sortedBy { it.name }?.forEach(::addFileIfValid)
            }
        }
        else -> {
            if (sharedSystemDir && parentDir != null) {
                parentDir.listFiles { f ->
                    f.isFile && f.name.endsWith(".dll", ignoreCase = true) && isCompanionMpvOrFfmpegLib(f)
                }?.sortedBy { it.name }?.forEach(::addFileIfValid)
            }
        }
    }
    return result.values.toList()
}

val verifyDesktopLicenses = tasks.register("verifyDesktopLicenses") {
    group = "verification"
    description = "Verifies all 7 required desktop open-source license and inventory files exist and GPL-3.0.txt is absent."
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
            throw GradleException("REFUSING TO PACKAGE: Expected Windows release channel URL missing in ${noticesFile.absolutePath}")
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
        val os = org.gradle.internal.os.OperatingSystem.current()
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

fun packagedMpvLibraries(os: org.gradle.internal.os.OperatingSystem): List<File> {
    val main = resolveCachedMpvFile(os) ?: return emptyList()
    if (os.isWindows) {
        val dir = main.parentFile
        if (dir == null || isSharedSystemLibraryDir(dir, os)) return listOf(main)
        val companions = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".dll", ignoreCase = true) && isCompanionMpvOrFfmpegLib(f)
        }?.sortedBy { it.name }.orEmpty()
        return (listOf(main) + companions).distinctBy { it.canonicalPath }
    }
    val libraries = if (os.isLinux) {
        runLinuxNativeClosure("--collect", main.absolutePath, "--bundled-only").map(::File)
    } else {
        val mainCanon = runCatching { main.canonicalFile }.getOrDefault(main)
        resolveNativeDependencyClosure(main, os).filter { it == mainCanon || !isSharedSystemLibraryDir(it.parentFile, os) }
    }
    return libraries
        .map { runCatching { it.canonicalFile }.getOrDefault(it) }
        .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
        .distinctBy { it.path }
}

fun finalizeStagedLinuxMpvDir(dir: File, pinned: Boolean) {
    val soFiles = dir.listFiles { f -> f.isFile && f.name.contains(".so") }
        ?.sortedBy { it.name }
        .orEmpty()
    if (soFiles.isEmpty()) return
    val sonameRegex = Regex("""\(SONAME\).*?\[([^\]]+)]""")
    val rpathRegex = Regex("""\((?:RUNPATH|RPATH)\).*?\[([^\]]+)]""")
    val stagedSoFiles = soFiles.filterNot { Files.isSymbolicLink(it.toPath()) }
    if (stagedSoFiles.size > 1) {
        // A reviewed library is already relocatable. Never modify its pinned bytes with patchelf.
        val patchelfAvailable = !pinned && runBoundedToolOutput(listOf("patchelf", "--version")) != null
        for (stagedFile in stagedSoFiles) {
            if (patchelfAvailable) {
                stagedFile.setWritable(true, true)
                val res = runBoundedToolOutput(listOf("patchelf", "--set-rpath", "\$ORIGIN", stagedFile.absolutePath))
                if (res == null) {
                    throw GradleException("patchelf --set-rpath '\$ORIGIN' failed for ${stagedFile.absolutePath}")
                }
            } else {
                val readelfLines = runBoundedToolOutput(listOf("readelf", "-d", stagedFile.absolutePath))
                val hasOriginRpath = readelfLines?.any { line ->
                    val rpath = rpathRegex.find(line)?.groupValues?.get(1) ?: return@any false
                    rpath.split(':').any { it.trim() == "\$ORIGIN" }
                } == true
                if (!hasOriginRpath) {
                    if (pinned) throw GradleException("Pinned Linux library lacks \$ORIGIN in RUNPATH: " + stagedFile.name)
                    throw GradleException(
                        "patchelf is required on Linux to set \$ORIGIN DT_RUNPATH on staged native dependency ${stagedFile.name}",
                    )
                }
            }
        }
    }
    // P27: Rename versioned libraries to their SONAME instead of keeping duplicate symlink copies
    // (Gradle Sync dereferences symlinks and ships every library twice when filename != SONAME).
    for (stagedFile in stagedSoFiles) {
        val readelfLines = runBoundedToolOutput(listOf("readelf", "-d", stagedFile.absolutePath))
            ?: throw GradleException("Could not inspect staged Linux library: ${stagedFile.absolutePath}")
        val soname = readelfLines.firstNotNullOfOrNull { sonameRegex.find(it)?.groupValues?.get(1) } ?: continue
        if (soname != File(soname).name || soname in setOf(".", "..")) {
            throw GradleException("Invalid SONAME in ${stagedFile.name}: $soname")
        }
        val aliasFile = File(dir, soname)
        if (aliasFile.name == stagedFile.name) continue
        val aliasPath = aliasFile.toPath()
        if (Files.isSymbolicLink(aliasPath)) {
            Files.delete(aliasPath)
        } else if (Files.exists(aliasPath, LinkOption.NOFOLLOW_LINKS)) {
            continue
        }
        Files.move(stagedFile.toPath(), aliasPath, StandardCopyOption.REPLACE_EXISTING)
    }
    runLinuxNativeClosure("--verify", dir.absolutePath)
}

fun finalizeStagedMacMpvDir(dir: File) {
    val initialDylibs = dir.listFiles { f -> f.isFile && f.name.endsWith(".dylib") && !Files.isSymbolicLink(f.toPath()) }
        ?.sortedBy { it.name }
        .orEmpty()
    if (initialDylibs.isEmpty()) return

    // L236: ensure each staged dylib exists under its LC_ID_DYLIB leaf name and rewrite install names to @loader_path.
    val depRegex = Regex("""^\s+(\S+)\s+\(compatibility version""")
    val canonicalDylibs = ArrayList<File>()
    for (dylib in initialDylibs) {
        val idLines = runBoundedToolOutput(listOf("otool", "-D", dylib.absolutePath))
            ?: throw GradleException("otool -D failed for ${dylib.absolutePath}")
        val idPath = idLines.drop(1).firstOrNull { it.isNotBlank() }?.trim()
        val leafName = idPath?.substringAfterLast('/')?.takeIf { it.endsWith(".dylib") } ?: dylib.name
        val targetFile = if (leafName != dylib.name) {
            val renamed = File(dir, leafName)
            if (!renamed.exists()) {
                Files.move(dylib.toPath(), renamed.toPath())
            } else {
                dylib.delete()
            }
            renamed
        } else {
            dylib
        }
        targetFile.setWritable(true, true)
        canonicalDylibs.add(targetFile)
    }

    val stagedLeafNames = canonicalDylibs.map { it.name }.toSet()
    for (dylib in canonicalDylibs) {
        runBoundedToolOutput(listOf("install_name_tool", "-id", "@loader_path/${dylib.name}", dylib.absolutePath))
            ?: throw GradleException("install_name_tool -id failed for ${dylib.absolutePath}")
        val depsLines = runBoundedToolOutput(listOf("otool", "-L", dylib.absolutePath))
            ?: throw GradleException("otool -L failed for ${dylib.absolutePath}")
        for (line in depsLines.drop(1)) {
            val dep = depRegex.find(line)?.groupValues?.get(1) ?: continue
            if (dep.startsWith("/System/") || dep.startsWith("/usr/lib/") || dep.startsWith("@loader_path/")) continue
            val depLeaf = dep.substringAfterLast('/')
            if (depLeaf !in stagedLeafNames) {
                throw GradleException("REFUSING TO PACKAGE: macOS dylib ${dylib.name} references unstaged non-system dependency $dep")
            }
            runBoundedToolOutput(listOf("install_name_tool", "-change", dep, "@loader_path/$depLeaf", dylib.absolutePath))
                ?: throw GradleException("install_name_tool -change failed for ${dylib.absolutePath} ($dep)")
        }
        runBoundedToolOutput(listOf("codesign", "-f", "-s", "-", dylib.absolutePath))
            ?: throw GradleException("Ad-hoc codesign failed for relocated macOS dylib ${dylib.absolutePath}")
    }

    // Verify no non-system, non-@loader_path dependency remains.
    for (dylib in canonicalDylibs) {
        val verifyLines = runBoundedToolOutput(listOf("otool", "-L", dylib.absolutePath))
            ?: throw GradleException("Post-relocation otool -L failed for ${dylib.absolutePath}")
        for (line in verifyLines.drop(1)) {
            val dep = depRegex.find(line)?.groupValues?.get(1) ?: continue
            if (!dep.startsWith("/System/") && !dep.startsWith("/usr/lib/") && !dep.startsWith("@loader_path/")) {
                throw GradleException("REFUSING TO PACKAGE: Non-relocatable dependency '$dep' remains in ${dylib.name}")
            }
        }
    }
}

val linuxReleaseChannelUrl = providers.gradleProperty("dialbird.linux.releaseChannelUrl")
    .orNull?.trim()?.ifEmpty { null }
    ?: "https://github.com/ndkjahgagh/dialbird/releases"
val linuxSourceArchivePattern = providers.gradleProperty("dialbird.linux.sourceArchivePattern")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceMaterialsZip = providers.gradleProperty("dialbird.linux.sourceMaterialsZip")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceMaterialsSha256 = providers.gradleProperty("dialbird.linux.sourceMaterialsSha256")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceUrl = providers.gradleProperty("dialbird.linux.sourceUrl")
    .orNull?.trim()?.ifEmpty { null }
val linuxNativeInventoryPinPath = providers.gradleProperty("dialbird.linux.nativeInventoryPin")
    .orNull?.trim()?.ifEmpty { null }
val linuxRequirePinnedInventory = providers.gradleProperty("dialbird.linux.requirePinnedInventory")
    .orNull?.equals("true", ignoreCase = true) == true

val linuxNativeInventoryFile = linuxNativeInventoryPinPath?.let(::File)
    ?: repoRootDir?.let { root ->
        if (linuxRequirePinnedInventory) File(root, "linux/LINUX-NATIVE-INVENTORY.pin.json")
        else File(root, "linux/.tools/mpv-lgpl/LINUX-NATIVE-INVENTORY.pin.json").takeIf { it.isFile }
    }

fun loadLinuxPinnedSha256Set(): Map<String, Map<*, *>>? {
    val pinFile = linuxNativeInventoryFile
    if (pinFile == null) {
        if (linuxRequirePinnedInventory) {
            throw GradleException("REFUSING TO PACKAGE: dialbird.linux.requirePinnedInventory=true but no LINUX-NATIVE-INVENTORY.pin.json found")
        }
        return null
    }
    if (!pinFile.isFile) {
        throw GradleException("REFUSING TO PACKAGE: Missing Linux native inventory pin file: ${pinFile.absolutePath}")
    }
    val manifest = JsonSlurper().parse(pinFile, "UTF-8") as? Map<*, *>
        ?: throw GradleException("Invalid Linux native inventory")
    require(manifest["platform"] == "linux" && manifest["arch"] == normalizeNativeArch()) {
        "Linux native inventory platform or architecture mismatch"
    }
    val entries = manifest["native_libraries"] as? List<*>
        ?: throw GradleException("Missing native_libraries in Linux native inventory")
    val pins = mutableMapOf<String, Map<*, *>>()
    for (entry in entries) {
        val library = entry as? Map<*, *> ?: throw GradleException("Invalid Linux native inventory entry")
        val hash = (library["sha256"] as? String)?.lowercase().orEmpty()
        require(hash.matches(Regex("[0-9a-f]{64}")) && hash !in pins) { "Invalid or duplicate Linux SHA-256" }
        for (name in listOf("filename", "soname", "component", "version", "license")) {
            require(!(library[name] as? String).isNullOrBlank()) { "Missing Linux native inventory field $name" }
        }
        pins[hash] = library
    }
    require(pins.isNotEmpty()) { "Empty Linux native inventory" }
    return pins
}

fun verifyAndWriteLinuxSourceOfferIfProvided(offerOutFile: File) {
    val params = listOf(linuxSourceMaterialsZip, linuxSourceMaterialsSha256, linuxSourceUrl)
    val presentCount = params.count { !it.isNullOrBlank() }
    if (presentCount == 0) return
    if (presentCount != 3) {
        throw GradleException(
            "REFUSING TO PACKAGE: dialbird.linux.sourceMaterialsZip, sourceMaterialsSha256, and sourceUrl must all be provided together.",
        )
    }
    val zipFile = File(linuxSourceMaterialsZip!!)
    if (!zipFile.isFile || zipFile.length() <= 0L) {
        throw GradleException("REFUSING TO PACKAGE: Linux LGPL source archive not found: ${zipFile.absolutePath}")
    }
    val expectedSha = linuxSourceMaterialsSha256!!.lowercase()
    if (!Regex("[0-9a-f]{64}").matches(expectedSha)) {
        throw GradleException("REFUSING TO PACKAGE: Invalid dialbird.linux.sourceMaterialsSha256: $expectedSha")
    }
    val actualSha = computeFileSha256Hex(zipFile).lowercase()
    if (actualSha != expectedSha) {
        throw GradleException("REFUSING TO PACKAGE: Linux LGPL source archive SHA-256 mismatch ($actualSha != $expectedSha)")
    }
    val url = linuxSourceUrl!!
    if (!url.startsWith("https://") || url.any { it.isWhitespace() } || "?" in url || "#" in url || "@" in url) {
        throw GradleException("REFUSING TO PACKAGE: Linux LGPL sourceUrl must be a public HTTPS URL without credentials/query/fragment: $url")
    }
    ZipFile(zipFile).use { zf ->
        if (zf.getEntry("MANIFEST.json") == null) {
            throw GradleException("REFUSING TO PACKAGE: Linux LGPL source archive missing MANIFEST.json: ${zipFile.name}")
        }
    }
    offerOutFile.parentFile?.mkdirs()
    offerOutFile.writeText(
        "Linux LGPL corresponding source materials\n\n$url\nSHA-256 $expectedSha\n",
        Charsets.UTF_8,
    )
}

val stagePackagedMpvResources = tasks.register<Sync>("stagePackagedMpvResources") {
    if (org.gradle.internal.os.OperatingSystem.current().isLinux) {
        inputs.property("requirePinnedInventory", linuxRequirePinnedInventory)
        linuxNativeInventoryFile?.let { inputs.file(it) }
        linuxSourceMaterialsZip?.let { inputs.file(File(it)) }
    }
    dependsOn(verifyLgplMpvPreflight, verifyDesktopLicenses)
    inputs.property("packageVersion", desktopPackageVersion)
    inputs.property("linuxReleaseChannelUrl", linuxReleaseChannelUrl)
    inputs.property("linuxSourceArchivePattern", linuxSourceArchivePattern ?: "")
    inputs.property("linuxSourceUrl", linuxSourceUrl ?: "")
    inputs.property("linuxSourceSha", linuxSourceMaterialsSha256 ?: "")
    val os = org.gradle.internal.os.OperatingSystem.current()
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
            finalizeStagedLinuxMpvDir(destinationDir, pinned = pins != null)
            verifyAndWriteLinuxSourceOfferIfProvided(File(osLicDir, linuxNativeOfferFileName))
            generateLinuxNativeInventoryJson(
                stagedDir = destinationDir,
                outputFile = File(osLicDir, linuxNativeInventoryFileName),
                packageVersion = desktopPackageVersion,
                releaseChannelUrl = linuxReleaseChannelUrl,
                sourceArchivePattern = linuxSourceArchivePattern,
                pinnedHashes = pins,
            )
        } else if (os.isMacOsX) {
            finalizeStagedMacMpvDir(destinationDir)
            generateMacNativeInventoryJson(
                stagedDir = destinationDir,
                outputFile = File(osLicDir, macosNativeInventoryFileName),
                packageVersion = desktopPackageVersion,
                releaseChannelUrl = linuxReleaseChannelUrl,
            )
        }
        verifyStagedOsLicenses(
            stagedLicDir = osLicDir,
            os = os,
            stageLabel = "desktop-app-resources/$osSubdir/licenses",
            includeCommonFiles = false,
        )
    }
}

// Generate the notices independently of native staging so regular JVM builds
// need no mpv installation. Exact library hashes live in the adjacent inventory.
val desktopNoticesSource = file("src/main/resources/licenses/$desktopNoticesName")
val desktopNoticesOutput = layout.buildDirectory.file("generated/desktop-notices/$desktopNoticesName")
val desktopHostOs = org.gradle.internal.os.OperatingSystem.current()
val generateDesktopNotices = tasks.register("generateDesktopNotices") {
    inputs.file(desktopNoticesSource)
    inputs.property("desktopHostOs", System.getProperty("os.name"))
    inputs.property("releaseChannelUrl", linuxReleaseChannelUrl)
    outputs.file(desktopNoticesOutput)
    doLast {
        val output = desktopNoticesOutput.get().asFile
        // Windows signing and native inventory verification use the original bytes.
        desktopNoticesSource.copyTo(output, overwrite = true)
        when {
            desktopHostOs.isLinux -> rewriteStagedNoticesForLinux(output, linuxReleaseChannelUrl)
            desktopHostOs.isMacOsX -> rewriteStagedNoticesForMac(output, linuxReleaseChannelUrl)
            else -> Unit
        }
    }
}

// Exclude only the source-set template. A task-level exclusion would also
// remove the generated copy from processResources.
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
    if (org.gradle.internal.os.OperatingSystem.current().isLinux) {
        inputs.property("requirePinnedInventory", linuxRequirePinnedInventory)
        linuxNativeInventoryFile?.let { inputs.file(it) }
        linuxSourceMaterialsZip?.let { inputs.file(File(it)) }
    }
    dependsOn(tasks.named("jar"), ":dvr-agent:jar", verifyLgplMpvPreflight, verifyDesktopLicenses, verifyDesktopBundledAssets)
    inputs.property("packageVersion", desktopPackageVersion)
    inputs.property("linuxReleaseChannelUrl", linuxReleaseChannelUrl)
    inputs.property("linuxSourceArchivePattern", linuxSourceArchivePattern ?: "")
    inputs.property("linuxSourceUrl", linuxSourceUrl ?: "")
    inputs.property("linuxSourceSha", linuxSourceMaterialsSha256 ?: "")
    into(layout.buildDirectory.dir("jpackage-input"))
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
    from(stagePackagedLicenseResources) { into("licenses") }
    val os = org.gradle.internal.os.OperatingSystem.current()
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
            finalizeStagedLinuxMpvDir(destinationDir, pinned = pins != null)
            verifyAndWriteLinuxSourceOfferIfProvided(File(stagedLicDir, linuxNativeOfferFileName))
            generateLinuxNativeInventoryJson(
                stagedDir = destinationDir,
                outputFile = File(stagedLicDir, linuxNativeInventoryFileName),
                packageVersion = desktopPackageVersion,
                releaseChannelUrl = linuxReleaseChannelUrl,
                sourceArchivePattern = linuxSourceArchivePattern,
                pinnedHashes = pins,
            )
        } else if (os.isMacOsX) {
            finalizeStagedMacMpvDir(destinationDir)
            generateMacNativeInventoryJson(
                stagedDir = destinationDir,
                outputFile = File(stagedLicDir, macosNativeInventoryFileName),
                packageVersion = desktopPackageVersion,
                releaseChannelUrl = linuxReleaseChannelUrl,
            )
        }
        verifyDesktopNoticeCopies(
            File(destinationDir, desktopAppJar.get().asFile.name),
            File(stagedLicDir, desktopNoticesName),
        )
        verifyStagedOsLicenses(
            stagedLicDir = stagedLicDir,
            os = os,
            stageLabel = "jpackage-input/licenses",
            includeCommonFiles = true,
        )
    }
}

tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    // jpackage derives Debian Depends / RPM Requires from the build host's packages (builder-specific names such as
    // libflac8 / libpcre3); declare the portable host ABI set and rewrite the built package to exactly that set.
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
    dependsOn(stagePackagedLicenseResources)
    inputs.file(stagedDesktopNotices)
    systemProperty("dialbird.test.stagedNotices", stagedDesktopNotices.get().asFile.absolutePath)
    systemProperty("file.encoding", "UTF-8")
    resolveCachedMpvDir()?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
    // The release runner provisions the pinned DLL on a clean checkout. Always
    // supply real video without depending on a developer's FFmpeg installation.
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

tasks.withType<JavaExec>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    resolveCachedMpvDir()?.let { dir ->
        systemProperty("dialbird.mpv.dir", dir.absolutePath)
    }
}
