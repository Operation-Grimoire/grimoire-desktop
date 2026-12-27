package io.grimoire.desktop

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.pref.ConfigValidationResult
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.api.source.Source
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.sourceIdFor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.coroutines.Continuation

class SourceSettingsTest {
    @get:Rule val temp = TemporaryFolder()

    /** A source with each kind of setting the extension API declares, recording what the host pushed. */
    private class FakeSource(
        var declared: List<SourcePreference> = listOf(
            SourcePreference.Switch("adult", "Show adult", summary = "Include 18+ titles", default = true),
            SourcePreference.EditText("mirror", "Mirror domain", summary = "Host to try first", default = "example.org"),
            SourcePreference.EditText("token", "API token", isPassword = true),
        ),
    ) : ConfigurableSource {
        override val name = "Fake"
        override val lang = Language.EN
        override suspend fun getNovelDetails(novel: Novel) = novel
        val pushed = mutableListOf<Map<String, PrefValue>>()
        var reject: (Map<String, PrefValue>) -> Boolean = { false }
        override fun getPreferences() = declared
        override fun setPreferences(values: Map<String, PrefValue>) {
            if (reject(values)) throw IllegalArgumentException("mirror must be a domain")
            pushed += values
        }
    }

    private fun library(dir: Path = temp.root.toPath().resolve("data")) = LocalLibrary(dir)

    @Test
    fun fieldsShowDeclaredDefaultsAndHideSecrets() = library().use { lib ->
        val source = FakeSource()
        val panel = SourceSettings(lib).panel(1L, "io.grimoire.extension.fake", "Fake", source)
        assertTrue(panel.canValidate)
        assertNull(panel.problem)
        val (adult, mirror, token) = panel.fields
        assertEquals(SourceSettingField("adult", SourceSettingType.SWITCH, "Show adult", "Include 18+ titles", "true", "true",
            isDefault = true, hasValue = true), adult)
        assertEquals(SourceSettingField("mirror", SourceSettingType.TEXT, "Mirror domain", "Host to try first", "example.org",
            "example.org", isDefault = true, hasValue = true), mirror)
        assertEquals(SourceSettingType.PASSWORD, token.type)
        assertFalse(token.hasValue)
    }

    @Test
    fun changesArePersistedTypedAndPushedToTheSource() = library().use { lib ->
        val settings = SourceSettings(lib)
        val source = FakeSource()
        val pkg = "io.grimoire.extension.fake"
        settings.set(pkg, source, "adult", false)
        settings.set(pkg, source, "mirror", "mirror.example")
        settings.set(pkg, source, "token", "s3cret")

        assertEquals(mapOf("adult" to "false", "mirror" to "mirror.example", "token" to "s3cret"), lib.sourcePreferences(pkg))
        assertEquals(mapOf("adult" to PrefValue.Bool(false), "mirror" to PrefValue.Str("mirror.example"),
            "token" to PrefValue.Sensitive("s3cret")), source.pushed.last())

        val fields = settings.panel(1L, pkg, "Fake", source).fields.associateBy { it.key }
        assertEquals("false", fields.getValue("adult").value)
        assertFalse(fields.getValue("adult").isDefault)
        assertEquals("mirror.example", fields.getValue("mirror").value)
        // The secret is stored, but never handed back to the window.
        assertEquals("", fields.getValue("token").value)
        assertTrue(fields.getValue("token").hasValue)
    }

    @Test
    fun settingsSurviveAReopenAndReachTheReloadedSource() {
        val dir = temp.root.toPath().resolve("data")
        val pkg = "io.grimoire.extension.fake"
        library(dir).use { lib -> SourceSettings(lib).set(pkg, FakeSource(), "mirror", "kept.example") }
        library(dir).use { lib ->
            val reloaded = FakeSource()
            SourceSettings(lib).apply(pkg, reloaded)
            assertEquals(mapOf("mirror" to PrefValue.Str("kept.example")), reloaded.pushed.single())
        }
    }

