import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.bundling.Jar
import org.gradle.internal.os.OperatingSystem

// -----------------------------------------------------------------------------
// Packaged runtime JAR trimming (foreign native strip, BouncyCastle & dead class pruning)
// -----------------------------------------------------------------------------

@Suppress("UNCHECKED_CAST")
val runBoundedToolOutputFn = extra["runBoundedToolOutput"] as (List<String>, Long) -> List<String>?
@Suppress("UNCHECKED_CAST")
val normalizeNativeArchFn = extra["normalizeNativeArch"] as (String?) -> String
@Suppress("UNCHECKED_CAST")
val computeFileSha256HexFn = extra["computeFileSha256Hex"] as (File) -> String

val trimmedDesktopJarModules = listOf("skiko-awt-runtime-all", "sqlite-bundled-jvm", "jna", "bcprov-jdk18on")

fun trimmedDesktopJarModule(fileName: String): String? = trimmedDesktopJarModules.firstOrNull { module ->
    fileName.startsWith("$module-") && fileName.endsWith(".jar") && fileName.getOrNull(module.length + 1)?.isDigit() == true
}

class DesktopNativeEntries(val pattern: Regex, val host: Set<String>)

fun desktopNativeEntries(
    module: String,
    os: OperatingSystem = OperatingSystem.current(),
    arch: String = normalizeNativeArchFn(System.getProperty("os.arch")),
): DesktopNativeEntries? {
    val shortArch = when (arch) {
        "x86_64" -> "x64"
        "aarch64" -> "arm64"
        else -> arch
    }
    return when (module) {
        "skiko-awt-runtime-all" -> {
            val library = when {
                os.isWindows -> "skiko-windows-$shortArch.dll"
                os.isMacOsX -> "libskiko-macos-$shortArch.dylib"
                else -> "libskiko-linux-$shortArch.so"
            }
            DesktopNativeEntries(
                Regex("(lib)?skiko-[a-z0-9]+-[a-z0-9]+\\.(dll|dylib|so)(\\.sha256)?"),
                setOf(library, "$library.sha256"),
            )
        }
        "sqlite-bundled-jvm" -> DesktopNativeEntries(
            Regex("natives/[^/]+/[^/]+"),
            setOf(
                when {
                    os.isWindows -> "natives/windows_$shortArch/sqliteJni.dll"
                    os.isMacOsX -> "natives/osx_$shortArch/libsqliteJni.dylib"
                    else -> "natives/linux_$shortArch/libsqliteJni.so"
                },
            ),
        )
        "jna" -> {
            val jnaArch = if (arch == "x86_64") "x86-64" else arch
            DesktopNativeEntries(
                Regex("com/sun/jna/[^/]+/(lib)?jnidispatch\\.[a-z]+"),
                setOf(
                    when {
                        os.isWindows -> "com/sun/jna/win32-$jnaArch/jnidispatch.dll"
                        os.isMacOsX -> "com/sun/jna/darwin-$jnaArch/libjnidispatch.jnilib"
                        else -> "com/sun/jna/linux-$jnaArch/libjnidispatch.so"
                    },
                ),
            )
        }
        else -> null
    }
}

val unusedBouncyCastlePackages = listOf("i18n", "jcajce", "jce", "ldap", "pqc", "x509").map { "org/bouncycastle/$it/" }
val multiReleasePrefix = Regex("^META-INF/versions/\\d+/")
val jarSignatureEntry = Regex("META-INF/[^/]+\\.(SF|RSA|DSA|EC)")

fun isUnusedBouncyCastleEntry(name: String): Boolean {
    val path = name.replaceFirst(multiReleasePrefix, "")
    return path == "module-info.class" ||
        unusedBouncyCastlePackages.any { path.startsWith(it) } ||
        jarSignatureEntry.matches(name) ||
        name == "META-INF/services/java.security.Provider"
}

fun repackDesktopJar(source: File, target: File, drop: (String) -> Boolean, rewritten: Map<String, () -> InputStream>) {
    ZipFile(source).use { zip ->
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            for (entry in zip.entries().asSequence().filterNot { drop(it.name) }) {
                out.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                if (!entry.isDirectory) {
                    (rewritten[entry.name]?.invoke() ?: zip.getInputStream(entry)).use { it.copyTo(out) }
                }
                out.closeEntry()
            }
        }
    }
}

