package com.blitz.downloader.cloud

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class CloudRetentionTest {
    private val day = 86400000L
    private val now = 20000 * day + day/2
    private val zone = TimeZone.getTimeZone("UTC")
    private fun ref(path: String) = Ref(path,20,"b".repeat(64))
    private val note = ref("versions/v1/attachments/abc.enc")
    private fun version(n: Int, days: Int, base: Commit? = null, inherit: Boolean = false): Commit {
        val prefix = "versions/v$n/"
        return Commit(1,"demo","v$n",n.toLong(),if(n == 1) null else "v" + (n-1),now-days*day,
            Scope(true,true,false),ref(prefix+"catalog.json"),ref(prefix+"database.enc"),ref(prefix+"restore.enc"),
            if(n == 1) listOf(note) else emptyList(),"secret",inheritedAttachments = if(inherit) listOf(note) else null,
            tagBase = base?.fullBase())
    }
    private fun entries(commits: List<Commit>) = commits.associate { c ->
        c.versionId to (listOfNotNull(c.catalog,c.database,c.restore)+c.attachments).map {
            DavChild(it.path.substringAfter("versions/" + c.versionId + "/"),false,it.size,c.completedAt)
        }
    }
    private fun report(list: List<Commit>, files: Map<String,List<DavChild>> = entries(list)) =
        retentionReport(list,"demo",list.last().versionId,files,"pending",now,zone)

    @Test fun dailyPointsProtectOldBaselineAndSharedDiagnostics() {
        val base = version(2,10,inherit=true)
        val list = listOf(version(1,12),base,version(3,7,base,true),version(4,6,base,true),
            version(5,0,base,true),version(6,0),version(7,0,version(6,0)))
        val result = report(list)
        assertEquals(4,result.kept)
        assertEquals(setOf("v1","v3","v5"),result.history.map { it.path.split('/')[1] }.toSet())
        assertEquals(120L,result.history.sumOf { it.bytes })
        assertFalse(result.history.any { it.path == note.path || it.path.endsWith(".json") })
        // 同一个附件被多个已退役版本引用时，最多只计算一次。
        val retired = report(listOf(version(1,12),base,version(3,7,base,true),version(4,0)))
        assertEquals(1,retired.history.count { it.path == note.path })
    }

    @Test fun unfinishedRequiresAllPropertiesAndNoResume() {
        val list = listOf(version(1,20))
        val file = DavChild("database.enc",false,90,now-7*day)
        val results = report(list,entries(list)+mapOf(
            "old" to listOf(file,file.copy(name="catalog.json")),
            "pending" to listOf(file), "unknown" to listOf(file.copy(modified=null)),
            "partial" to listOf(file,file.copy(name="restore.enc",size=null)),
            "young" to listOf(file.copy(modified=now-7*day+1)),
            "extra" to listOf(file,file.copy(name="movie.mp4"))
        ))
        assertEquals("versions/old/database.enc",results.incomplete.single().path)
        assertEquals(5,results.skipped)
        assertTrue(results.history.isEmpty())
    }

    @Test fun rejectsIncompleteOrForkedHistoryAndBrokenReferences() {
        val list = listOf(version(1,1),version(2,0,inherit=true))
        val files = entries(list)
        assertTrue(runCatching { report(list,files-"v1") }.isFailure)
        assertTrue(runCatching { report(list,files+("v1" to files.getValue("v1").dropLast(1))) }.isFailure)
        for (bad in listOf(list.last().copy(parentVersionId="other"),list.last().copy(keyId="other"),
                list.last().copy(inheritedAttachments=listOf(note.copy(sha256="a".repeat(64)))))) {
            assertTrue(runCatching { report(listOf(list.first(),bad)) }.isFailure)
        }
    }

    @Test fun onlyDirectDavPropertiesAndStrictDates() {
        val url = "https://example.invalid/dav/versions/v1".toHttpUrl()
        fun xml(href: String, time: String) = """<multistatus xmlns="DAV:"><response>
            <href>$href</href><propstat><status>HTTP/1.1 200 OK</status><prop>
            <resourcetype/><getcontentlength>123</getcontentlength><getlastmodified>$time</getlastmodified>
            </prop></propstat></response></multistatus>"""
        val good = "/dav/versions/v1/restore.enc"
        val child = parseInventory(url,xml(good,"Tue, 02 Jan 2024 12:30:00 GMT")).single()
        assertEquals(123L,child.size)
        assertNotNull(child.modified)
        assertNull(parseInventory(url,xml(good,"??")).single().modified)
        for (bad in listOf("https://other.invalid$good","$good/sub","$good/../extra","/dav/versions/v2/file")) {
            assertTrue(runCatching { parseInventory(url,xml(bad,"")) }.isFailure)
        }
        assertTrue(runCatching { parseInventory(url,"<!DOCTYPE a>"+xml(good,"")) }.isFailure)
    }
}