    @Test
    fun sourcesNeverShareValues() = library().use { lib ->
        val settings = SourceSettings(lib)
        settings.set("io.grimoire.extension.one", FakeSource(), "mirror", "one.example")
        settings.set("io.grimoire.extension.two", FakeSource(), "mirror", "two.example")
        assertEquals(mapOf("mirror" to "one.example"), lib.sourcePreferences("io.grimoire.extension.one"))
        assertEquals(mapOf("mirror" to "two.example"), lib.sourcePreferences("io.grimoire.extension.two"))
        settings.reset("io.grimoire.extension.one", FakeSource(), null)
        assertEquals(emptyMap<String, String>(), lib.sourcePreferences("io.grimoire.extension.one"))
        assertEquals(mapOf("mirror" to "two.example"), lib.sourcePreferences("io.grimoire.extension.two"))
    }

    @Test
    fun invalidValuesAreRefusedBeforeAnythingIsStored() = library().use { lib ->
        val settings = SourceSettings(lib)
        val source = FakeSource()
        val pkg = "io.grimoire.extension.fake"
        fun refused(key: String, value: Any?): String =
            assertThrows(IllegalArgumentException::class.java) { settings.set(pkg, source, key, value) }.message!!
        assertEquals("Show adult must be on or off", refused("adult", "yes"))
        assertEquals("Show adult must be on or off", refused("adult", 1))
        assertEquals("Show adult must be on or off", refused("adult", null))
        assertEquals("Mirror domain must be text", refused("mirror", true))
        assertEquals("Mirror domain must be a single line of text", refused("mirror", "a\nb"))
        assertEquals("Mirror domain is too long", refused("mirror", "x".repeat(SourceSettings.MAX_TEXT_LENGTH + 1)))
        assertEquals("This source has no setting \"missing\"", refused("missing", "x"))
        assertEquals(emptyMap<String, String>(), lib.sourcePreferences(pkg))
        assertTrue(source.pushed.isEmpty())
        // The literal strings a switch is stored as are accepted, as Android stores them.
        settings.set(pkg, source, "adult", "false")
        assertEquals(mapOf("adult" to "false"), lib.sourcePreferences(pkg))
    }

    @Test
    fun aValueTheSourceRejectsIsRolledBack() = library().use { lib ->
        val settings = SourceSettings(lib)
        val source = FakeSource()
        val pkg = "io.grimoire.extension.fake"
        settings.set(pkg, source, "mirror", "good.example")
        source.reject = { (it["mirror"] as? PrefValue.Str)?.value == "bad" }
        val failure = assertThrows(IllegalStateException::class.java) { settings.set(pkg, source, "mirror", "bad") }
        assertEquals("The source did not accept this setting: mirror must be a domain", failure.message)
        assertEquals(mapOf("mirror" to "good.example"), lib.sourcePreferences(pkg))
        assertEquals(mapOf("mirror" to PrefValue.Str("good.example")), source.pushed.last())
    }

    @Test
    fun aPasswordWithADeclaredDefaultIsNotReportedAsStored() = library().use { lib ->
        val pkg = "io.grimoire.extension.fake"
        val source = FakeSource(listOf(SourcePreference.EditText("token", "Token", default = "public-key", isPassword = true)))
        val settings = SourceSettings(lib)
        val declared = settings.panel(1L, pkg, "Fake", source).fields.single()
        assertTrue(declared.isDefault)
        assertTrue(declared.hasValue)
        assertEquals("", declared.value)
        settings.set(pkg, source, "token", "")
        val emptied = settings.panel(1L, pkg, "Fake", source).fields.single()
        assertFalse(emptied.isDefault)
        assertFalse(emptied.hasValue)
    }

    @Test
    fun aSourceThatAlsoRefusesItsPreviousSettingsIsReported() = library().use { lib ->
        val settings = SourceSettings(lib)
        val source = FakeSource()
        val pkg = "io.grimoire.extension.fake"
        settings.set(pkg, source, "mirror", "good.example")
        source.reject = { true }
        assertThrows(IllegalStateException::class.java) { settings.set(pkg, source, "mirror", "bad") }
        assertEquals(mapOf("mirror" to "good.example"), lib.sourcePreferences(pkg))
        assertEquals("Could not apply the saved settings: mirror must be a domain", settings.panel(1L, pkg, "Fake", source).problem)
        // A change the source takes clears the report.
        source.reject = { false }
        settings.set(pkg, source, "mirror", "next.example")
        assertNull(settings.panel(1L, pkg, "Fake", source).problem)
    }

