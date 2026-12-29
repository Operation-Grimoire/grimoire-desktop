package io.grimoire.desktop

import io.grimoire.api.model.pref.ConfigValidationResult
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.api.source.Source
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.sessions.SessionCookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/** How the settings screen draws a field; a password field never sends its value to the window. */
enum class SourceSettingType { SWITCH, TEXT, PASSWORD }

/**
 * One setting of a [ConfigurableSource] as the window shows it. [value] is what the source runs with:
 * the stored value, or [default] when nothing is stored. For a [SourceSettingType.PASSWORD] field both
 * are blank and [hasValue] says whether a secret is set.
 */
data class SourceSettingField(
    val key: String,
    val type: SourceSettingType,
    val title: String,
    val summary: String?,
    val default: String,
    val value: String,
    /** True when nothing is stored, so the source uses its declared default. */
    val isDefault: Boolean,
    val hasValue: Boolean,
)

/** The last "Test configuration" run: [running] until the source answers. */
data class SourceValidation(val running: Boolean, val success: Boolean = false, val message: String? = null)

/** The open per-source settings screen. [problem] says why the source could not list or apply its settings. */
data class SourceSettingsPanel(
    val sourceId: Long,
    val pkg: String,
    val name: String,
    val fields: List<SourceSettingField>,
    val canValidate: Boolean,
    val validation: SourceValidation? = null,
    val problem: String? = null,
)

/**
 * Per-source settings for [ConfigurableSource] extensions, as on Android: values are stored as strings
 * per package ([LocalLibrary.sourcePreferences]), typed by their declaration, and pushed into the source
 * with `setPreferences` when it loads and after every change. The extension API has no change listener;
 * pushing the whole map again is how a source learns about a change.
 */
internal class SourceSettings(private val library: LocalLibrary) {
    private val lock = Any()
    /** Why a source failed to take its stored settings when it loaded, by package, until the next change works. */
    private val applyFailures = ConcurrentHashMap<String, String>()

    /**
     * Runs [action] while no setting changes. Publishing a newly loaded source runs under it, so a change
     * either reaches the new instance through [apply] or finds it already published.
     */
    fun <T> locked(action: () -> T): T = synchronized(lock, action)

    /** Pushes [pkg]'s stored settings into [source]. A failure is kept for the settings screen and never stops the load. */
    fun apply(pkg: String, source: Source) = synchronized(lock) {
        val configurable = source as? ConfigurableSource ?: return@synchronized
        val failure = extensionCall { configurable.setPreferences(typed(declared(configurable), library.sourcePreferences(pkg))) }
            .exceptionOrNull()
        if (failure == null) applyFailures.remove(pkg)
        else applyFailures[pkg] = "Could not apply the saved settings: ${reason(failure)}"
    }

    fun panel(sourceId: Long, pkg: String, name: String, source: Source, previous: SourceSettingsPanel? = null): SourceSettingsPanel {
        val configurable = source as? ConfigurableSource ?: error("$name has no settings")
        val listed = extensionCall { declared(configurable) }
        val stored = library.sourcePreferences(pkg)
        val fields = listed.getOrNull().orEmpty().map { field(it, stored[it.key]) }
        val problem = listed.exceptionOrNull()?.let { "Could not read this source's settings: ${reason(it)}" }
            ?: applyFailures[pkg]
        // A reloaded extension keeps the screen's last test result; another source starts without one.
        val validation = previous?.takeIf { it.pkg == pkg }?.validation
        return SourceSettingsPanel(sourceId, pkg, name, fields, canValidate = listed.isSuccess, validation = validation, problem = problem)
    }

    /** A re-save of the current mirror is also a request to try it again, even during cooldown. */
    fun edit(extension: LocalExtension, key: String?, change: (Source) -> Unit) = locked {
        if (extension.source is MultiHostSource && (key == null || key == MIRROR_KEY)) {
            extension.refreshMirror { fresh ->
                apply(extension.packageName, fresh)
                change(fresh)
            }
        } else change(extension.source)
    }