fun stripLinuxLibrary(library: File, symbolsDir: File) {
    symbolsDir.mkdirs()
    library.copyTo(File(symbolsDir, library.name), overwrite = true)
    if (runBoundedToolOutputFn(listOf("strip", "--strip-unneeded", library.absolutePath), 120L) == null) {
        throw GradleException("strip --strip-unneeded failed for ${library.absolutePath}; Linux packaging requires binutils")
    }
    require(library.isFile && library.length() > 0L) { "strip removed ${library.absolutePath}" }
}

fun requireMacSqliteNative(jar: File, arch: String) {
    val library = when (arch) {
        "aarch64" -> "natives/osx_arm64/libsqliteJni.dylib"
        "x86_64" -> "natives/osx_x64/libsqliteJni.dylib"
        else -> throw GradleException("Unsupported macOS architecture: $arch")
    }
    if (ZipFile(jar).use { (it.getEntry(library)?.size ?: 0L) <= 0L }) {
        throw GradleException(
            "REFUSING TO PACKAGE: ${jar.name} lacks $library for $arch. " +
                "Use an Apple Silicon Mac with an ARM64 JDK for the current SQLite dependency.",
        )
    }
}

val checkMacSqliteNative = tasks.register("checkMacSqliteNative") {
    group = "verification"
    description = "Checks that a macOS SQLite JAR with only ARM64 code fails Intel packaging."
    doLast {
        val jar = File(temporaryDir, "sqlite-bundled-jvm-1.jar")
        ZipOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("natives/osx_arm64/libsqliteJni.dylib"))
            out.write(1)
            out.closeEntry()
        }
        requireMacSqliteNative(jar, "aarch64")
        val failure = runCatching { requireMacSqliteNative(jar, "x86_64") }.exceptionOrNull()
        check(failure is GradleException && "osx_x64" in failure.message.orEmpty())
    }
}
tasks.named("check") { dependsOn(checkMacSqliteNative) }

fun trimDesktopRuntimeJar(source: File, target: File, workDir: File, symbolsDir: File) {
    val module = requireNotNull(trimmedDesktopJarModule(source.name)) { "No trimming rule for ${source.name}" }
    val os = OperatingSystem.current()
    val natives = desktopNativeEntries(module)
    if (natives == null) {
        val manifest = ZipFile(source).use { zip ->
            Manifest(zip.getInputStream(zip.getEntry(JarFile.MANIFEST_NAME)))
        }
        manifest.entries.clear()
        val manifestBytes = ByteArrayOutputStream().also { manifest.write(it) }.toByteArray()
        repackDesktopJar(source, target, { isUnusedBouncyCastleEntry(it) }, mapOf(JarFile.MANIFEST_NAME to { manifestBytes.inputStream() }))
        return
    }
    val rewritten = HashMap<String, () -> InputStream>()
    if (os.isLinux && module == "skiko-awt-runtime-all") {
        val libraryName = natives.host.single { it.endsWith(".so") }
        val library = File(workDir, libraryName)
        ZipFile(source).use { zip ->
            val entry = zip.getEntry(libraryName) ?: throw GradleException("${source.name} has no $libraryName")
            zip.getInputStream(entry).use { input -> library.outputStream().use { input.copyTo(it) } }
        }
        stripLinuxLibrary(library, symbolsDir)
        rewritten[libraryName] = { library.inputStream() }
        val checksum = computeFileSha256HexFn(library).toByteArray(Charsets.US_ASCII)
        rewritten["$libraryName.sha256"] = { checksum.inputStream() }
    }
    repackDesktopJar(source, target, { natives.pattern.matches(it) && it !in natives.host }, rewritten)
}