    @Test
    fun resetReturnsOneOrEverySettingToItsDefault() = library().use { lib ->
        val settings = SourceSettings(lib)
        val source = FakeSource()
        val pkg = "io.grimoire.extension.fake"
        settings.set(pkg, source, "adult", false)
        settings.set(pkg, source, "mirror", "m.example")
        settings.reset(pkg, source, "adult")
        assertEquals(mapOf("mirror" to "m.example"), lib.sourcePreferences(pkg))
        assertEquals(mapOf("mirror" to PrefValue.Str("m.example")), source.pushed.last())
        assertThrows(IllegalArgumentException::class.java) { settings.reset(pkg, source, "missing") }

        // Values of settings the source no longer declares go too.
        lib.setSourcePreferences(pkg, mapOf("retired" to "x"))
        settings.reset(pkg, source, null)
        assertEquals(emptyMap<String, String>(), lib.sourcePreferences(pkg))
        assertEquals(emptyMap<String, PrefValue>(), source.pushed.last())
    }

    @Test
    fun storedStringsAreTypedByTheirDeclaration() {
        val declared = FakeSource().declared
        // A corrupt switch value falls back to the default; undeclared keys are not pushed.
        assertEquals(
            mapOf("adult" to PrefValue.Bool(true), "token" to PrefValue.Sensitive("")),
            SourceSettings.typed(declared, mapOf("adult" to "maybe", "token" to "", "retired" to "x")),
        )
    }

    @Test
    fun aBrokenSourceIsReportedWithoutStoppingIt() = library().use { lib ->
        val settings = SourceSettings(lib)
        val pkg = "io.grimoire.extension.fake"
        lib.setSourcePreferences(pkg, mapOf("mirror" to "bad"))
        val source = FakeSource().apply { reject = { true } }
        settings.apply(pkg, source)
        assertEquals("Could not apply the saved settings: mirror must be a domain", settings.panel(1L, pkg, "Fake", source).problem)

        val unreadable = object : ConfigurableSource {
            override val name = "Broken"
            override val lang = Language.EN
            override suspend fun getNovelDetails(novel: Novel) = novel
            override fun getPreferences(): List<SourcePreference> = throw NoClassDefFoundError("missing/Type")
            override fun setPreferences(values: Map<String, PrefValue>) = Unit
        }
        val panel = settings.panel(2L, "io.grimoire.extension.broken", "Broken", unreadable)
        assertEquals(emptyList<SourceSettingField>(), panel.fields)
        assertFalse(panel.canValidate)
        assertEquals("Could not read this source's settings: the extension failed unexpectedly", panel.problem)
    }

    @Test
    fun resavingAValueRetriesASourceThatFailedToTakeIt() = library().use { lib ->
        val settings = SourceSettings(lib)
        val pkg = "io.grimoire.extension.fake"
        lib.setSourcePreferences(pkg, mapOf("mirror" to "m.example"))
        val source = FakeSource().apply { reject = { true } }
        settings.apply(pkg, source)
        assertNotNull(settings.panel(1L, pkg, "Fake", source).problem)
        // Saving the same value stores nothing new, but hands the settings to the source again.
        source.reject = { false }
        settings.set(pkg, source, "mirror", "m.example")
        assertEquals(mapOf("mirror" to PrefValue.Str("m.example")), source.pushed.single())
        assertNull(settings.panel(1L, pkg, "Fake", source).problem)
        // Once it has them, an unchanged value is not pushed again.
        settings.set(pkg, source, "mirror", "m.example")
        assertEquals(1, source.pushed.size)
    }

