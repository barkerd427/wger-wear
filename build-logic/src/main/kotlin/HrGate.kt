import java.net.URI

/** The four release signing values (W-15); never printed. */
data class ReleaseSigning(val storeFile: String, val storePassword: String, val keyAlias: String, val keyPassword: String) {
    override fun toString() = "ReleaseSigning(storeFile=$storeFile, keyAlias=$keyAlias, passwords=<redacted>)"
}

/**
 * Production heart-rate gate (F6). The watch only uploads heart-rate samples when the server is a
 * local development server or the operator has confirmed that the wger `device` measurement source
 * is released and deployed on the target server. `watch/build.gradle.kts` calls this at
 * configuration time for every variant, so a non-local `wger.baseUrl` without confirmation fails
 * the build.
 *
 * Also the release build's other checks: an explicit `https://` base URL (W-11) and the signing
 * values (W-15).
 */
object HrGate {
    private val localHosts = setOf("10.0.2.2", "localhost", "127.0.0.1")

    private fun hostOf(baseUrl: String): String = runCatching { URI(baseUrl.trim()).host }.getOrNull().orEmpty()

    fun isLocal(baseUrl: String): Boolean = hostOf(baseUrl).lowercase() in localHosts

    fun hrSinkAllowed(baseUrl: String, deviceSourceConfirmed: Boolean): Boolean {
        if (isLocal(baseUrl) || deviceSourceConfirmed) return true
        val shown = hostOf(baseUrl).ifEmpty { baseUrl }
        throw IllegalStateException(
            "wger.baseUrl $shown is not local: pass -Pwger.deviceSourceConfirmed=true " +
                "only after the device source is released and deployed",
        )
    }

    /**
     * W-11 (B-M3): the release base URL: required, and `https://` with a host (a release build never
     * talks cleartext, not even to localhost). Returns [url] unchanged.
     */
    fun releaseBaseUrl(url: String?): String {
        if (url == null) {
            throw IllegalStateException(
                "release builds require -Pwger.baseUrl=<https url of the wger server>; the 10.0.2.2 default is debug only",
            )
        }
        val uri = runCatching { URI(url.trim()) }.getOrNull()
        if (uri?.scheme?.lowercase() != "https" || uri.host.isNullOrEmpty()) {
            throw IllegalStateException("release builds require an https:// wger.baseUrl, got '$url'")
        }
        return url
    }

    /** Gradle property -> environment variable for each signing value (W-15). */
    val SIGNING_KEYS: Map<String, String> = linkedMapOf(
        "wger.signing.storeFile" to "WGER_SIGNING_STORE_FILE",
        "wger.signing.storePassword" to "WGER_SIGNING_STORE_PASSWORD",
        "wger.signing.keyAlias" to "WGER_SIGNING_KEY_ALIAS",
        "wger.signing.keyPassword" to "WGER_SIGNING_KEY_PASSWORD",
    )

    /**
     * W-15 (C-I1): the release signing values, each looked up by its Gradle property name ([lookup]
     * tries the property, then its environment variable). A missing one fails with the names to set,
     * never with a value.
     */
    fun releaseSigning(lookup: (String) -> String?): ReleaseSigning {
        val values = SIGNING_KEYS.keys.associateWith { lookup(it)?.takeIf(String::isNotEmpty) }
        val missing = values.filterValues { it == null }.keys
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "release builds must be signed: set " +
                    missing.joinToString { "-P$it (or ${SIGNING_KEYS.getValue(it)})" } +
                    "; see docs/release.md",
            )
        }
        return ReleaseSigning(
            values.getValue("wger.signing.storeFile")!!, values.getValue("wger.signing.storePassword")!!,
            values.getValue("wger.signing.keyAlias")!!, values.getValue("wger.signing.keyPassword")!!,
        )
    }
}
