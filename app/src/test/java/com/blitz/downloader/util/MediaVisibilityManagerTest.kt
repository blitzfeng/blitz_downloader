package com.blitz.downloader.util

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaVisibilityManagerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun diagnosticScanFindsNestedPicturesOnlyAndStaysInsideRoot() {
        val root = temp.newFolder("ai-diagnostics").canonicalFile
        fun create(name: String) = File(root, name).apply { parentFile!!.mkdirs(); writeText("fixture") }
        val jpg = create("analyses/a/images/image.jpg")
        val png = create("analyses/b/images/subfolder/image.PNG")
        create(".nomedia")
        create("analyses/a/snapshot.json")
        create("analyses/a/images/clip.mp4")
        val other = temp.newFolder("other")
        val external = File(other, "external.jpg").apply { writeText("untouched") }
        Files.createSymbolicLink(File(root, "outside").toPath(), other.toPath())
        Files.createSymbolicLink(File(root, "link.jpg").toPath(), external.toPath())
        assertEquals(setOf(jpg.path, png.path), MediaVisibilityManager.scanPaths(root, true).toSet())
    }

    @Test fun imageAndVideoScanStillIncludesLivePhotosAndExcludesMarkers() {
        val root = temp.newFolder("images")
        val jpg = temp.newFile("images/pic_01.jpg")
        val live = temp.newFile("images/pic_01.mp4")
        temp.newFile("images/.nomedia")
        temp.newFolder("images", "other")
        temp.newFile("images/other/other.jpg")
        assertEquals(setOf(jpg.path, live.path), MediaVisibilityManager.scanPaths(root, false).toSet())
    }
}
