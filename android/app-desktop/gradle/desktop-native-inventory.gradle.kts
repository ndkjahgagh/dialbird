import groovy.json.JsonSlurper
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.api.GradleException
import org.gradle.internal.os.OperatingSystem

// -----------------------------------------------------------------------------
// Native inventory generation, notice rewriting & source-offer verification
// -----------------------------------------------------------------------------

@Suppress("UNCHECKED_CAST")
val runBoundedToolOutputFn = extra["runBoundedToolOutput"] as (List<String>, Long) -> List<String>?
val repoRootDirRef = extra["repoRootDir"] as File?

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

val defaultReleaseChannelUrl = "https://github.com/ndkjahgagh/dialbird/releases"

val linuxReleaseChannelUrl: String = providers.gradleProperty("dialbird.linux.releaseChannelUrl")
    .orNull?.trim()?.ifEmpty { null }
    ?: defaultReleaseChannelUrl
val linuxSourceArchivePattern: String? = providers.gradleProperty("dialbird.linux.sourceArchivePattern")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceMaterialsZip: String? = providers.gradleProperty("dialbird.linux.sourceMaterialsZip")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceMaterialsSha256: String? = providers.gradleProperty("dialbird.linux.sourceMaterialsSha256")
    .orNull?.trim()?.ifEmpty { null }
val linuxSourceUrl: String? = providers.gradleProperty("dialbird.linux.sourceUrl")
    .orNull?.trim()?.ifEmpty { null }
val linuxNativeInventoryPinPath: String? = providers.gradleProperty("dialbird.linux.nativeInventoryPin")
    .orNull?.trim()?.ifEmpty { null }
val linuxRequirePinnedInventory: Boolean = providers.gradleProperty("dialbird.linux.requirePinnedInventory")
    .orNull?.equals("true", ignoreCase = true) == true
val linuxNativeInventoryFile: File? = linuxNativeInventoryPinPath?.let(::File)
    ?: repoRootDirRef?.let { root ->
        if (linuxRequirePinnedInventory) File(root, "linux/LINUX-NATIVE-INVENTORY.pin.json")
        else File(root, "linux/.tools/mpv-lgpl/LINUX-NATIVE-INVENTORY.pin.json").takeIf { it.isFile }
    }

val macosReleaseChannelUrl: String = providers.gradleProperty("dialbird.macos.releaseChannelUrl")
    .orNull?.trim()?.ifEmpty { null }
    ?: defaultReleaseChannelUrl
val macosSourceArchivePattern: String? = providers.gradleProperty("dialbird.macos.sourceArchivePattern")
    .orNull?.trim()?.ifEmpty { null }
val macosSourceMaterialsZip: String? = providers.gradleProperty("dialbird.macos.sourceMaterialsZip")
    .orNull?.trim()?.ifEmpty { null }
val macosSourceMaterialsSha256: String? = providers.gradleProperty("dialbird.macos.sourceMaterialsSha256")
    .orNull?.trim()?.ifEmpty { null }
