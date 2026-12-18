package com.blitz.downloader.data

import com.blitz.downloader.llm.providers.DiagnosticProtocol
import okio.ByteString.Companion.decodeBase64
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticArchiveTest {
    @get:Rule val temp = TemporaryFolder(File("build").canonicalFile)
    private val id = newUuid()
    private val video = "9007199254740999"
    // 两张合成的 8×8 纯色 JPEG。
    private fun jpeg(color: Int): ByteArray {
        val data = if (color == 0x5577aa) "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwClRRRXuHmH/9k=" else "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwCpRRRX0h5Z/9k="
        return data.decodeBase64()!!.toByteArray()
    }
    private val bytes = jpeg(0x5577aa)
    private val picture = Attachment("图0","images/${bytes.digest()}.jpg","high",8,8)
    private val snap = Snapshot(id,video,"openai","gpt-test",listOf(InputPart("只看当前画面"),InputPart(image=picture)),
        mapOf("1" to "蓝色","2" to "绿色"),mapOf("tag:2" to "预算超限 · OMIT"),mapOf("R1" to "只看当前画面"),
        2,emptyList(),emptyMap(),emptyMap(),emptyList(),mapOf("1" to "FIRST"),null,listOf("openai"),"{}",emptyList())
    private fun store() = DiagnosticArchive(temp.root,File(temp.root,"private"))
    private fun initial(a: DiagnosticArchive) = a.publish(snap,pictures = mapOf(picture.path to bytes))

    @Test fun copyIsReadableButCannotAuthorizeUploadOrCleanup() {
        val a = store()
        initial(a)
        val review = DiagnosticEvent(id,"diagnoses",order=1,state="完成",targets=listOf("1","2"),
            findings=mapOf("1" to "符合 · 图0 R1","2" to "不符合"),pictures=listOf(picture))
        a.publish(snap,review)
        val local = DiagnosticEvent(id,"conversations",order=2,state="完成",diagnosis=review.id,
            question="颜色如何",answer="蓝色",pictures=listOf(picture))
        a.publish(snap,local)
        val cloud = local.copy(id=newUuid(),thread=newUuid(),order=3,question="亮度如何",answer="中等",agent=true)
        a.publish(snap,cloud)
        a.publish(snap,cloud.copy(id=newUuid(),order=4,question="有白色吗",answer="没有",pictures=emptyList()))
        val extra = jpeg(0x5577bb)
        val ref = picture.copy(label="补图 · 首次未发送",path="images/${extra.digest()}.jpg",estimatedMs=200)
        a.publish(snap,DiagnosticEvent(id,"corrections",order=5,state="确认",targets=listOf("1"),
            pictures=listOf(ref),question="蓝色占主要面积",learn=true),mapOf(ref.path to extra))
        assertTrue(runCatching { a.clear(snap) }.isFailure)
        val copy = temp.newFolder()
        File(temp.root,id).copyRecursively(File(copy,id))
        val d = DiagnosticArchive(copy,temp.newFolder()).open(id,video)
        assertFalse(d.trusted)
        assertTrue(d.issues.isEmpty())
        assertEquals(listOf(1,2,3,4,5),d.events.map { it.order })
        assertEquals(2,d.manifest.files.count { it.purpose=="image" })
        assertTrue(runCatching { a.open(id,"wrong") }.isFailure)
        File(temp.root,id).copyRecursively(File("build/diagnostic-sample/analyses",id))
    }

    @Test fun interruptedCommitAndStorageFailureKeepPreviousRevision() {
        val a = store()
        initial(a)
        val e = DiagnosticEvent(id,"conversations",order=1,state="结果未确认，可能已计费",question="Q")
        for (failure in listOf(IOException("power"),SecurityException("denied"),IOException("space"))) {
            val failing = DiagnosticArchive(temp.root,File(temp.root,"private")) { throw failure }
            assertTrue(runCatching { failing.publish(snap,e) }.isFailure)
            assertEquals(1,a.open(id,video).manifest.revision)
        }
        a.publish(snap,e)
        assertEquals("Q",store().open(id,video).events.single().question)
        val other = File(temp.root,"$id/unknown.txt").apply { writeText("preserve") }
        a.clear(snap)
        assertTrue(other.exists())
    }

    @Test fun rejectsCorruptionTraversalMissingImagesAndUnknownVersions() {
        val a = store()
        initial(a)
        val f = File(temp.root,"$id/manifest-1.json")
        val original = f.readText()
        for (bad in listOf(original.replace("snapshot.json","../snapshot.json"),
            original.replace("\"schemaVersion\":1","\"schemaVersion\":2"),"x".repeat(4194305))) {
            f.writeText(bad)
            assertTrue(runCatching { a.open(id,video) }.isFailure)
        }
        f.writeText(original)
        val img = File(temp.root,"$id/${picture.path}")
        img.writeText("bad")
        assertFalse(a.open(id,video).usable)
        img.delete()
        assertFalse(a.open(id,video).usable)
        assertEquals(snap, a.open(id,video).snapshot)
    }

    @Test fun sameVideoHasDistinctSnapshotsAndNeutralReview() {
        val a = store()
        initial(a)
        val other = snap.copy(analysisUuid=newUuid(),version=3)
        a.publish(other,pictures=mapOf(picture.path to bytes))
        assertEquals(2L,a.open(id,video).snapshot.version)
        val wire = DiagnosticPrompts.review(snap,listOf("1","2")) { bytes }
        val prompt = wire.mapNotNull { it.text }.joinToString()
        assertTrue("1, 2" in prompt && "FIRST" !in prompt && "OMIT" !in prompt)
        assertArrayEquals(bytes,wire.last().bytes)
        assertTrue(runCatching { DiagnosticPrompts.review(snap,listOf("3")) { bytes } }.isFailure)
        assertTrue(runCatching { DiagnosticPrompts.review(snap.copy(redacted=true),listOf("1")) { bytes } }.isFailure)
    }

    @Test fun chatOnlySendsSelectedHistoryAndImages() {
        val a = store()
        initial(a)
        val old = DiagnosticEvent(id,"conversations",order=1,state="完成",answer="x".repeat(25000))
        a.publish(snap,old)
        val next = old.copy(id=newUuid(),order=2,answer="recent")
        a.publish(snap,next)
        val d = a.open(id,video)
        val p = DiagnosticPrompts.plan(d,"question",listOf("1"),false,null,listOf(picture),true,null,listOf(old.id,next.id),"a")
        assertEquals(listOf(1),p.omitted)
        assertTrue("recent" in p.event.scope && "FIRST" in p.event.scope)
        val blank = DiagnosticPrompts.plan(d,"question",emptyList(),true,null,emptyList(),false,null,emptyList(),"a")
        assertEquals("",blank.event.scope)
        val cont = DiagnosticPrompts.plan(d,"new",listOf("1"),true,blank.event,emptyList(),true,null,listOf(next.id),"a")
        assertEquals("",cont.event.scope)
        assertEquals(blank.event.thread,cont.event.thread)
        assertTrue(runCatching { DiagnosticPrompts.plan(d,"x".repeat(25000),emptyList(),false,null,emptyList(),false,null,emptyList(),"a") }.isFailure)
    }

    @Test fun validatesEachItemIndependently() {
        val one = """{"tagId":"1","decision":"符合","images":[0],"visible":"蓝","support":"蓝","against":"无","missing":"无","rules":["R1"]}"""
        val two = one.replace("\"1\"","\"2\"").replace("[0]","[1]")
        fun checkRows(rows: String,raw: Set<String>?=null) = DiagnosticProtocol.check("""{"judgments":[$rows]}""",
            listOf("1","2","3"),0,setOf("R1"),listOf("1"),"3",raw)
        val result = checkRows("$one,$two")
        assertTrue(result.getValue("1").startsWith("符合"))
        assertTrue(result.getValue("2").contains("无效"))
        assertTrue(result.getValue("3").contains("未返回"))
        assertTrue(checkRows(one,emptySet()).getValue("1").contains("矛盾"))
        assertTrue(checkRows("$one,$one").getValue("1").contains("重复"))
        assertTrue(checkRows(one.replace("R1","R7")).getValue("1").contains("无效"))
        assertTrue(checkRows(one.replace("\"1\"","\"3\"")).getValue("3").contains("无效"))
    }
}
