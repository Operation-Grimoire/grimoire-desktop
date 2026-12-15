package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.NovelKey
import io.grimoire.reading.sync.SyncIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Desktop must derive the same sync ids as the Grimoire Cloud service, or every edit it
 * pushes is refused as `id_mismatch`. The vectors are the shared contract in
 * grimoire-cloud `service/src/ids.rs` (`derivation_matches_the_shared_vectors`).
 */
class SyncIdsContractTest {
    @Test
    fun novelAndChapterIdsMatchTheCloudVectors() {
        val first = SyncIds.novelId(1, "/n/1")
        assertEquals("nvl_l222joi2i4iy4dfyty7sw773vr", first)
        assertEquals(
            "nvl_ctdf6nkgdtay7yztl3xkkbhduz",
            SyncIds.novelId(6047713290093537437, "/fiction/21220/mother-of-learning"),
        )
        val unicode = SyncIds.novelId(-42, "https://example.org/novel/日本語")
        assertEquals("nvl_m7s26fj55vmbya7wmjrilulvks", unicode)
        assertEquals("chp_fmw4mzajk55oc5fjcaa64h5fiy", SyncIds.chapterId(first, "/c/1"))
        assertEquals("chp_ly5dcdrkt3rqaryaa2cajx45uq", SyncIds.chapterId(unicode, "/chapter/第1章"))
    }

    @Test
    fun randomIdsHaveTheServiceShape() {
        val shape = Regex("[a-z2-7]{26}")
        val category = SyncIds.newCategoryId()
        val device = SyncIds.newDeviceId()
        assertTrue(category, category.startsWith("cat_") && shape.matches(category.drop(4)))
        assertTrue(device, device.startsWith("dev_") && shape.matches(device.drop(4)))
        assertNotEquals(SyncIds.newCategoryId(), SyncIds.newCategoryId())
    }

    /**
     * A desktop novel key is (sourceIdFor(package), url). The source id is the first eight bytes of
     * MD5(package name), little-endian, sign bit cleared: the function Android uses, so a novel from
     * the same extension package gets the same sync id on both apps. The values below were computed
     * outside the JVM (Python hashlib) with the cloud's derivation, which reproduces its vectors.
     */
    @Test
    fun desktopNovelKeysDeriveTheSameIdAsOtherClients() {
        val sourceId = sourceIdFor("io.grimoire.extension.en.example")
        assertEquals(7009982702055128976L, sourceId)
        val key = NovelKey(sourceId, "/novel/1")
        assertEquals("nvl_rer2fojm4rkwgurofldmxhxdzs", SyncIds.novelId(key.sourceId, key.url))
        // The same URL from another extension package is another novel.
        assertNotEquals(
            SyncIds.novelId(key.sourceId, key.url),
            SyncIds.novelId(sourceIdFor("io.grimoire.extension.en.other"), key.url),
        )
    }
}
