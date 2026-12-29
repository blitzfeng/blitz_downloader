package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.videoKey
import java.io.File
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

internal class HomeIndexTest {
    private val revision = "a".repeat(32)
    private val sha = "b".repeat(64)
    private val image = """{"path":".blitz/thumbnails/collections/$sha.jpg","bytes":5,"sha256":"$sha"}"""
    private val album = """{"剪辑":{"title":"风景","previews":[$image],"videos":["剪辑/2.mp4","剪辑/1.mp4"]}}"""
    private fun row(id: String, path: String, kind: String = "video", missing: Boolean = false, cover: String = "") =
        """{"id":"${id.repeat(32)}","version":"$sha","kind":"$kind","path":"$path","size":8,
           "missing":$missing,"mtime":10000000,"previews":[$cover]}"""

    private fun index(
        part: String, count: Int, albums: String = "{}", source: HomeSource = HomeSource.Media,
        edit: (String) -> String = { it },
    ) = runBlocking {
        val data = part.toByteArray()
        val ref = """{"bytes":${data.size},"path":"${source.base}$revision/0.json","sha256":"${data.toByteString().sha256().hex()}"}"""
        val manifest = """{"format":"blitz.home","schemaVersion":1,"sourceId":"${source.name}","revision":"$revision",
            "generated":"2026-12-27T00:00:00+00:00","count":$count,"parts":[$ref],"albums":$albums}"""
        homeIndex(source) { path, _ -> if (path.endsWith("manifest.json")) edit(manifest).toByteArray() else data }
    }

    @Test fun publishedSampleIsRecognizedAndEmptyVideosAreNotPlayed() = runBlocking {
        val dir = File("../docs/home-index-v1")
        val result = homeIndex(HomeSource.Media) { path, _ -> File(dir, path.substringAfterLast('/')).readBytes() }
        assertTrue(result.videos.isEmpty())
    }

    @Test fun videoSelectionPreservesOrderAndCoverRoles() {
        val first = row("1", "剪辑/1.mp4", cover = image)
        val second = row("2", "剪辑/2.mp4")
        val rows = "[$first,$second]"
        val videos = index(rows, 2, album, HomeSource.Collections).videos
        assertEquals(listOf("2.mp4", "1.mp4"), videos.map { it.item.title })
        assertEquals("album_cover", videos.first().albumCover?.role)
        assertEquals("cover", videos.last().item.cover?.role)
        assertEquals("风景", videos.first().author.name)
        assertThrows(ConnectionFailure::class.java) {
            index(rows, 2, album.replace("/2.mp4", "/1.mp4"), HomeSource.Collections)
        }
        assertThrows(ConnectionFailure::class.java) {
            index(rows, 2, album.replace("collections", "media"), HomeSource.Collections)
        }
        val media = index("""[$second,${row("a", "pic.jpg", "image")},${row("b", "x.mp4", missing = true)}]""", 3)
        assertEquals("Media/剪辑/2.mp4", media.videos.single().item.members.single().path)
    }

    @Test fun rejectsBrokenVersionsBeforeDelivery() {
        val sample = row("1", "片段/a.mp4")
        for ((from, to) in listOf("blitz.home" to "blitz.cloud", "Media" to "Collections",
            "$revision/0" to "other/0", "$revision/0" to "$revision/../0",
            "\"bytes\":" to "\"bytes\":1", "\"sha256\":\"" to "\"sha256\":\"a")) {
            assertThrows(ConnectionFailure::class.java) { index("[$sample]", 1) { it.replace(from, to) } }
        }
        assertThrows(ConnectionFailure::class.java) { index("[$sample]", 2) }
        assertThrows(ConnectionFailure::class.java) { index("[$sample,$sample]", 2) }
        for (bad in listOf("../x", "a//b", "/x", "a/%2e%2e/x", "a/./b", "x:y", "a/token.txt")) {
            assertThrows(ConnectionFailure::class.java) { index("[${row("1", bad)}]", 1) }
        }
    }

    @Test fun cacheNamespaceIncludesSiteAccountSourceEntryAndContentVersion() {
        val scope = LibraryScope("site", 1, HomeSource.Media.libraryId)
        val item = Asset("id", "v", "video", "Media/clip.mp4", sha, 9)
        val original = videoKey(scope, item)
        for (other in listOf(scope.copy(site = "other"), scope.copy(accountId = 2),
            scope.copy(libraryId = HomeSource.Collections.libraryId), scope.copy(libraryId = "Media"))) {
            assertNotEquals(original, videoKey(other, item))
        }
        assertNotEquals(original, videoKey(scope, item.copy(videoId = "other")))
        assertNotEquals(original, videoKey(scope, item.copy(sha256 = "a".repeat(64))))
        assertEquals(original, videoKey(scope, item.copy(path = "Media/moved.mp4")))
    }

    @Test fun folderBoundarySearchAndFlatSorting() {
        fun item(path: String, title: String, modified: Long) = HomeRow(title, title, path, path, modified,
            null, null, null, null, null)
        val rows = listOf(item("风景", "A", 2), item("风景/山", "B", 3), item("风景线", "C", 1))
        val folder = homeListing(rows, "风景", "", HomeOrder.NAME)
        assertEquals(listOf("山"), folder.directories)
        assertEquals("A", folder.videos.single().title)
        assertEquals(listOf("B", "A", "C"), homeListing(rows, null, "", HomeOrder.MODIFIED).videos.map { it.title })
        assertEquals("B", homeListing(rows, null, "山", HomeOrder.NAME).videos.single().title)
    }
}
