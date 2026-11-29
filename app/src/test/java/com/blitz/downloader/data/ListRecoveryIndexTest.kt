package com.blitz.downloader.data

import com.blitz.downloader.api.AwemeItem
import com.blitz.downloader.data.db.RecoveryFile
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class ListRecoveryIndexTest {
    private val id = "7390000000000000001"
    private fun item(fields: String): AwemeItem = Gson().fromJson(
        """{"video":{"duration":1200},"author":{"nickname":"小_林","sec_uid":"author"},"desc":"日落 / 海边 ＃晚风",${fields}}""",
        AwemeItem::class.java)

    @Test fun lightweightPageCanRecoverWithoutPlayUrl() {
        val page = item(""""group_id":"$id"""")
        val detail = page.listRecoveryDetail()!!
        assertEquals(id, detail.awemeId)
        assertEquals(setOf("小_林_日落 _ 海边"), historicalVideoNames(detail))
        assertNull(page.copy(awemeId = "", idStr = "7390000000000000002").listRecoveryDetail())
        assertNull(page.copy(awemeId = "", groupId = "abc").listRecoveryDetail())
        assertNull(page.copy(awemeId = "", groupId = null).listRecoveryDetail())
        assertNull(page.copy(awemeId = "", video = null).listRecoveryDetail())
    }

    @Test fun historicalNamesRetainBothByteLimitsAndTopicFallback() {
        val detail = item(""""aweme_id":"$id"""").listRecoveryDetail()!!
        assertEquals(setOf("小_林_$id", "小_林_#"), historicalVideoNames(detail.copy(description = "#日落# ＃海边")))
        val names = historicalVideoNames(detail.copy(description = "海".repeat(100)))
        assertEquals(2, names.size)
        assertTrue(names.any { it.toByteArray().size <= 200 })
        assertTrue(names.any { it.endsWith("海".repeat(80)) })
    }

    @Test fun groupIdMayDifferFromWorkIdButWorkIdentifiersMustAgree() {
        val group = "7390000000000000002"
        val page = item(""""aweme_id":"$id","group_id":"$group","id_str":"$id","statistics":{"aweme_id":"$id"}""")
        assertEquals(id, page.listRecoveryDetail()?.awemeId)
        assertNull(page.copy(idStr = group).listRecoveryDetail())
        assertNull(page.copy(statistics = page.statistics!!.copy(awemeId = group)).listRecoveryDetail())
        assertNull(page.copy(awemeId = "").listRecoveryDetail())
    }

    @Test fun downloadAndRecoveryAgreeOnTopicPositionsAndKeepOriginalDescription() {
        val detail = item(""""aweme_id":"$id"""").listRecoveryDetail()!!
        for ((desc, body) in mapOf("#开头 小船" to "小船", "小船#日落 回家" to "小船 回家",
            "小船\n＃海边 #晚风" to "小船", "#日落#＃晚风＃" to id)) {
            val d = detail.copy(author = "\n小_林\n", description = desc)
            val grid = com.blitz.downloader.model.VideoItemUiModel(id = id, title = desc, authorNickname = "小_林",
                descRaw = desc, coverUrl = null, downloadUrl = null, isSelected = false)
            val base = com.blitz.downloader.download.BatchDownloadCoordinator.buildFileNameBase(grid)
            val legacy = "小_林_$body"
            assertEquals(if (body == id) legacy else "${legacy}_$id", base)
            assertTrue(legacy in historicalVideoNames(d))
            assertEquals(desc, d.description)
        }
    }

    @Test fun repeatedObservationsPreserveLikesAndNamedFolders() {
        val like = RecoveryListSource("like").relation(0, 1)
        val unnamed = RecoveryListSource("collects", "7").relation(0, 0)
        val folder = RecoveryListSource("collects", "7", "舞蹈").relation(0, 0)
        val other = RecoveryListSource("collects", "9", "户外").relation(0, 0)
        val merged = like.merge(unnamed).merge(folder).merge(other).merge(like)
        assertEquals(folder.copy(labels = "like|舞蹈|户外"), merged)
        assertEquals(merged, merged.merge(folder))
        val renamed = RecoveryListSource("collects", "7", "编舞").relation(1, 0)
        assertEquals(renamed.copy(labels = "like|户外|编舞"), merged.merge(renamed))
    }

    @Test fun distinctLocalCopiesAndCoversSurviveIndexing() {
        val detail = item(""""aweme_id":"$id"""").listRecoveryDetail()!!
        val name = historicalVideoNames(detail).single()
        fun file(kind: String, path: String, group: String, work: String? = null) =
            RecoveryFile("s", path, path, kind, group, 100, 0, "hash", work, null, false)
        val video = file("VIDEO", "videos/$name.mp4", name)
        val copy = video.copy(logicalPath = "videos/$name (1).mp4")
        val cover = file("COVER", "covers/$name.webp", name)
        val numberedCover = cover.copy(logicalPath = "covers/$name (1).jpg")
        val fullWidth = video.copy(logicalPath = "videos/$name（1）.mp4", groupKey = "$name（1）")
        val fullWidthCover = cover.copy(logicalPath = "covers/$name（1）.webp", groupKey = "$name（1）")
        val foreign = video.copy(logicalPath = "videos/作者_7390000000000000002.mp4", awemeId = "7390000000000000002")
        val index = ListRecoveryIndex(listOf(video, copy, fullWidth, cover, numberedCover, fullWidthCover, foreign))
        assertEquals(listOf(video.logicalPath, copy.logicalPath, fullWidth.logicalPath), index.videos(detail).map { it.logicalPath })
        assertEquals(listOf(cover), index.covers(video))
        assertEquals(listOf(numberedCover), index.covers(copy))
        assertEquals(listOf(fullWidthCover), index.covers(fullWidth))
        assertEquals(emptyList<RecoveryFile>(),index.covers(video.copy(logicalPath = "videos/$name(1).mp4")))
    }

    @Test fun aliasOnlyClaimsItsSelectedAccountAndItsOwnPrefix() {
        val detail = item(""""aweme_id":"$id"""").listRecoveryDetail()!!
        val aliases = RecoveryAuthorAliases(listOf(com.blitz.downloader.data.db.RecoveryAuthorAlias("旧", "现名", detail.authorId)),
            listOf("旧_另一作者"))
        fun video(stem: String) = RecoveryFile("s", "videos/$stem.mp4", "p", "VIDEO", stem, 100, 0, "hash", null, null, false)
        val first = video("旧_山")
        val longer = video("旧_另一作者_山")
        val index = ListRecoveryIndex(listOf(first, longer), aliases)
        fun matches(name: String, authorId: String, desc: String) =
            index.videos(detail.copy(author = name, authorId = authorId, description = desc)).map { it.logicalPath }
        assertEquals(listOf(first.logicalPath), matches("现名", detail.authorId, "山#话题"))
        assertTrue(matches("旧", "other", "山").isEmpty())
        assertTrue(matches("旧", "", "山").isEmpty())
        assertTrue(matches("现名", detail.authorId, "另一作者_山").isEmpty())
        assertEquals(listOf(longer.logicalPath), matches("旧_另一作者", "other", "山"))
    }

    @Test fun numberedWorkIdFromOldScanTakesPriorityOverDescription() {
        val detail = item(""""aweme_id":"$id"""").listRecoveryDetail()!!
        val legacy = historicalVideoNames(detail).single()
        fun video(stem: String) = RecoveryFile("s", "videos/$stem.mp4", "p", "VIDEO", stem, 100, 0, "hash", null, null, false)
        val direct = video("小林_${id}（2）")
        val index = ListRecoveryIndex(listOf(video(legacy),direct))
        assertEquals(listOf(direct.logicalPath),index.videos(detail).map { it.logicalPath })
    }
}
