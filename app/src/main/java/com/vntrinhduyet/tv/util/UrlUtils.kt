package com.vntrinhduyet.tv.util

import java.net.URLEncoder

/**
 * Pure Kotlin URL normalization utility (cleanly unit-testable without Android framework).
 */
object UrlUtils {

    private val domainRegex = Regex(
        "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+(:\\d{1,5})?(/.*)?$"
    )

    fun normalizeInput(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return "https://duckduckgo.com"

        return when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed

            trimmed.endsWith(".onion", ignoreCase = true) ||
                trimmed.contains(".onion/", ignoreCase = true) -> "http://$trimmed"

            !trimmed.contains(" ") && domainRegex.matches(trimmed) -> "https://$trimmed"

            else -> {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                "https://duckduckgo.com/?q=$encoded"
            }
        }
    }
}