fun verifyTrimmedDesktopJar(jar: File) {
    val module = requireNotNull(trimmedDesktopJarModule(jar.name)) { "No trimming rule for ${jar.name}" }
    val sizes = ZipFile(jar).use { zip ->
        zip.entries().asSequence().filterNot { it.isDirectory }.associate { it.name to it.size }
    }
    val natives = desktopNativeEntries(module)
    val required = natives?.host.orEmpty() + when (module) {
        "skiko-awt-runtime-all" ->
            if (OperatingSystem.current().isWindows) listOf("icudtl.dat") else emptyList()
        "sqlite-bundled-jvm" -> listOf(
            "androidx/sqlite/driver/bundled/NativeLibraryLoader.class",
            "META-INF/androidx/sqlite/sqlite-bundled/LICENSE.txt",
        )
        "jna" -> listOf("com/sun/jna/Native.class", "META-INF/LICENSE", "META-INF/AL2.0", "META-INF/LGPL2.1")
        else -> listOf("org/bouncycastle/LICENSE.class", "META-INF/LICENSE.md")
    }
    val missing = required.filter { (sizes[it] ?: 0L) <= 0L }
    if (missing.isNotEmpty()) {
        throw GradleException("REFUSING TO PACKAGE: ${jar.name} is missing ${missing.joinToString()}")
    }
    val nativeFile = Regex(".*\\.(a|dll|dylib|jnilib|so)(\\.sha256)?")
    val unexpected = sizes.keys.filter { name ->
        if (natives == null) isUnusedBouncyCastleEntry(name) else nativeFile.matches(name) && name !in natives.host
    }
    if (unexpected.isNotEmpty()) {
        throw GradleException("REFUSING TO PACKAGE: ${jar.name} still contains ${unexpected.take(5).joinToString()}")
    }
}

class ClassFileConstants(val strings: List<String>, val classes: Set<String>)

fun classFileConstants(name: String, bytes: ByteArray): ClassFileConstants {
    val input = DataInputStream(ByteArrayInputStream(bytes))
    require(input.readInt() == 0xCAFEBABE.toInt()) { "Not a class file: $name" }
    input.readInt()
    val count = input.readUnsignedShort()
    val strings = ArrayList<String>()
    val stringsByIndex = HashMap<Int, String>()
    val classIndexes = ArrayList<Int>()
    var index = 1
    while (index < count) {
        when (val tag = input.readUnsignedByte()) {
            1 -> input.readUTF().let {
                strings.add(it)
                stringsByIndex[index] = it
            }
            7 -> classIndexes.add(input.readUnsignedShort())
            8, 16, 19, 20 -> input.readFully(ByteArray(2))
            15 -> input.readFully(ByteArray(3))
            3, 4, 9, 10, 11, 12, 17, 18 -> input.readFully(ByteArray(4))
            5, 6 -> {
                input.readFully(ByteArray(8))
                index++
            }
            else -> throw GradleException("Unknown constant pool tag $tag in $name")
        }
        index++
    }
    val classes = classIndexes.mapTo(HashSet()) { classIndex ->
        val className = stringsByIndex.getValue(classIndex)
        if (className.startsWith("[")) className.trimStart('[').removePrefix("L").removeSuffix(";") else className
    }
    return ClassFileConstants(strings, classes)
}

fun forEachClassFile(jar: File, action: (name: String, constants: ClassFileConstants) -> Unit) {
    ZipFile(jar).use { zip ->
        zip.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
            action(entry.name, classFileConstants("${jar.name}!${entry.name}", zip.getInputStream(entry).use { it.readBytes() }))
        }
    }
}

fun verifyDesktopClassReferences(packagedJars: List<File>, originalJars: List<File>, originalBouncyCastle: File) {
    val bouncyCastleName = Regex("org[/.]bouncycastle[/.][\\w/.$]+")
    val unlinkedJdkName = Regex("(^|[^\\w/.])L?(java[/.]sql|javax[/.]sql|java[/.]net[/.]http)[/.]\\w")
    fun bouncyCastleNames(strings: List<String>): Set<String> = strings
        .filter { "bouncycastle" in it }
        .flatMapTo(HashSet<String>()) { text -> bouncyCastleName.findAll(text).map { it.value.replace('.', '/') } }

    val entriesByClass = HashMap<String, MutableList<String>>()
    val referencesByClass = HashMap<String, MutableSet<String>>()
    forEachClassFile(originalBouncyCastle) { name, constants ->
        val className = name.replaceFirst(multiReleasePrefix, "").removeSuffix(".class")
        entriesByClass.getOrPut(className) { ArrayList() }.add(name)
        referencesByClass.getOrPut(className) { HashSet() }.addAll(bouncyCastleNames(constants.strings))
    }

    val queue = ArrayDeque<String>()
    val packagedBouncyCastle = packagedJars.single { it.name == originalBouncyCastle.name }
    verifyNoMissingDesktopClasses(packagedJars, originalJars) { jar, name, constants ->
        val strings = constants.strings
        strings.firstOrNull { unlinkedJdkName.containsMatchIn(it) }?.let {
            throw GradleException("REFUSING TO PACKAGE: ${jar.name}!$name uses a JDK module missing from the runtime image: $it")
        }
        if (jar != packagedBouncyCastle) queue.addAll(bouncyCastleNames(strings))
    }
    val reached = HashSet<String>()
    while (queue.isNotEmpty()) {
        val className = queue.removeFirst()
        if (className in entriesByClass && reached.add(className)) {
            queue.addAll(referencesByClass.getValue(className))
        }
    }
    require("org/bouncycastle/crypto/engines/AESEngine" in reached) { "Found no SMB use of Bouncy Castle" }
    val packagedEntries = ZipFile(packagedBouncyCastle).use { zip -> zip.entries().asSequence().map { it.name }.toHashSet() }
    val removed = reached.flatMap { entriesByClass.getValue(it) }.filter { it !in packagedEntries }.sorted()
    if (removed.isNotEmpty()) {
        throw GradleException("REFUSING TO PACKAGE: SMB support needs removed Bouncy Castle classes: ${removed.take(10).joinToString()}")
    }
    logger.lifecycle("Desktop class references verified; SMB reaches ${reached.size} Bouncy Castle classes")
}