    /** Clear cooldowns after a browser visit or settings check. Keep the active mirror
     * unless this visit signed in on a trusted alternative.
     */
    fun refreshMirror(
        extension: LocalExtension,
        origin: String? = null,
        imported: Collection<SessionCookie> = emptyList(),
    ) = locked {
        val current = extension.source as? MultiHostSource ?: return@locked
        val pkg = extension.packageName
        extension.refreshMirror { fresh ->
            val mirror = fresh as MultiHostSource
            // Check the built-in family before applying any user-entered URL.
            val target = if (fresh is WebViewLoginSource) signedInMirror(mirror, origin, imported) else null
            apply(pkg, fresh)
            val active = target ?: current.activeHost
            if (active.trimEnd('/') != mirror.activeHost.trimEnd('/')) {
                // Let the source refuse the origin before changing a stored preference.
                mirror.setActiveHost(active)
                if (target != null && fresh is ConfigurableSource &&
                    declared(fresh).any { it.key == MIRROR_KEY && it is SourcePreference.EditText && !it.isPassword }) {
                    set(pkg, fresh, MIRROR_KEY, target)
                }
            }
        }
    }

    /**
     * Stores [raw] for [key] and pushes the new settings into [source]. A value the declaration does not
     * accept is refused before anything is stored; if the source throws while taking the new settings,
     * the stored value and the source go back to what they were.
     */
    fun set(pkg: String, source: Source, key: String, raw: Any?) = synchronized(lock) {
        val configurable = source as? ConfigurableSource ?: error("This source has no settings")
        val declared = extensionCall { declared(configurable) }.getOrThrow()
        val pref = declared.firstOrNull { it.key == key } ?: throw IllegalArgumentException("This source has no setting \"$key\"")
        change(pkg, configurable, declared, mapOf(key to normalize(pref, raw)))
    }

    /** Returns [key], or every setting when it is null, to the declared default. */
    fun reset(pkg: String, source: Source, key: String?) = synchronized(lock) {
        val configurable = source as? ConfigurableSource ?: error("This source has no settings")
        val declared = extensionCall { declared(configurable) }.getOrThrow()
        val keys = if (key == null) library.sourcePreferences(pkg).keys + declared.map { it.key }
        else setOf(declared.firstOrNull { it.key == key }?.key ?: throw IllegalArgumentException("This source has no setting \"$key\""))
        change(pkg, configurable, declared, keys.associateWith { null })
    }

    private fun change(pkg: String, source: ConfigurableSource, declared: List<SourcePreference>, changes: Map<String, String?>) {
        val before = library.sourcePreferences(pkg)
        val after = (before + changes).filterValues { it != null }.mapValues { it.value!! }
        if (after == before) {
            // Nothing to store; a source that failed to load its settings still gets them again.
            if (applyFailures.containsKey(pkg)) apply(pkg, source)
            return
        }
        library.setSourcePreferences(pkg, changes)
        val failure = extensionCall { source.setPreferences(typed(declared, after)) }.exceptionOrNull() ?: run {
            applyFailures.remove(pkg)
            return
        }
        val refused = IllegalStateException("The source did not accept this setting: ${reason(failure)}")
        val storeKept = runCatching { library.setSourcePreferences(pkg, changes.keys.associateWith { before[it] }) }
            .onFailure(refused::addSuppressed).isFailure
        // The source goes back to the settings it ran with. Whenever that leaves it running something other
        // than what is stored, the screen says so until a change works; otherwise an old report is settled.
        val restored = extensionCall { source.setPreferences(typed(declared, before)) }.exceptionOrNull()
        when {
            restored != null -> applyFailures[pkg] = "Could not apply the saved settings: ${reason(restored)}"
            storeKept -> applyFailures[pkg] = "Could not apply the saved settings: ${reason(failure)}"
            else -> applyFailures.remove(pkg)
        }
        throw refused
    }

    companion object {
        private const val MIRROR_KEY = "base_url"

        /** Only Z-Library's known family and the same session evidence as its isLoggedIn.
         * A clearance, a cookie on a sibling mirror or an arbitrary redirect is never enough.
         */
        fun signedInMirror(source: MultiHostSource, origin: String?, imported: Collection<SessionCookie>): String? {
            val url = origin?.toHttpUrlOrNull() ?: return null
            if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.encodedPath != "/" || url.query != null || url.fragment != null ||
                "singlelogin" in url.host.split('.') || siteOf(url) !in SourceWeb.loginMirrors ||
                source.hosts.none { siteOf(it) in SourceWeb.loginMirrors }) return null
            return url.toString().trimEnd('/').takeIf {
                imported.any { cookie ->
                    cookie.toCookie().matches(url) && cookie.value.isNotBlank() &&
                        (cookie.name == "remix_userkey" || cookie.name == "remix_userid" && cookie.value != "0")
                }
            }
        }

        /** Longer text is refused: no real setting (a domain, a login, a token) comes near it. */
        const val MAX_TEXT_LENGTH = 4096

