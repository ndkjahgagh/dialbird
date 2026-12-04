package com.dialbird.app.data.config

import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.HttpUrl

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class ConfigBackupCodecBase {
    fun urlMayContainCredentialsParsed(
        parsed: HttpUrl,
        rawTrimmed: String = parsed.toString(),
        knownSecrets: Collection<String> = emptySet(),
    ): Boolean {
        val converted = parsed.toString().toParsedHttpUrlOrNull() ?: return true
        return ConfigBackupCodec.urlMayContainCredentialsParsed(converted, rawTrimmed, knownSecrets)
    }
}