val desktopJarsWithAllClasses =
    listOf("jna", "jna-platform", "skiko-awt", "skiko-awt-runtime-all", "sqlite-jvm", "sqlite-bundled-jvm", "jbr-api")

fun keepsAllDesktopClasses(fileName: String): Boolean = desktopJarsWithAllClasses.any { module ->
    fileName.startsWith("$module-") && fileName.getOrNull(module.length + 1)?.isDigit() == true
}

val keptDesktopClasses = setOf("org/bouncycastle/LICENSE")

fun desktopClassName(entryName: String): String = entryName.replaceFirst(multiReleasePrefix, "").removeSuffix(".class")

fun isRemovableDesktopClass(entryName: String): Boolean =
    entryName.endsWith(".class") && !entryName.endsWith("module-info.class") && !entryName.endsWith("package-info.class")

fun desktopClassNames(jars: List<File>): Set<String> = jars.flatMapTo(HashSet()) { jar ->
    ZipFile(jar).use { zip ->
        zip.entries().asSequence().map { it.name }.filter { isRemovableDesktopClass(it) }.map { desktopClassName(it) }.toList()
    }
}

val desktopServiceFile = Regex("(META-INF/versions/\\d+/)?META-INF/services/[^/]+")

fun desktopServiceProviders(jars: List<File>): Set<String> = jars.flatMapTo(HashSet()) { jar ->
    ZipFile(jar).use { zip ->
        zip.entries().asSequence()
            .filter { !it.isDirectory && desktopServiceFile.matches(it.name) }
            .flatMap { entry -> zip.getInputStream(entry).bufferedReader().use { it.readLines() } }
            .map { it.substringBefore('#').trim().replace('.', '/') }
            .filter { it.isNotEmpty() }
            .toList()
    }
}

fun unreachableDesktopClasses(jars: List<File>, isRemovable: (File) -> Boolean): Set<String> {
    val dottedOrSlashedName = Regex("[\\w/.$-]+")
    val descriptorName = Regex("L([^;<:()\\[]+)")
    val all = desktopClassNames(jars)
    val references = HashMap<String, MutableSet<String>>()
    val queue = ArrayDeque<String>()
    for (jar in jars) {
        val removable = isRemovable(jar)
        forEachClassFile(jar) { entryName, constants ->
            val className = desktopClassName(entryName)
            val found = references.getOrPut(className) { HashSet() }
            constants.classes.filterTo(found) { it in all }
            for (text in constants.strings) {
                if ('/' !in text && '.' !in text) continue
                dottedOrSlashedName.findAll(text).map { it.value.replace('.', '/') }.filterTo(found) { it in all }
                descriptorName.findAll(text).map { it.groupValues[1].replace('.', '/') }.filterTo(found) { it in all }
            }
            if (!removable || !isRemovableDesktopClass(entryName)) queue.add(className)
        }
    }
    queue.addAll(desktopServiceProviders(jars))
    queue.addAll(keptDesktopClasses)
    val reached = HashSet<String>()
    while (queue.isNotEmpty()) {
        val className = queue.removeFirst()
        if (reached.add(className)) queue.addAll(references[className].orEmpty())
    }
    return all - reached
}