        /** The declared settings, first declaration of a key winning, as Android's screen keys them. */
        fun declared(source: ConfigurableSource): List<SourcePreference> =
            source.getPreferences().filter { it.key.isNotBlank() }.distinctBy { it.key }

        /** Stored strings typed by their declaration, as Android's `ExtensionManager` does; absent keys mean the default. */
        fun typed(declared: List<SourcePreference>, stored: Map<String, String>): Map<String, PrefValue> =
            declared.mapNotNull { pref ->
                val raw = stored[pref.key] ?: return@mapNotNull null
                pref.key to when (pref) {
                    is SourcePreference.Switch -> PrefValue.Bool(raw.toBooleanStrictOrNull() ?: pref.default)
                    is SourcePreference.EditText -> if (pref.isPassword) PrefValue.Sensitive(raw) else PrefValue.Str(raw)
                }
            }.toMap()

        /** The stored form of [raw] for [pref], or an [IllegalArgumentException] naming the setting. */
        fun normalize(pref: SourcePreference, raw: Any?): String = when (pref) {
            is SourcePreference.Switch -> when {
                raw is Boolean -> raw.toString()
                raw is String && raw.toBooleanStrictOrNull() != null -> raw
                else -> throw IllegalArgumentException("${pref.title} must be on or off")
            }
            is SourcePreference.EditText -> {
                require(raw is String) { "${pref.title} must be text" }
                require(raw.length <= MAX_TEXT_LENGTH) { "${pref.title} is too long" }
                require(raw.none { it.isISOControl() }) { "${pref.title} must be a single line of text" }
                raw
            }
        }

        fun field(pref: SourcePreference, stored: String?): SourceSettingField = when (pref) {
            is SourcePreference.Switch -> {
                val value = stored?.toBooleanStrictOrNull() ?: pref.default
                SourceSettingField(pref.key, SourceSettingType.SWITCH, pref.title, pref.summary, pref.default.toString(),
                    value.toString(), isDefault = stored == null, hasValue = true)
            }
            is SourcePreference.EditText -> {
                val value = stored ?: pref.default
                // hasValue: the source has a secret to use, stored or declared. Only a stored one can be cleared.
                if (pref.isPassword) SourceSettingField(pref.key, SourceSettingType.PASSWORD, pref.title, pref.summary, "", "",
                    isDefault = stored == null, hasValue = value.isNotEmpty())
                else SourceSettingField(pref.key, SourceSettingType.TEXT, pref.title, pref.summary, pref.default, value,
                    isDefault = stored == null, hasValue = value.isNotEmpty())
            }
        }

        /** What "Test configuration" reports; a source must not throw here, but one that does fails the test. */
        fun validation(result: Result<ConfigValidationResult?>): SourceValidation = result.fold(
            onSuccess = { it?.let { r -> SourceValidation(false, r.success, r.message) }
                ?: SourceValidation(false, true, "This source has nothing to validate.") },
            onFailure = { SourceValidation(false, false, readableMessage(it) ?: "Validation failed.") },
        )

        /**
         * What an extension's failure says, when it reads as a message for people: an Exception's own short,
         * single-line text. Errors (linkage, initializers) and text that looks like code or class names are
         * left out, so internals never reach the settings screen.
         */
        fun readableMessage(failure: Throwable): String? {
            val message = failure.message?.trim()
            if (failure !is Exception || message.isNullOrEmpty() || message.length > MAX_REASON_LENGTH) return null
            if (message.any { it.isISOControl() } || INTERNAL_TEXT.containsMatchIn(message)) return null
            return message
        }

        fun reason(failure: Throwable): String = readableMessage(failure) ?: "the extension failed unexpectedly"

        private const val MAX_REASON_LENGTH = 200

        /** Qualified class names (`java.io.IOException`, not `www.example.com`), JVM paths (`a/b/C`), exception type names and stack frames. */
        private val INTERNAL_TEXT =
            Regex("""\b[a-z][\w$]*(\.[a-z][\w$]*)+\.[A-Z][\w$]*\b|\w+/\w+/\w+|\w+(Exception|Error)\b|\bat\s+[\w$.]+\(""")

        /** Extension code can throw Errors (initializer or linkage failures); only VM failures propagate. */
        fun <T> extensionCall(action: () -> T): Result<T> = try { Result.success(action()) }
        catch (fatal: VirtualMachineError) { throw fatal }
        catch (failure: Throwable) { Result.failure(failure) }
    }
}
