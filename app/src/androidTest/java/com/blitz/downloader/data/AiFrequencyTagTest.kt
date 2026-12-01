package com.blitz.downloader.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.TagSuggestionRequestBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AiFrequencyTagTest {
    @Test
    fun requestFiltersByCurrentRootBeforeSelectingFourTags() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = VideoTagRepository(context, db)
            val outfits = listOf("长裙", "短裙", "衬衣", "礼服")
            val looks = listOf("甜美", "清冷", "英气", "明艳")
            val tags = listOf(TagEntity("穿搭", categoryOnly = true), TagEntity("裙装", parentTagName = "穿搭"),
                TagEntity("颜值", categoryOnly = true)) +
                outfits.map { TagEntity(it, parentTagName = "裙装") } + looks.map { TagEntity(it, parentTagName = "颜值") }
            db.tagDao().insertAll(tags.mapIndexed { index, tag -> tag.copy(id = index + 1L) })
            repeat(5) { i ->
                val video = "video-$i"
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = video, downloadType = "post",
                    userName = "作者", videoAuthorSecUserId = "author"))
                repo.addTags(video, outfits + if (i < 2) looks else emptyList())
            }
            repo.recomputeAuthorTagFrequency()
            suspend fun request(threshold: Int = 2) = repo.getAvailableTagEntities().let { all ->
                TagSuggestionRequestBuilder.build(
                    coverImage = ImagePart(byteArrayOf(), false), keyFrames = emptyList(), desc = "", tags = all,
                    authorProfile = repo.getAuthorProfileForAi("author", threshold, all.associateBy { it.tagName }),
                    existingTagNames = setOf("短裙"),
                )
            }
            suspend fun setFrequency(root: String, enabled: Boolean) {
                val tag = db.tagDao().getAllEntities().first { it.tagName == root }
                assertNull(repo.saveTagConfiguration(root, tag.description, tag.enableAi, tag.isExclusive,
                    tag.categoryOnly, frequency = TagFrequencySettings(enabled = enabled)))
            }

            assertEquals(outfits.toSet(), request().authorProfile!!.topTags.map { it.tagName }.toSet())
            setFrequency("穿搭", false)
            val filtered = request()
            val profile = filtered.authorProfile!!
            assertEquals(looks.toSet(), profile.topTags.map { it.tagName }.toSet())
            assertEquals(5, profile.sampleCount)
            assertTrue(profile.topTags.all { it.count == 2 && it.ratio == 0.4f })
            assertTrue(filtered.tagVocabulary.map { it.name }.containsAll(outfits))
            assertEquals(listOf("短裙"), filtered.existingTags.map { it.name })
            assertEquals((outfits + looks).toSet(), repo.getHighFrequencyTagsForAuthor("author", 2).toSet())
            setFrequency("颜值", false)
            assertNull(request().authorProfile)
            repo.clearParentTag("裙装")
            assertEquals(outfits.toSet(), request().authorProfile!!.topTags.map { it.tagName }.toSet())
            assertTrue(repo.setParentTag("裙装", "穿搭"))
            assertNull(request().authorProfile)
            setFrequency("颜值", true)
            assertEquals(looks.toSet(), request().authorProfile!!.topTags.map { it.tagName }.toSet())
            repo.clearParentTag("长裙")
            assertTrue(request().authorProfile!!.topTags.any { it.tagName == "长裙" })
            setFrequency("长裙", false)
            assertEquals(looks.toSet(), request().authorProfile!!.topTags.map { it.tagName }.toSet())

            assertNull(repo.saveTagConfiguration("颜值", "", true, false, false,
                frequency = TagFrequencySettings(preferChildren = true)))
            repeat(5) { repo.addTag("video-$it", "颜值") }
            repo.recomputeAuthorTagFrequency()
            assertEquals(looks.toSet(), request().authorProfile!!.topTags.map { it.tagName }.toSet())
            assertEquals(listOf("颜值"), request(threshold = 3).authorProfile!!.topTags.map { it.tagName })
        } finally {
            db.close()
        }
    }
}