val macosSourceUrl: String? = providers.gradleProperty("dialbird.macos.sourceUrl")
    .orNull?.trim()?.ifEmpty { null }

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
    releaseChannelUrl: String = defaultReleaseChannelUrl,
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
        val readelfLines = runBoundedToolOutputFn(listOf("readelf", "-d", libFile.absolutePath), 15L)
        val soname = readelfLines?.firstNotNullOfOrNull { sonameRegex.find(it)?.groupValues?.get(1) } ?: libFile.name
        val sha256 = computeFileSha256Hex(libFile)
        if (pinnedHashes != null && sha256.lowercase() !in pinnedHashes) {
            throw GradleException(
                "REFUSING TO PACKAGE: Staged Linux library ${libFile.name} (SHA-256 $sha256) is not listed in the pinned Linux native inventory.",
            )
        }
        val pinned = pinnedHashes?.get(sha256.lowercase())
        if (pinned != null && (pinned["filename"] != libFile.name || pinned["soname"] != soname ||
                (pinned["size_bytes"] as? Number)?.toLong() != libFile.length())
        ) {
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
    releaseChannelUrl: String = defaultReleaseChannelUrl,
    sourceArchivePattern: String? = null,
): List<Triple<String, String, String>> {
    val stagedDylibs = stagedDir.listFiles { f ->
        f.isFile && f.name.endsWith(".dylib") && !Files.isSymbolicLink(f.toPath())
    }?.sortedBy { it.name }.orEmpty()
    val arch = normalizeNativeArch()
    val archivePattern = sourceArchivePattern?.takeIf { it.isNotBlank() }
        ?: "DialbirdDesktop-{version}-macos-$arch-lgpl-sources.zip"
    val noticesJson = (commonDesktopLicenseFiles + macosNativeOfferFileName).sorted()
        .joinToString(",\n") { "    ${jsonStringLiteral(it)}" }
    val summary = ArrayList<Triple<String, String, String>>()
    val libsJson = stagedDylibs.joinToString(",\n") { libFile ->
        val otoolIdLines = runBoundedToolOutputFn(listOf("otool", "-D", libFile.absolutePath), 15L)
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
        append("  \"companion_source_archive_pattern\": ").append(jsonStringLiteral(archivePattern)).append(",\n")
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
    require(
        inventoryFileName in updated && offerFileName in updated &&
            windowsNativeInventoryFileName !in updated && "libmpv-2.dll" !in updated,
    ) { "Incomplete $osLabel notices in $noticesFile" }
    noticesFile.writeText(updated, Charsets.UTF_8)
}

fun rewriteStagedNoticesForLinux(
    noticesFile: File,
    releaseChannelUrl: String = defaultReleaseChannelUrl,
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
    releaseChannelUrl: String = defaultReleaseChannelUrl,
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
    os: OperatingSystem,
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

fun verifyAndWriteUnixSourceOfferIfProvided(
    osLabel: String,
    propPrefix: String,
    sourceZip: String?,
    sourceSha256: String?,
    sourceUrl: String?,
    offerOutFile: File,
) {
    val params = listOf(sourceZip, sourceSha256, sourceUrl)
    val presentCount = params.count { !it.isNullOrBlank() }
    if (presentCount == 0) return
    if (presentCount != 3) {
        throw GradleException(
            "REFUSING TO PACKAGE: $propPrefix.sourceMaterialsZip, sourceMaterialsSha256, and sourceUrl must all be provided together.",
        )
    }
    val zipFile = File(sourceZip!!)
    if (!zipFile.isFile || zipFile.length() <= 0L) {
        throw GradleException("REFUSING TO PACKAGE: $osLabel LGPL source archive not found: ${zipFile.absolutePath}")
    }
    val expectedSha = sourceSha256!!.lowercase()
    if (!Regex("[0-9a-f]{64}").matches(expectedSha)) {
        throw GradleException("REFUSING TO PACKAGE: Invalid $propPrefix.sourceMaterialsSha256: $expectedSha")
    }
    val actualSha = computeFileSha256Hex(zipFile).lowercase()
    if (actualSha != expectedSha) {
        throw GradleException("REFUSING TO PACKAGE: $osLabel LGPL source archive SHA-256 mismatch ($actualSha != $expectedSha)")
    }
    val url = sourceUrl!!
    if (!url.startsWith("https://") || url.any { it.isWhitespace() } || "?" in url || "#" in url || "@" in url) {
        throw GradleException("REFUSING TO PACKAGE: $osLabel LGPL sourceUrl must be a public HTTPS URL without credentials/query/fragment: $url")
    }
    ZipFile(zipFile).use { zf ->
        if (zf.getEntry("MANIFEST.json") == null) {
            throw GradleException("REFUSING TO PACKAGE: $osLabel LGPL source archive missing MANIFEST.json: ${zipFile.name}")
        }
    }
    offerOutFile.parentFile?.mkdirs()
    offerOutFile.writeText(
        "$osLabel LGPL corresponding source materials\n\n$url\nSHA-256 $expectedSha\n",
        Charsets.UTF_8,
    )
}

fun verifyAndWriteLinuxSourceOfferIfProvided(offerOutFile: File) =
    verifyAndWriteUnixSourceOfferIfProvided(
        osLabel = "Linux",
        propPrefix = "dialbird.linux",
        sourceZip = linuxSourceMaterialsZip,
        sourceSha256 = linuxSourceMaterialsSha256,
        sourceUrl = linuxSourceUrl,
        offerOutFile = offerOutFile,
    )

fun verifyAndWriteMacSourceOfferIfProvided(offerOutFile: File) =
    verifyAndWriteUnixSourceOfferIfProvided(
        osLabel = "macOS",
        propPrefix = "dialbird.macos",
        sourceZip = macosSourceMaterialsZip,
        sourceSha256 = macosSourceMaterialsSha256,
        sourceUrl = macosSourceUrl,
        offerOutFile = offerOutFile,
    )

extra["normalizeNativeArch"] = ::normalizeNativeArch
extra["computeFileSha256Hex"] = ::computeFileSha256Hex
extra["generateLinuxNativeInventoryJson"] = ::generateLinuxNativeInventoryJson
extra["generateMacNativeInventoryJson"] = ::generateMacNativeInventoryJson
extra["rewriteStagedNoticesForLinux"] = ::rewriteStagedNoticesForLinux
extra["rewriteStagedNoticesForMac"] = ::rewriteStagedNoticesForMac
extra["verifyStagedOsLicenses"] = ::verifyStagedOsLicenses
extra["loadLinuxPinnedSha256Set"] = ::loadLinuxPinnedSha256Set
extra["verifyAndWriteLinuxSourceOfferIfProvided"] = ::verifyAndWriteLinuxSourceOfferIfProvided
extra["verifyAndWriteMacSourceOfferIfProvided"] = ::verifyAndWriteMacSourceOfferIfProvided
extra["linuxReleaseChannelUrl"] = linuxReleaseChannelUrl
extra["linuxSourceArchivePattern"] = linuxSourceArchivePattern
extra["linuxSourceMaterialsZip"] = linuxSourceMaterialsZip
extra["linuxSourceMaterialsSha256"] = linuxSourceMaterialsSha256
extra["linuxSourceUrl"] = linuxSourceUrl
extra["linuxRequirePinnedInventory"] = linuxRequirePinnedInventory
extra["linuxNativeInventoryFile"] = linuxNativeInventoryFile
extra["macosReleaseChannelUrl"] = macosReleaseChannelUrl
extra["macosSourceArchivePattern"] = macosSourceArchivePattern
extra["macosSourceMaterialsZip"] = macosSourceMaterialsZip
extra["macosSourceMaterialsSha256"] = macosSourceMaterialsSha256
extra["macosSourceUrl"] = macosSourceUrl