    @Test
    fun aRollbackTheSourceTakesSettlesAnOldReport() = library().use { lib ->
        val settings = SourceSettings(lib)
        val pkg = "io.grimoire.extension.fake"
        lib.setSourcePreferences(pkg, mapOf("mirror" to "m.example"))
        val source = FakeSource().apply { reject = { true } }
        settings.apply(pkg, source)
        assertNotNull(settings.panel(1L, pkg, "Fake", source).problem)
        // It refuses the new value but takes the stored settings back, so it now runs with what is saved.
        source.reject = { (it["mirror"] as? PrefValue.Str)?.value == "bad" }
        assertThrows(IllegalStateException::class.java) { settings.set(pkg, source, "mirror", "bad") }
        assertEquals(mapOf("mirror" to PrefValue.Str("m.example")), source.pushed.last())
        assertNull(settings.panel(1L, pkg, "Fake", source).problem)
    }

    @Test
    fun aFailedStoreRollbackIsReported() {
        val pkg = "io.grimoire.extension.fake"
        val failRollback = AtomicBoolean(false)
        LocalLibrary(temp.root.toPath().resolve("data"), checkpoint = { boundary ->
            if (boundary == StorageCheckpoint.BEFORE_COMMIT && failRollback.compareAndSet(true, false)) error("disk full")
        }).use { lib ->
            val settings = SourceSettings(lib)
            val source = FakeSource()
            settings.set(pkg, source, "mirror", "good.example")
            source.reject = { values ->
                // The refusal arms the failure of the next write: the store rollback.
                ((values["mirror"] as? PrefValue.Str)?.value == "bad").also { if (it) failRollback.set(true) }
            }
            val refused = assertThrows(IllegalStateException::class.java) { settings.set(pkg, source, "mirror", "bad") }
            assertEquals("disk full", refused.suppressed.single().message)
            // The store kept the refused value while the source runs the previous one; the screen says so.
            assertEquals(mapOf("mirror" to "bad"), lib.sourcePreferences(pkg))
            assertEquals(mapOf("mirror" to PrefValue.Str("good.example")), source.pushed.last())
            assertEquals("Could not apply the saved settings: mirror must be a domain", settings.panel(1L, pkg, "Fake", source).problem)
        }
    }

    @Test
    fun aReloadedPanelKeepsItsLastTestOnlyForTheSameSource() = library().use { lib ->
        val settings = SourceSettings(lib)
        val tested = settings.panel(1L, "io.grimoire.extension.fake", "Fake", FakeSource())
            .copy(validation = SourceValidation(false, true, "Signed in"))
        assertEquals(tested.validation, settings.panel(1L, "io.grimoire.extension.fake", "Fake", FakeSource(), tested).validation)
        assertNull(settings.panel(2L, "io.grimoire.extension.other", "Other", FakeSource(), tested).validation)
    }

    @Test
    fun onlyReadableExtensionMessagesReachTheScreen() {
        assertEquals("mirror must be a domain", SourceSettings.readableMessage(IllegalArgumentException("mirror must be a domain")))
        assertEquals("Couldn't reach www.example.com", SourceSettings.readableMessage(java.io.IOException("Couldn't reach www.example.com")))
        assertEquals("Error 404 from the mirror", SourceSettings.readableMessage(IllegalStateException("Error 404 from the mirror")))
        // Errors, code-like text, long or multi-line text and blank messages are not shown.
        assertNull(SourceSettings.readableMessage(NoClassDefFoundError("missing/Type")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("java.lang.NullPointerException: boom")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("io/grimoire/extension/Thing")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("caused by SocketTimeoutException")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("x at io.grimoire.Foo.bar(Foo.kt:3)")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("line one\nline two")))
        assertNull(SourceSettings.readableMessage(IllegalStateException("x".repeat(201))))
        assertNull(SourceSettings.readableMessage(IllegalStateException(" ")))
        assertEquals("the extension failed unexpectedly", SourceSettings.reason(RuntimeException()))
        assertEquals(SourceValidation(false, false, "Validation failed."),
            SourceSettings.validation(Result.failure(IllegalStateException("java.net.UnknownHostException: x"))))
    }

