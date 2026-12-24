package com.blitz.core.cloud

import org.junit.Assert.*
import org.junit.Test

class ModelsTest {
    private val sha = "ab".repeat(32)
    private val path = "media/ab/$sha"
    private val image = Member(1, "image", "$path.jpg", MAX_FILE_BYTES, sha)
    private val video = Member(1, "video", "$path.mp4", 1, sha)
    private val item = Item(
        "00023", "a", listOf("t"), "video", "", 1_700_000_000_123L, 1_700_000_000L, null,
        false, true, true, image.copy(role = "cover"), listOf(video), null
    )

    @Test fun fileBoundsAndDigest() {
        assertEquals(Digest(MAX_FILE_BYTES, sha), image.ref.digest)
        video.check()
        image.check()
        for (size in listOf(-1L, 0L, MAX_FILE_BYTES + 1)) {
            assertThrows(IllegalArgumentException::class.java) { image.copy(size = size).check() }
        }
        for (bad in listOf(sha.uppercase(), sha.drop(1), sha + "a", "z".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { image.ref.copy(sha256 = bad).check() }
        }
    }

    @Test fun mediaPathsAndRoles() {
        for (ext in listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif")) {
            image.copy(path = "$path.$ext").check()
            image.copy(role = "cover", path = "$path-12-ab.$ext").check()
        }
        video.copy(role = "live", path = "$path-ff-01.mp4").check()
        for (bad in listOf("$path.mp4", "$path-x.jpg", "$path.jpg/..", "/$path.jpg",
            path.replace("/ab/", "/aa/") + ".jpg", path.dropLast(1) + "a.jpg")) {
            assertThrows(IllegalArgumentException::class.java) { image.copy(path = bad).check() }
        }
    }

    @Test fun distinctKeysAndOriginalUnits() {
        val labels = listOf(Label("a", "同名"), Label("t", "同名"))
        val catalog = Catalog(1, "demo", "v1", labels, labels, listOf(item))
        catalog.check()
        val work = catalog.items.single()
        assertEquals("00023", work.id)
        assertEquals(1_700_000_000_123L, work.downloadedAtMs)
        assertEquals(1_700_000_000L, work.publishedAtSec)
        assertNull(work.summary)
        assertEquals(listOf(video, item.cover), work.files())
    }
}
