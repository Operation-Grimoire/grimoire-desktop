package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * What the desktop and Android installs of [AndroidDesktopConvergence] share: the source id of each
 * extension, and Android's mirror and tables as the test copies them.
 */
class AndroidSyncParityTest {
    /**
     * A novel is keyed by its source id on both apps, and sync names it by that id and its address.
     * Each app derives the id from the extension's package, the Android `applicationId` that the
     * desktop build of an extension carries as `Grimoire-Source-Package`.
     */
    @Test fun everyExtensionHasOneSourceIdThatBothAppsSync() {
        val ids = EXTENSIONS.associateWith(::sourceIdFor)
        for ((pkg, id) in ids) {
            // Android's `LoadedExtension.id`: the low 63 bits of the MD5 of the package, little-endian.
            val digest = MessageDigest.getInstance("MD5").digest(pkg.toByteArray(Charsets.UTF_8))
            val expected = (0 until 8).fold(0L) { id, at -> id or ((digest[at].toLong() and 0xff) shl (8 * at)) } and Long.MAX_VALUE
            assertEquals(pkg, expected, id)
            // Positive: the desktop mirror leaves a record of source 0 or below alone, and so does Android's of 0.
            assertTrue(pkg, id > ANDROID_LOCAL_SOURCE_ID)
        }
        assertEquals(EXTENSIONS.size, ids.values.toSet().size)
    }

    /**
     * The copy of Android's mirror and tables is Android's own. Runs where `GRIMOIRE_ANDROID_CHECKOUT`
     * names a checkout of Operation-Grimoire/grimoire at 2a9d4645, the legacy peer exercised by AndroidDesktopConvergence.
     */
    @Test fun theAndroidMirrorAndTablesAreAndroidsOwn() {
        val checkout = System.getenv("GRIMOIRE_ANDROID_CHECKOUT")?.takeIf { it.isNotBlank() }?.let(::File)
        assumeTrue("GRIMOIRE_ANDROID_CHECKOUT names no Android checkout", checkout != null)
        val sync = File(checkout, "app/src/main/java/io/grimoire/app/data/sync")
        val android = File(sync, "LibraryMirror.kt").readText()
            .replaceFirst("package io.grimoire.app.data.sync\n", "package io.grimoire.desktop\n")
            .replaceFirst(
                "import io.grimoire.app.data.book.LOCAL_SOURCE_ID\n",
                "import io.grimoire.desktop.ANDROID_LOCAL_SOURCE_ID as LOCAL_SOURCE_ID\n",
            )
            .replaceFirst("class LibraryMirror(", "class AndroidLibraryMirror(")
            .replace("is SyncRecord.Other -> Unit", "is SyncRecord.Other, is SyncRecord.Repo, is SyncRecord.Source -> Unit")
        val copy = File("src/test/kotlin/io/grimoire/desktop/AndroidLibraryMirror.kt").readLines().dropWhile { it.startsWith("//") }
        assertEquals(android, copy.joinToString("\n", postfix = "\n"))

        fun words(text: String) = text.replace(Regex("\\s+"), " ")
        val schema = words(File(sync, "LibrarySyncSchema.kt").readText())
        for (statement in AndroidSchema.sync.drop(AndroidSchema.sync.size - 2)) assertTrue(statement, words(statement) in schema)
        // Room's generated code, where the checkout has been built.
        val room = File(checkout, "app/build/generated/ksp/debug/kotlin/io/grimoire/app/data/local/AppDatabase_Impl.kt")
        if (room.isFile) {
            val generated = room.readText()
            for (statement in AndroidSchema.room) assertTrue(statement, statement in generated)
        }
    }

    private companion object {
        /** The `applicationId` of each extension in Operation-Grimoire/grimoire-extensions. */
        val EXTENSIONS = listOf(
            "io.grimoire.extension.all.libgen",
            "io.grimoire.extension.ar.arabnovels", "io.grimoire.extension.ar.arnovel", "io.grimoire.extension.ar.azorafly",
            "io.grimoire.extension.ar.cenele", "io.grimoire.extension.ar.galaxynovels", "io.grimoire.extension.ar.golden",
            "io.grimoire.extension.ar.hizomanga", "io.grimoire.extension.ar.kolnovel", "io.grimoire.extension.ar.linovels",
            "io.grimoire.extension.ar.mtlarabic", "io.grimoire.extension.ar.novelsparadise", "io.grimoire.extension.ar.novltime",
            "io.grimoire.extension.ar.rewayahfans", "io.grimoire.extension.ar.rewayatclub", "io.grimoire.extension.ar.rewayatfans",
            "io.grimoire.extension.ar.riwayatarab", "io.grimoire.extension.ar.seanovel",
            "io.grimoire.extension.en.azurechronicles", "io.grimoire.extension.en.caleredhair", "io.grimoire.extension.en.foxaholic",
            "io.grimoire.extension.en.lightnovelstranslations", "io.grimoire.extension.en.novelbuddy",
            "io.grimoire.extension.en.novelfull", "io.grimoire.extension.en.novgo", "io.grimoire.extension.en.royalroad",
            "io.grimoire.extension.en.webnovel", "io.grimoire.extension.en.zlibrary",
        )
    }
}
