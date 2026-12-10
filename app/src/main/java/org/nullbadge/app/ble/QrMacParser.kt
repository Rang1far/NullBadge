package org.nullbadge.app.ble

object QrMacParser {
    private val COLON_MAC_REGEX = Regex("([0-9A-Fa-f]{2}[:\\-]){5}[0-9A-Fa-f]{2}")
    private val COMPACT_MAC_REGEX = Regex("(?<![0-9A-Fa-f])[0-9A-Fa-f]{12}(?![0-9A-Fa-f])")

    fun extractMac(raw: String): String? {
        val trimmed = raw.trim()
        COLON_MAC_REGEX.find(trimmed)?.let { match ->
            return match.value.replace('-', ':').uppercase()
        }
        COMPACT_MAC_REGEX.find(trimmed)?.let { match ->
            return match.value.uppercase().chunked(2).joinToString(":")
        }
        return null
    }
}