    @Test
    fun duplicateAndBlankKeysKeepTheFirstDeclaration() = library().use { lib ->
        val source = FakeSource(listOf(
            SourcePreference.Switch("a", "First"),
            SourcePreference.EditText("a", "Second"),
            SourcePreference.EditText(" ", "Blank"),
        ))
        assertEquals(listOf("First"), SourceSettings(lib).panel(1L, "io.grimoire.extension.fake", "Fake", source).fields.map { it.title })
    }

    @Test
    fun validationResultsReadLikeAndroid() {
        assertEquals(SourceValidation(false, true, "Signed in"), SourceSettings.validation(Result.success(ConfigValidationResult(true, "Signed in"))))
        assertEquals(SourceValidation(false, true, "This source has nothing to validate."), SourceSettings.validation(Result.success(null)))
        assertEquals(SourceValidation(false, false, "Validation failed."), SourceSettings.validation(Result.failure(RuntimeException())))
    }

    @Test
    fun theModelConfiguresLoadedSourcesAndServesTheirSettingsScreen() = runBlocking {
        val dir = temp.newFolder().toPath()
        val sourceId = sourceIdFor(CONFIG_FIXTURE_PKG)
        val manifest = configurableFixtureManifest(temp.newFolder().toPath())
        library(dir).use { lib ->
            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(true))
            try {
                model.load(manifest)
                val loaded = withTimeout(5_000) { model.state.first { !it.busy && it.sources.isNotEmpty() } }
                val listed = loaded.sources.single()
                assertTrue(listed.configurable)
                assertEquals(CONFIG_FIXTURE_PKG, listed.pkg)

                model.openSourceSettings(sourceId)
                val opened = checkNotNull(model.state.value.sourceSettings)
                assertEquals(listOf("mirror", "adult", "token"), opened.fields.map { it.key })
                assertEquals("Applied {}", opened.fields.first().summary)

                model.setSourcePreference(sourceId, "mirror", "m.example")
                model.setSourcePreference(sourceId, "adult", false)
                val changed = checkNotNull(model.state.value.sourceSettings)
                assertEquals("m.example", changed.fields.first().value)
                assertEquals("Applied {mirror=Str(value=m.example), adult=Bool(value=false)}", changed.fields.first().summary)

                // The fixture refuses "reject"; the stored value and the source stay as they were.
                assertThrows(IllegalStateException::class.java) { model.setSourcePreference(sourceId, "mirror", "reject") }
                assertEquals("m.example", model.state.value.sourceSettings!!.fields.first().value)

                // Testing needs the source's screen open and the app online.
                model.offline(true)
                assertEquals("Go online to test this source's settings",
                    assertThrows(IllegalStateException::class.java) { model.validateSourceSettings(sourceId) }.message)
                model.offline(false)
                assertEquals("Open this source's settings first",
                    assertThrows(IllegalStateException::class.java) { model.validateSourceSettings(sourceId + 1) }.message)

                model.validateSourceSettings(sourceId)
                val validated = withTimeout(5_000) { model.state.first { it.sourceSettings?.validation?.running == false } }
                assertEquals(SourceValidation(false, true, "Reached m.example"), validated.sourceSettings!!.validation)

                model.closeSourceSettings()
                assertNull(model.state.value.sourceSettings)
                assertEquals("Open this source's settings first",
                    assertThrows(IllegalStateException::class.java) { model.validateSourceSettings(sourceId) }.message)
            } finally {
                model.close()
            }
        }
        // A new session loads the extension with what was saved, before anything else uses it.
        library(dir).use { lib ->
            val model = desktopReaderModel(lib, "1.6.0", AtomicBoolean(true))
            try {
                model.load(manifest)
                withTimeout(5_000) { model.state.first { !it.busy && it.sources.isNotEmpty() } }
                model.openSourceSettings(sourceId)
                val reopened = checkNotNull(model.state.value.sourceSettings)
                assertEquals("Applied {mirror=Str(value=m.example), adult=Bool(value=false)}", reopened.fields.first().summary)

                model.resetSourcePreferences(sourceId, null)
                val reset = checkNotNull(model.state.value.sourceSettings)
                assertEquals("Applied {}", reset.fields.first().summary)
                assertTrue(reset.fields.all { it.isDefault })
            } finally {
                model.close()
            }
        }
    }
}

