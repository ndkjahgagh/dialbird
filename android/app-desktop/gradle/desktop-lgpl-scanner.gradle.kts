import groovy.json.JsonSlurper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import org.gradle.api.GradleException
import org.gradle.internal.os.OperatingSystem

// -----------------------------------------------------------------------------
// Native libmpv discovery, single-pass Aho-Corasick LGPL scanner & closure helpers
// -----------------------------------------------------------------------------

val repoRootDir: File? = rootProject.layout.projectDirectory.asFile.canonicalFile.parentFile
    ?: runCatching { rootProject.layout.projectDirectory.asFile.toPath().toRealPath().parent?.toFile() }.getOrNull()

val gplMarkersJsonFile: File = rootProject.file("scripts/gpl-prohibited-markers.json")
val gplMarkersConfig: Map<*, *> = (JsonSlurper().parse(gplMarkersJsonFile, "UTF-8") as? Map<*, *>)
    ?: throw GradleException("Invalid canonical GPL marker table: ${gplMarkersJsonFile.absolutePath}")
val forbiddenGplMarkers: List<String> = (gplMarkersConfig["forbidden_gpl_markers"] as? List<*>)
    ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }
    .orEmpty()
if (forbiddenGplMarkers.isEmpty()) {
    throw GradleException("Empty forbidden_gpl_markers in ${gplMarkersJsonFile.absolutePath}")
}
val positiveLgplMarker: String =
    gplMarkersConfig["positive_lgpl_marker"]?.toString()?.takeIf { it.isNotBlank() } ?: "-Dgpl=false"
val enabledFeaturesHeader: String =
    gplMarkersConfig["enabled_features_header"]?.toString()?.takeIf { it.isNotBlank() } ?: "List of enabled features:"
