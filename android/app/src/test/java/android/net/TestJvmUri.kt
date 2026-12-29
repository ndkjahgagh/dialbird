package android.net

import android.os.Parcel

/**
 * Pure-JVM [Uri] stub for `:app` unit tests so Media3 [androidx.media3.datasource.DataSpec]
 * can be constructed via its public builder without `sun.misc.Unsafe.allocateInstance` or
 * null-URI invariant violations.
 */
internal class TestJvmUri(private val raw: String) : Uri() {
    override fun isHierarchical(): Boolean = true
    override fun isRelative(): Boolean = false
    override fun getScheme(): String? = raw.substringBefore(':', "").ifEmpty { null }
    override fun getSchemeSpecificPart(): String = raw.substringAfter(':', raw)
    override fun getEncodedSchemeSpecificPart(): String = schemeSpecificPart
    override fun getAuthority(): String? = null
    override fun getEncodedAuthority(): String? = null
    override fun getUserInfo(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getHost(): String? = null
    override fun getPort(): Int = -1
    override fun getPath(): String? = raw
    override fun getEncodedPath(): String? = raw
    override fun getQuery(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getFragment(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getPathSegments(): MutableList<String> = mutableListOf()
    override fun getLastPathSegment(): String? = raw.substringAfterLast('/')
    override fun toString(): String = raw
    override fun buildUpon(): Builder = throw UnsupportedOperationException()
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit
    override fun equals(other: Any?): Boolean = other is TestJvmUri && other.raw == raw
    override fun hashCode(): Int = raw.hashCode()
}
