package android.net

import android.os.Parcel

/** URI value used by JVM tests where Android's framework Uri.parse stub returns null. */
internal class SyntheticUri(private val value: String) : Uri() {
    override fun buildUpon(): Builder? = null
    override fun getAuthority(): String? = value.substringAfter("://", "").substringBefore('/')
    override fun getEncodedAuthority(): String? = authority
    override fun getEncodedFragment(): String? = null
    override fun getEncodedPath(): String? = value.substringAfter("://", value).substringBefore('?')
    override fun getEncodedQuery(): String? = value.substringAfter('?', "").takeIf { '?' in value }
    override fun getEncodedSchemeSpecificPart(): String = value.substringAfter(':', value)
    override fun getEncodedUserInfo(): String? = null
    override fun getFragment(): String? = null
    override fun getHost(): String? = authority?.substringBefore(':')
    override fun getLastPathSegment(): String? = encodedPath?.substringAfterLast('/')
    override fun getPath(): String? = encodedPath
    override fun getPathSegments(): List<String> = encodedPath.orEmpty().split('/').filter(String::isNotEmpty)
    override fun getPort(): Int = -1
    override fun getQuery(): String? = encodedQuery
    override fun getScheme(): String? = value.substringBefore(':', "").takeIf { ':' in value }
    override fun getSchemeSpecificPart(): String = encodedSchemeSpecificPart
    override fun getUserInfo(): String? = null
    override fun isHierarchical(): Boolean = true
    override fun isRelative(): Boolean = false
    override fun toString(): String = value
    override fun equals(other: Any?): Boolean = other is SyntheticUri && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit
}
