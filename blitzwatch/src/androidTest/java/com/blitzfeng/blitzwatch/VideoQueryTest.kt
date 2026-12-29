package com.blitzfeng.blitzwatch

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.library.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class VideoQueryTest {
    @Test fun migratePopulatedV1AndReopenWithoutLosingCatalog() = migrate(1)
    @Test fun migratePopulatedV2AndKeepWatched() = migrate(2)
    @Test fun migratePopulatedV3AndKeepRound() = migrate(3)

    @Test fun migratePopulatedV4AndKeepPending() = migrate(4)

    @Test fun migratePopulatedV5AndKeepOffline() = migrate(5)
    @Test fun migratePopulatedV6AndKeepAll() = migrate(6)
    @Test fun migratePopulatedV7WithoutGuessingTarget() = migrate(7)
    @Test fun migratePopulatedV8KeepsVpsVideosOutsideHomeOrder() = migrate(8)

    private fun migrate(version: Int) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "p22-${UUID.randomUUID()}.db"
        try {
            val schema = instrumentation.context.assets.open("${WatchDatabase::class.java.name}/$version.json")
                .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                db.setForeignKeyConstraintsEnabled(true)
                val tables = schema.getJSONArray("entities")
                for (i in 0 until tables.length()) {
                    val table = tables.getJSONObject(i)
                    fun create(item: JSONObject) {
                        db.execSQL(item.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                    }
                    create(table)
                    val indices = table.getJSONArray("indices")
                    for (j in 0 until indices.length()) create(indices.getJSONObject(j))
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                db.execSQL("INSERT INTO libraries VALUES('old',17,'v17','digest',520,789,?,7,'demo',1,1,1,1,2)", arrayOf(demo.site))
                db.execSQL("INSERT INTO authors VALUES('old','a','远山')")
                db.execSQL("INSERT INTO tags VALUES('old','t','自然')")
                db.execSQL("INSERT INTO videos VALUES('old','001','a','海边',NULL,1200,1,12,1,1,1,1)")
                db.execSQL("INSERT INTO video_tags VALUES('old','001','t')")
                db.execSQL("INSERT INTO media_assets VALUES('old','001','cover','cover.jpg','image',123)")
                db.execSQL("INSERT INTO media_assets VALUES('old','001','video','clip.mp4','video',456)")
                if (version >= 2) db.execSQL("INSERT INTO watched_videos VALUES('old','001')")
                if (version >= 3) {
                    db.execSQL("INSERT INTO play_history VALUES(1,'old','001',100,8000)")
                    db.execSQL("INSERT INTO playback_progress(localId,purpose,roundId,source,shuffled,videoId,sha256,size,ordinal,total,pass,positionMs,intent,updatedMs) VALUES('old','recent','r','作者',0,'001','video',456,0,1,2,8000,'PAUSED',100)")
                    db.execSQL("INSERT INTO playback_queue_items VALUES('old','recent',0,'001','001')")
                }
                if (version >= 4) {
                    db.execSQL("INSERT INTO playlists VALUES('old','p','列表',1,1,'列表',1,NULL,0,1,1,0)")
                    db.execSQL("INSERT INTO playlist_items VALUES('old','p','001','op',0)")
                    db.execSQL("INSERT INTO sync_operations VALUES(1,'op','old','p',NULL,'create','列表',1,1)")
                    db.execSQL("INSERT INTO sync_arguments VALUES('op','001','op',0)")
                }
                if (version >= 5) {
                    db.execSQL("INSERT INTO offline_files(localId,videoId,role,path,sha256,size,token,title,author) VALUES('old','001','video','clip.mp4','video',456,'original','海边','远山')")
                    db.execSQL("INSERT INTO download_tasks(localId,videoId,role,path,sha256,size,token,manual,status,written) VALUES('old','002','video','2.mp4','video',456,'partial',1,'PAUSED',123)")
                    db.execSQL("INSERT INTO offline_exclusions VALUES('old','003')")
                }
                db.version = version
            }
            repeat(2) {
                val db = Room.databaseBuilder(context, WatchDatabase::class.java, name).build()
                try {
                    val base = db.library().baseline(demo)
                    assertTrue(base.complete)
                    val revision = HomeRevision(demo, "old", 17, "v17", "digest", 1)
                    assertEquals(revision, base.library!!.revision)
                    assertEquals(9, db.openHelper.readableDatabase.version)
                    assertNull(db.library().allVideos("old").single().homeOrder)
                    assertNull(db.playlists().quickTarget("old"))
                    if (version >= 5) {
                        val copy = db.offline().files("old").single()
                        assertEquals("original", copy.token)
                        assertNull(copy.savedMs)
                        assertEquals(123L, db.offline().tasks("old").single().written)
                        assertEquals(listOf("003"), db.offline().excluded("old"))
                    } else {
                        assertTrue(db.offline().files("old").isEmpty())
                        assertTrue(db.offline().tasks("old").isEmpty())
                    }
                    if (version >= 4) {
                        assertTrue(db.playlists().find("old", "p")!!.recent)
                        assertEquals("001", db.playlists().items("old", "p").single().videoId)
                        assertEquals("op", db.playlists().pending("old").single().operationId)
                        assertEquals("001", db.playlists().arguments("old", "op").single().videoId)
                    } else assertTrue(db.playlists().pending("old").isEmpty())
                    val query = VideoQuery(author = "a", liked = true, collected = true,
                        watched = if (version == 1) Watched.UNSEEN else Watched.SEEN).toggle("t")
                    assertEquals(listOf("001"), db.orderedIds(revision, query))
                    assertEquals(Cover("cover.jpg", "image", 123), db.window(revision, 0)!![0]!!.cover)
                    assertEquals(if (version == 1) 0 else 1, db.preview(revision, query.copy(watched = Watched.SEEN)))
                    if (version < 3) assertNull(db.viewing().point("old")) else {
                        val point = db.viewing().point("old")!!
                        assertNull(point.origin)
                        assertEquals(2L, point.pass)
                        assertEquals(8000L, point.positionMs)
                        assertEquals(listOf("001"), db.round(point)!!.ids)
                        assertEquals(8000L, db.viewing().last("old")!!.positionMs)
                    }
                } finally {
                    db.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun stableKeysIntersectionAndLiteralSearch() = runBlocking {
        LibraryFixture().use { f ->
            val revision = f.apply(Sample(7)).library.revision
            val id = revision.localId
            val item = f.dao.video(id, "00")!!
            f.dao.writeVideos(listOf(item.copy(title = " 春日_100%'AbC", summary = "摘要", liked = true, diggCount = null)))
            f.dao.addLinks(listOf(VideoTag(id, "00", "1")))
            val all = VideoQuery()
            suspend fun ids(q: VideoQuery) = f.db.orderedIds(revision, q)!!
            for (key in listOf(" 春日 ", "_", "%", "'", "ABC", "春日_100%'abc")) {
                assertEquals(listOf("00"), ids(all.copy(keyword = key)))
            }
            assertTrue(ids(all.copy(keyword = "摘要")).isEmpty())
            assertEquals(ids(all), ids(all.copy(keyword = "   ")))
            assertEquals(7, ids(all.copy(keyword = "同名")).size)
            assertEquals(listOf("同名"), f.db.suggestions(revision, all.copy(keyword = "无结果")))
            assertTrue(f.db.suggestions(revision, all.copy(author = "缺失"))!!.isEmpty())
            val both = all.toggle("0").toggle("1")
            assertEquals(listOf("00"), ids(both))
            assertEquals(ids(all), ids(both.copy(anyTag = true)))
            assertEquals(4, ids(all.toggle("1")).size)
            assertEquals(3, ids(all.copy(author = "1")).size)
            assertTrue(ids(both.copy(author = "1")).isEmpty())
            assertEquals(listOf("00"), ids(both.copy(liked = true, collected = true)))
            assertEquals(listOf(1, 0), f.db.candidates(revision, both, Facet.AUTHOR)!!.map { it.count })
            assertEquals(setOf("0", "1"), f.db.candidates(revision, all, Facet.TAG)!!.map { it.key }.toSet())
            val huge = TagKeys(List(1100) { "字,$it" } + "1")
            assertEquals(ids(all.toggle("1")), ids(VideoQuery(tags = huge, anyTag = true)))
            assertTrue(ids(VideoQuery(tags = huge)).isEmpty())
            for (order in VideoOrder.entries) {
                val q = all.copy(order = order)
                val snapshot = ids(q)
                assertEquals("00", snapshot.last())
                for ((i, video) in snapshot.withIndex()) assertEquals(i, f.db.window(revision, 0, video, q)!!.position)
            }
            val before = ids(all)
            val updated = f.apply(Sample(2, 2, swap = true)).library.revision
            assertEquals(7, before.size)
            assertNull(f.db.orderedIds(revision, all))
            assertNull(f.db.preview(revision, all))
            assertNull(f.db.candidates(revision, all, Facet.AUTHOR))
            assertEquals(0, f.db.preview(updated, all.toggle("0")))
            assertEquals(2, f.db.preview(updated, all.toggle("1")))
        }
    }

    @Test fun watchedBelongsOnlyToThisDeviceSiteAccountAndLibrary() = runBlocking {
        LibraryFixture().use { f ->
            val r = f.apply(Sample(7)).library.revision
            val seen = VideoQuery(author = "0", watched = Watched.SEEN).toggle("0")
            val unseen = seen.copy(watched = Watched.UNSEEN)
            f.db.window(r, 0)
            assertEquals(0, f.db.preview(r, seen))
            assertEquals(4, f.db.preview(r, unseen))
            f.db.openHelper.writableDatabase.execSQL("INSERT INTO watched_videos VALUES (?,?)", arrayOf(r.localId, "00"))
            f.reopen()
            assertEquals(listOf("00"), f.db.orderedIds(r, seen))
            assertEquals(3, f.db.preview(r, unseen))
            for (scope in listOf(demo.copy(site = "https://localhost/"), demo.copy(accountId = 9), demo.copy(libraryId = "other"))) {
                val other = f.apply(Sample(7, library = scope.libraryId), scope).library.revision
                assertEquals(0, f.db.preview(other, seen))
                assertEquals(4, f.db.preview(other, unseen))
            }
            LibraryFixture().use { second ->
                val other = second.apply(Sample(7)).library.revision
                assertEquals(0, second.db.preview(other, seen))
            }
            val next = f.apply(Sample(6, 2)).library.revision
            assertEquals(1, f.db.preview(next, seen))
            val empty = f.apply(Sample(0, 3)).library.revision
            assertEquals(0, f.db.preview(empty, seen))
        }
    }

    @Test fun offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales() = runBlocking {
        for (n in listOf(3000, 5000, 10000)) LibraryFixture().use { f ->
            val r = f.apply(Sample(n)).library.revision
            f.reopen()
            for (order in VideoOrder.entries) {
                val q = VideoQuery(author = "0", keyword = "合成", collected = true,
                    watched = Watched.UNSEEN, order = order, anyTag = true).toggle("0").toggle("1")
                val start = SystemClock.elapsedRealtime()
                val first = f.db.window(r, 0, query = q)!!
                val loaded = SystemClock.elapsedRealtime()
                val ids = f.db.orderedIds(r, q)!!
                val exported = SystemClock.elapsedRealtime()
                assertEquals(n / 2, first.total)
                assertEquals(first.total, ids.toSet().size)
                val sorted = (0 until n step 2).sortedWith(compareByDescending<Int> {
                    when (order) {
                        VideoOrder.DOWNLOADED -> if (it == 0) null else it % 7
                        VideoOrder.PUBLISHED -> if (it % 3 == 0) null else it % 17
                        VideoOrder.LIKES -> it % 5
                    }
                }.thenByDescending { "0$it" })
                assertEquals(sorted.map { "0$it" }, ids)
                val actual = mutableListOf<String>()
                for (i in ids.indices step HOME_PAGE_SIZE) {
                    val page = f.db.window(r, 0, ids[i], q)!!
                    assertEquals(i, page.position)
                    assertEquals(first.total, page.total)
                    assertTrue(page.videos.size <= HOME_PAGE_SIZE * 3)
                    for (j in i until minOf(i + HOME_PAGE_SIZE, ids.size)) actual.add(page[j]!!.videoId)
                }
                assertEquals(ids, actual)
                assertEquals(ids.lastIndex, f.db.window(r, 0, ids.last(), q)!!.position)
                Log.i("P22Query", "n=$n order=$order firstMs=${loaded-start} idsMs=${exported-loaded} hits=${ids.size}")
            }
        }
    }
}
