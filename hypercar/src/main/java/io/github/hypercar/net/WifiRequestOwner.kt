package io.github.hypercar.net

import io.github.hypercar.BuildConfig

/** Fail closed if the platform dump cannot identify the active local-only request. */
internal object WifiRequestOwner {
    private const val ACTIVE = "WifiNetworkFactory: mActiveSpecificNetworkRequest NetworkRequest ["
    private val ownPackage = Regex("RequestorPkg: ${Regex.escape(BuildConfig.APPLICATION_ID)}(?: |])")

    fun matches(line: String, uid: Int, ssid: String): Boolean = mismatch(line, uid, ssid) == ""

    /** Null when the line is not the active request; otherwise what differs, empty for our own. Carries no identifiers. */
    fun mismatch(line: String, uid: Int, ssid: String): String? {
        if (!line.startsWith(ACTIVE)) return null
        if (uid < 10000 || ssid.isBlank() || ssid.any { it == '\n' || it == '\r' }) return "scope"
        val capabilities = line.substringAfter("Capabilities: ", "").substringBefore(" Specifier:")
        return buildList {
            if (capabilities.isEmpty() || capabilities.substringBefore(" Forbidden:").split('&').contains("INTERNET")) add("capabilities")
            if (!line.contains("SSID Match pattern=PatternMatcher{LITERAL: $ssid}")) add("ssid")
            if (!Regex("RequestorUid: $uid(?: |])").containsMatchIn(line)) add("uid")
            if (!ownPackage.containsMatchIn(line)) add("package")
        }.joinToString("+")
    }
}