// Reuse only the missing-class verdict for the same original and staged bytes in this build.
// Staging changes the path, so include every name and digest, preserving duplicates.
val verifiedDesktopJars = AtomicReference<Pair<List<String>, List<String>>?>()

fun verifyNoMissingDesktopClasses(
    packagedJars: List<File>,
    originalJars: List<File>,
    inspect: ((File, String, ClassFileConstants) -> Unit)? = null,
) {
    fun fingerprints(jars: List<File>) = jars.map { it.name + ":" + computeFileSha256HexFn(it) }.sorted()
    val key = fingerprints(originalJars) to fingerprints(packagedJars)
    if (inspect == null && key == verifiedDesktopJars.get()) return
    val removed = desktopClassNames(originalJars) - desktopClassNames(packagedJars)
    val missing = desktopServiceProviders(packagedJars).filterTo(sortedSetOf<String>()) { it in removed }
    keptDesktopClasses.filterTo(missing) { it in removed }
    for (jar in packagedJars) {
        forEachClassFile(jar) { name, constants ->
            inspect?.invoke(jar, name, constants)
            constants.classes.filter { it in removed }.mapTo(missing) { "$it (used by ${jar.name}!$name)" }
        }
    }
    if (missing.isNotEmpty()) {
        throw GradleException("REFUSING TO PACKAGE: ${missing.size} needed classes were removed: ${missing.take(10).joinToString()}")
    }
    verifiedDesktopJars.set(key)
}

val kotlinCompilerMetadata = Regex(".+\\.kotlin_(module|builtins)")
val libraryApacheLicense = Regex("META-INF/(androidx|org/jetbrains)/.+/LICENSE\\.txt")

fun licenseWords(jar: File, path: String): List<String>? = ZipFile(jar).use { zip ->
    zip.getEntry(path)?.let { entry -> zip.getInputStream(entry).bufferedReader().use { it.readText() } }
        ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }
}

