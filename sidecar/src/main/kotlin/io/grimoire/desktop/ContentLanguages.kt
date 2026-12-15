package io.grimoire.desktop

/** Codes that mean "several languages" or "unknown"; such sources always pass the language filter, as on Android. */
private val MULTI_LANGUAGE_CODES = setOf("", "all", "multi", "mul", "und", "xx")

/**
 * Whether a source in [code] passes the content languages saved on the Extensions screen. An empty
 * selection means every language. Mirrors `matchesContentLanguage` in the frontend's extensionFilters.
 */
internal fun matchesContentLanguage(code: String, languages: Collection<String>): Boolean {
    if (languages.isEmpty()) return true
    val lang = code.trim().lowercase()
    return lang in MULTI_LANGUAGE_CODES || languages.any { it.trim().lowercase() == lang }
}