internal const val CONFIG_FIXTURE_PKG = "io.grimoire.extension.configfixture"

/**
 * A ConfigurableSource built from Java, as a real extension JAR is loaded: its mirror setting's summary
 * shows the last values the host pushed, it refuses the mirror "reject", and its test reports the mirror.
 */
internal fun configurableFixtureManifest(directory: Path): Path {
    val pkg = CONFIG_FIXTURE_PKG
    val className = "$pkg.ConfigSource"
    val classEntry = className.replace('.', '/') + ".class"
    val source = directory.resolve("ConfigSource.java")
    Files.writeString(source, """
        package $pkg;
        import java.util.List;
        import java.util.Map;
        import io.grimoire.api.model.lang.Language;
        import io.grimoire.api.model.novel.Novel;
        import io.grimoire.api.model.pref.ConfigValidationResult;
        import io.grimoire.api.model.pref.PrefValue;
        import io.grimoire.api.model.pref.SourcePreference;
        import io.grimoire.api.source.SourceInfo;
        import io.grimoire.api.source.feature.ConfigurableSource;
        import kotlin.coroutines.Continuation;

        @SourceInfo(name = "Config Fixture", lang = Language.EN, baseUrl = "https://example.test")
        public final class ConfigSource implements ConfigurableSource {
            private String applied = "{}";
            public String getName() { return "Config Fixture"; }
            public Language getLang() { return Language.EN; }
            public Object getNovelDetails(Novel novel, Continuation<? super Novel> completion) { return novel; }
            public List<SourcePreference> getPreferences() {
                return List.of(
                    new SourcePreference.EditText("mirror", "Mirror", "Applied " + applied, "", false),
                    new SourcePreference.Switch("adult", "Adult", null, true),
                    new SourcePreference.EditText("token", "Token", null, "", true));
            }
            public void setPreferences(Map<String, ? extends PrefValue> values) {
                if (String.valueOf(values.get("mirror")).equals("Str(value=reject)")) throw new IllegalArgumentException("refused");
                applied = values.toString();
            }
            public Object validateConfiguration(Continuation<? super ConfigValidationResult> completion) {
                String mirror = applied.replaceAll(".*mirror=Str\\(value=([^)]*)\\).*", "$1");
                return new ConfigValidationResult(true, "Reached " + mirror);
            }
        }
    """.trimIndent())
    val compilerPath = listOf(ConfigurableSource::class.java, Continuation::class.java, Source::class.java)
        .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct()
        .joinToString(File.pathSeparator)
    assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
        "-classpath", compilerPath, "-d", directory.toString(), source.toString()))
    val jar = directory.resolve("source.jar")
    val metadata = Manifest().apply {
        mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        mainAttributes.putValue("Grimoire-Extension-Format", "1")
        mainAttributes.putValue("Grimoire-Source-Package", pkg)
        mainAttributes.putValue("Grimoire-Source-Class", className)
        mainAttributes.putValue("Grimoire-Version-Code", "1")
        mainAttributes.putValue("Grimoire-Version-Name", "1.0")
        mainAttributes.putValue("Grimoire-Source-Version-Code", "1")
        mainAttributes.putValue("Grimoire-Core-Api", "1.6")
        mainAttributes.putValue("Grimoire-Host-Libraries", "")
    }
    JarOutputStream(Files.newOutputStream(jar), metadata).use {
        it.putNextEntry(JarEntry(classEntry))
        Files.copy(directory.resolve(classEntry), it)
        it.closeEntry()
    }
    return Files.writeString(directory.resolve("source.properties"), """
        source.file=source.jar
        source.sha256=${sha256(Files.readAllBytes(jar))}
        source.package=$pkg
        source.class=$className
        source.versionCode=1
        source.versionName=1.0
        source.sourceVersionCode=1
        source.coreApi=1.6
    """.trimIndent())
}