val enabledFeaturesRegex = Regex("${Regex.escape(enabledFeaturesHeader)}\\s*([^\\u0000\\r\\n]+)")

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
            for (m in enabledFeaturesRegex.findAll(text)) {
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

fun expectedMpvLibraryNames(os: OperatingSystem = OperatingSystem.current()): List<String> = when {
    os.isWindows -> listOf("libmpv-2.dll")
    os.isMacOsX -> listOf("libmpv.2.dylib", "libmpv.dylib")
    else -> listOf("libmpv.so.2", "libmpv.so")
}

fun candidateMpvDirs(os: OperatingSystem = OperatingSystem.current()): List<File> {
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

fun resolveCachedMpvFile(os: OperatingSystem = OperatingSystem.current()): File? {
    val names = expectedMpvLibraryNames(os)
    for (dir in candidateMpvDirs(os)) {
        for (name in names) {
            val f = File(dir, name)
            if (f.isFile) return f
        }
    }
    return null
}

fun resolveCachedMpvDir(os: OperatingSystem = OperatingSystem.current()): File? =
    resolveCachedMpvFile(os)?.parentFile

fun isSharedSystemLibraryDir(dir: File?, os: OperatingSystem): Boolean {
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
    os: OperatingSystem = OperatingSystem.current(),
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

fun packagedMpvLibraries(os: OperatingSystem): List<File> {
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
    // P27: Rename versioned libraries to their SONAME instead of keeping duplicate symlink copies.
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

fun relocatedMacDependency(dir: File, aliases: Map<String, String>, dep: String): String {
    if (dep.startsWith("/System/") || dep.startsWith("/usr/lib/")) return dep
    val target = aliases[dep.substringAfterLast('/')]?.let { File(dir, it) }
    if (target == null || !target.isFile || Files.isSymbolicLink(target.toPath())) {
        throw GradleException("REFUSING TO PACKAGE: unstaged non-system dependency $dep in $dir")
    }
    return "@loader_path/${target.name}"
}

val checkMacMpvRelocation = tasks.register("checkMacMpvRelocation") {
    group = "verification"
    description = "Checks a flat macOS library closure with nested and renamed dependencies."
    doLast {
        val dir = temporaryDir
        val leaf = "libcodec.1.dylib"
        val aliases = mapOf(leaf to leaf, "libcodec.dylib" to leaf)
        val target = File(dir, leaf)
        target.writeText("fixture")
        val flat = "@loader_path/$leaf"
        check(relocatedMacDependency(dir, aliases, flat) == flat)
        check(relocatedMacDependency(dir, aliases, "@loader_path/lib/libcodec.dylib") == flat)
        check(relocatedMacDependency(dir, aliases, "@rpath/$leaf") == flat)
        val system = "/usr/lib/libSystem.B.dylib"
        check(relocatedMacDependency(dir, aliases, system) == system)
        check(runCatching { relocatedMacDependency(dir, aliases, "@loader_path/absent.dylib") }.exceptionOrNull() is GradleException)
        check(target.delete())
        check(runCatching { relocatedMacDependency(dir, aliases, flat) }.exceptionOrNull() is GradleException)
    }
}
tasks.named("check") { dependsOn(checkMacMpvRelocation) }

fun finalizeStagedMacMpvDir(dir: File) {
    val initialDylibs = dir.listFiles { f -> f.isFile && f.name.endsWith(".dylib") && !Files.isSymbolicLink(f.toPath()) }
        ?.sortedBy { it.name }
        .orEmpty()
    if (initialDylibs.isEmpty()) return

    val depRegex = Regex("""^\s+(.+?)\s+\(compatibility version""")
    val canonicalDylibs = ArrayList<File>()
    val stagedNames = mutableMapOf<String, String>()
    for (dylib in initialDylibs) {
        val idLines = runBoundedToolOutput(listOf("otool", "-D", dylib.absolutePath))
            ?: throw GradleException("otool -D failed for ${dylib.absolutePath}")
        val idPath = idLines.drop(1).firstOrNull { it.isNotBlank() }?.trim()
        val leafName = idPath?.substringAfterLast('/')?.takeIf { it.endsWith(".dylib") } ?: dylib.name
        // Gradle flattens the discovered files. A dependency can name either
        // the original file or its install ID, even if already loader-relative.
        for (alias in setOf(dylib.name, leafName)) {
            if (stagedNames.putIfAbsent(alias, leafName) != null) {
                throw GradleException("REFUSING TO PACKAGE: ambiguous macOS dylib name $alias")
            }
        }
        val targetFile = if (leafName != dylib.name) {
            val renamed = File(dir, leafName)
            Files.move(dylib.toPath(), renamed.toPath())
            renamed
        } else {
            dylib
        }
        targetFile.setWritable(true, true)
        canonicalDylibs.add(targetFile)
    }

    for (dylib in canonicalDylibs) {
        runBoundedToolOutput(listOf("install_name_tool", "-id", "@loader_path/${dylib.name}", dylib.absolutePath))
            ?: throw GradleException("install_name_tool -id failed for ${dylib.absolutePath}")
        val depsLines = runBoundedToolOutput(listOf("otool", "-L", dylib.absolutePath))
            ?: throw GradleException("otool -L failed for ${dylib.absolutePath}")
        for (line in depsLines.drop(1)) {
            val dep = depRegex.find(line)?.groupValues?.get(1) ?: continue
            val relocated = relocatedMacDependency(dir, stagedNames, dep)
            if (dep == relocated) continue
            runBoundedToolOutput(listOf("install_name_tool", "-change", dep, relocated, dylib.absolutePath))
                ?: throw GradleException("install_name_tool -change failed for ${dylib.absolutePath} ($dep)")
        }
        runBoundedToolOutput(listOf("codesign", "-f", "-s", "-", dylib.absolutePath))
            ?: throw GradleException("Ad-hoc codesign failed for relocated macOS dylib ${dylib.absolutePath}")
    }

    for (dylib in canonicalDylibs) {
        val verifyLines = runBoundedToolOutput(listOf("otool", "-L", dylib.absolutePath))
            ?: throw GradleException("Post-relocation otool -L failed for ${dylib.absolutePath}")
        for (line in verifyLines.drop(1)) {
            val dep = depRegex.find(line)?.groupValues?.get(1) ?: continue
            if (relocatedMacDependency(dir, stagedNames, dep) != dep) {
                throw GradleException("REFUSING TO PACKAGE: Non-relocatable dependency '$dep' remains in ${dylib.name}")
            }
        }
    }
}

extra["repoRootDir"] = repoRootDir
extra["findGplMarkersInBinary"] = ::findGplMarkersInBinary
extra["expectedMpvLibraryNames"] = ::expectedMpvLibraryNames
extra["candidateMpvDirs"] = ::candidateMpvDirs
extra["resolveCachedMpvFile"] = ::resolveCachedMpvFile
extra["resolveCachedMpvDir"] = ::resolveCachedMpvDir
extra["runBoundedToolOutput"] = ::runBoundedToolOutput
extra["runLinuxNativeClosure"] = { args: Array<String> -> runLinuxNativeClosure(*args) }
extra["resolveNativeDependencyClosure"] = ::resolveNativeDependencyClosure
extra["packagedMpvLibraries"] = ::packagedMpvLibraries
extra["finalizeStagedLinuxMpvDir"] = ::finalizeStagedLinuxMpvDir
extra["finalizeStagedMacMpvDir"] = ::finalizeStagedMacMpvDir
