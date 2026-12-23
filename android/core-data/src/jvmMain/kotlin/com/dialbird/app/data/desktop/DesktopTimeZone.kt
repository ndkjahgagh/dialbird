package com.dialbird.app.data.desktop

import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** Current macOS/Linux system zone, read from the OS because the JVM caches its default for the process lifetime. */
fun detectUnixTimeZoneId(): String? {
    // /etc/localtime symlink -> .../zoneinfo/<Region/City> (Linux & macOS).
    runCatching {
        val localtime = File("/etc/localtime").toPath()
        if (Files.exists(localtime)) {
            val target = localtime.toRealPath().toString().replace('\\', '/')
            val marker = "/zoneinfo/"
            val idx = target.indexOf(marker)
            if (idx >= 0) {
                val iana = target.substring(idx + marker.length).trim('/')
                if (iana.isNotEmpty() && runCatching { ZoneId.of(iana) }.isSuccess) {
                    return iana
                }
            }
        }
    }
    // Debian/Ubuntu /etc/timezone fallback.
    runCatching {
        val tzFile = File("/etc/timezone")
        if (tzFile.isFile) {
            val line = tzFile.readText(Charsets.UTF_8).trim()
            if (line.isNotEmpty() && runCatching { ZoneId.of(line) }.isSuccess) {
                return line
            }
        }
    }
    return null
}