fun removeUnusedDesktopEntries(
    jars: List<File>,
    appJar: File,
    isRemovable: (File) -> Boolean,
    outputDir: File,
    workDir: File,
    removedClassesReport: File,
) {
    val unreachable = unreachableDesktopClasses(jars, isRemovable)
    val packagedLicense = licenseWords(appJar, "licenses/Apache-2.0.txt")
    var bytesBefore = 0L
    var bytesAfter = 0L
    for (jar in jars.filter(isRemovable)) {
        val names = ZipFile(jar).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        val licenses = names.filter { libraryApacheLicense.matches(it) }
        licenses.firstOrNull { licenseWords(jar, it) != packagedLicense }?.let {
            throw GradleException("REFUSING TO PACKAGE: $it in ${jar.name} is not the Apache-2.0.txt in ${appJar.name}")
        }
        val dropped = names.filterTo(licenses.toHashSet()) {
            kotlinCompilerMetadata.matches(it) || isRemovableDesktopClass(it) && desktopClassName(it) in unreachable
        }
        val repacked = File(workDir, jar.name)
        if (dropped.isEmpty()) {
            jar.copyTo(repacked, overwrite = true)
        } else {
            require(names.none { jarSignatureEntry.matches(it) }) { "${jar.name} is signed; removing entries would break it" }
            repackDesktopJar(jar, repacked, { it in dropped }, emptyMap())
        }
        bytesBefore += jar.length()
        bytesAfter += repacked.length()
        Files.move(repacked.toPath(), File(outputDir, jar.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    removedClassesReport.parentFile.mkdirs()
    removedClassesReport.writeText(unreachable.sorted().joinToString("\n", postfix = "\n"))
    logger.lifecycle("Removed ${unreachable.size} unreachable classes and unread metadata: $bytesBefore -> $bytesAfter bytes; see $removedClassesReport")
}

val runtimeClasspathConfig = configurations.getByName("runtimeClasspath")
val desktopRuntimeJars: FileCollection = files(runtimeClasspathConfig)
val externalDesktopJars: FileCollection = runtimeClasspathConfig.incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier }
}.files
val repackagedDesktopJars: FileCollection = externalDesktopJars.filter {
    it.name.endsWith(".jar") && (trimmedDesktopJarModule(it.name) != null || !keepsAllDesktopClasses(it.name))
}
val desktopAppJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val removedDesktopClassesReport = layout.buildDirectory.file("reports/desktop-trim/removed-classes.txt")
val trimmedDesktopJarsDir = layout.buildDirectory.dir("trimmed-runtime-jars")
val skikoSymbolsDir = layout.buildDirectory.dir("native-symbols/skiko")
val trimDesktopRuntimeJars = tasks.register("trimDesktopRuntimeJars") {
    group = "build"
    description = "Repacks third-party runtime jars without native libraries, classes, metadata and licence copies this package does not need."
    inputs.files(desktopRuntimeJars, desktopAppJar)
    inputs.files(repackagedDesktopJars)
    inputs.property("targetOs", OperatingSystem.current().name)
    inputs.property("targetArch", normalizeNativeArchFn(System.getProperty("os.arch")))
    outputs.dir(trimmedDesktopJarsDir)
    outputs.dir(skikoSymbolsDir)
    outputs.file(removedDesktopClassesReport)
    doLast {
        val outputDir = trimmedDesktopJarsDir.get().asFile
        outputDir.deleteRecursively()
        outputDir.mkdirs()
        val symbolsDir = skikoSymbolsDir.get().asFile
        symbolsDir.deleteRecursively()
        symbolsDir.mkdirs()
        val resolved = desktopRuntimeJars.files.filter { it.isFile && it.name.endsWith(".jar") }
        val sources = trimmedDesktopJarModules.associateWith { module ->
            resolved.singleOrNull { trimmedDesktopJarModule(it.name) == module }
                ?: throw GradleException("Expected exactly one $module jar on the desktop runtime classpath")
        }
        if (OperatingSystem.current().isMacOsX) {
            requireMacSqliteNative(sources.getValue("sqlite-bundled-jvm"), normalizeNativeArchFn(System.getProperty("os.arch")))
        }
        for (source in sources.values) {
            val target = File(outputDir, source.name)
            trimDesktopRuntimeJar(source, target, temporaryDir, symbolsDir)
            verifyTrimmedDesktopJar(target)
            logger.lifecycle("Trimmed ${source.name}: ${source.length()} -> ${target.length()} bytes")
        }
        val repackaged = repackagedDesktopJars.files
        require(repackaged.map { it.name }.toSet().size == repackaged.size) { "Two desktop runtime jars share a file name" }
        val removable = repackaged.map { it.name }.filterNot { keepsAllDesktopClasses(it) }.toSet()
        val appJar = desktopAppJar.get().asFile
        removeUnusedDesktopEntries(
            jars = resolved.map { if (it in sources.values) File(outputDir, it.name) else it } + appJar,
            appJar = appJar,
            isRemovable = { it.name in removable },
            outputDir = outputDir,
            workDir = temporaryDir,
            removedClassesReport = removedDesktopClassesReport.get().asFile,
        )
        val packaged = resolved.map { if (it in repackaged) File(outputDir, it.name) else it } + appJar
        verifyDesktopClassReferences(packaged, resolved + appJar, sources.getValue("bcprov-jdk18on"))
    }
}
val trimmedDesktopJars: FileCollection = fileTree(trimmedDesktopJarsDir) {
    include("*.jar")
    builtBy(trimDesktopRuntimeJars)
}

fun verifyPackagedDesktopJars(jars: Collection<File>) {
    for (module in trimmedDesktopJarModules) {
        val jar = jars.singleOrNull { trimmedDesktopJarModule(it.name) == module }
            ?: throw GradleException("REFUSING TO PACKAGE: expected exactly one $module jar in the package input")
        verifyTrimmedDesktopJar(jar)
    }
    val originals = desktopRuntimeJars.files.filter { it.isFile && it.extension == "jar" } + desktopAppJar.get().asFile
    verifyNoMissingDesktopClasses(jars.filter { it.extension == "jar" }, originals)
}

extra["desktopRuntimeJars"] = desktopRuntimeJars
extra["repackagedDesktopJars"] = repackagedDesktopJars
extra["trimmedDesktopJars"] = trimmedDesktopJars
extra["verifyPackagedDesktopJars"] = ::verifyPackagedDesktopJars
extra["stripLinuxLibrary"] = ::stripLinuxLibrary
