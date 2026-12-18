package com.blitz.downloader.data

import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.DiagnosticReply
import com.blitz.downloader.llm.TagSuggestionRequestBuilder
import com.blitz.downloader.model.PreferenceDecision
import com.blitz.downloader.model.PreferenceJudgment
import com.blitz.downloader.model.PreferenceLearningPolicy
import com.blitz.downloader.model.PreferenceSource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

class DiagnosticTurnsTest {
    @get:Rule val temp = TemporaryFolder(File("build").canonicalFile)
    private val id = newUuid()
    private val bytes = byteArrayOf(7,4,1)
    private val image = Attachment("图0","images/${bytes.digest()}.jpg","high",1,1)
    private val s = Snapshot(id,"video","openai","gpt-test",listOf(InputPart("prompt"),InputPart(image=image)),
        mapOf("1" to "蓝"),emptyMap(),mapOf("R1" to "蓝"),1,emptyList(),emptyMap(),emptyMap(),
        emptyList(),emptyMap(),null,emptyList(),"{}",emptyList())
    private var epoch = "a"
    private var full = false
    private var calls = 0
    private var staged: DiagnosticEvent? = null
    private lateinit var archive: DiagnosticArchive
    private val vault = object : ConversationVault {
        val tokens = mutableMapOf<String,String>()
        override fun save(turn: DiagnosticEvent, binding: String, next: String) { tokens[binding] = next }
        override fun load(turn: DiagnosticEvent, binding: String) = tokens[binding]
    }
    private fun session() = DiagnosticTurns(archive,vault,{ epoch },{ it },{ staged = it })
    private fun read() = archive.open(id,"video")
    private fun plan(d: Dossier, previous: DiagnosticEvent? = null) =
        DiagnosticPrompts.plan(d,"Q",listOf("1"),true,previous,emptyList(),false,null,emptyList(),epoch)

    @Before fun setup() {
        archive = DiagnosticArchive(temp.root,temp.newFolder()) { if (full) throw IOException("full") }
        archive.publish(s,pictures=mapOf(image.path to bytes))
    }

    @Test fun exclusionsDistinguishCurrentAndReferenceAndNeverRewriteTheOriginal() {
        assertTrue(s.excludedWorks(listOf("video")).isEmpty())
        val snapshot = s.copy(sources = listOf("ref", "other", "ref", "video"))
        assertEquals(emptyList<ExcludedWork>(), snapshot.excludedWorks(listOf("unrelated")))
        assertEquals(listOf(ExcludedWork("ref",false)), snapshot.excludedWorks(listOf("ref")))
        assertEquals(listOf(ExcludedWork("video",true), ExcludedWork("ref",false)),
            snapshot.excludedWorks(listOf("ref","video","other-video")))
        assertTrue(snapshot.excludedWorks(emptyList()).isEmpty())
        assertEquals(listOf("ref", "other", "ref", "video"), snapshot.sources)
        assertEquals(listOf(image), snapshot.pictures)
    }

    @Test fun legacyThresholdOnlyDoesNotBlockButHistoricalTextAndMixedReferencesStayProtected() {
        val threshold = image.copy(label = "门槛1")
        val only = s.copy(thresholds = listOf("1"), sources = listOf("example"),
            parts = listOf(InputPart("当次提示"),InputPart("蓝 × 夯 · 刚达标"),InputPart(image = threshold),
                InputPart("当前待分析图片 0（封面）"),InputPart(image = image)))
        val excluded = listOf("video", "example")
        val legacy = archiveJson.fromJson(archiveJson.toJson(only), Snapshot::class.java)
        assertNull(legacy.historySources)
        assertTrue(legacy.excludedWorks(excluded).isEmpty())
        for (text in listOf("同作者历史案例 1，仅供参考。", "【同作者历史审核参考样例】")) {
            val mixed = legacy.copy(parts = legacy.parts.take(1) + InputPart(text) + legacy.parts.drop(1))
            assertTrue(mixed.excludedWorks(excluded).single().uncertain)
        }
        val preference = legacy.copy(parts = listOf(InputPart("【关联审核文本案例】")) + legacy.parts.drop(1))
        assertTrue(preference.excludedWorks(excluded).single().uncertain)
        assertEquals(listOf(ExcludedWork("example",false)),
            preference.copy(historySources = listOf("example")).excludedWorks(excluded))
        assertEquals(listOf(ExcludedWork("video", true)),
            s.copy(sources = listOf("video"), historySources = listOf("video")).excludedWorks(excluded))
    }

    @Test fun consentEpochAndIdentityGuardContinuation() = runBlocking {
        val turns = session()
        val first = read()
        turns.send(first,plan(first)) { _,_,_,prior ->
            assertNull(prior)
            DiagnosticReply("answer","9","remote-id")
        }
        val saved = read()
        val old = requireNotNull(session().previous(saved))
        assertEquals("9",old.usage)
        assertNull(turns.previous(saved.copy(snapshot=s.copy(model="changed"))))
        assertNull(turns.previous(saved.copy(snapshot=s.copy(analysisUuid=newUuid()))))
        assertNull(turns.previous(saved.copy(events=listOf(old.copy(diagnosis=newUuid())))))
        assertNull(turns.previous(saved.copy(events=listOf(old.copy(thread=newUuid())))))
        val stale = plan(saved,old)
        epoch = "after-disable-and-reenable"
        assertNull(turns.previous(saved))
        assertTrue(runCatching { turns.send(saved,stale) { _,_,_,_ -> calls++; error("unexpected") } }.isFailure)
        assertEquals(0,calls)
        assertFalse(temp.root.walkTopDown().filter { it.extension=="json" }.any { "remote-id" in it.readText() })
    }

    @Test fun revokedDuringRequestAndStorageDisabledDoNotContinue() = runBlocking {
        for (next in listOf("remote",null)) {
            val d = read()
            session().send(d,plan(d)) { _,_,_,_ ->
                if (next != null) epoch = "revoked"
                DiagnosticReply("answer",null,next)
            }
            assertNull(session().previous(read()))
            assertEquals("answer",read().events.last().answer)
        }
    }

    @Test fun expiredChainDoesNotRetryOrResendHistory() = runBlocking {
        val d = read()
        session().send(d,plan(d)) { _,_,_,_ -> DiagnosticReply("original",null,"old") }
        val saved = read()
        session().send(saved,plan(saved,session().previous(saved))) { parts,_,_,prior ->
            calls++
            assertEquals("old",prior)
            assertFalse(parts.any { it.text?.contains("original") == true })
            throw IOException("expired")
        }
        assertEquals(1,calls)
        assertNull(session().previous(read()))
        assertTrue(read().events.last().state.contains("可能已计费"))
    }

    @Test fun doubleTapCancellationAndLateReply() = runBlocking {
        val d = read()
        val plan = plan(d)
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch {
            session().send(d,plan) { _,_,_,_ ->
                calls++
                sent.complete(Unit)
                withContext(NonCancellable) { release.await() }
                DiagnosticReply("late",null,"late-token")
            }
        }
        sent.await()
        assertTrue(read().events.single().state.contains("可能已计费"))
        assertNull(session().previous(read()))
        assertTrue(runCatching { session().send(d,plan) { _,_,_,_ -> calls++; error("double") } }.isFailure)
        job.cancel()
        release.complete(Unit)
        job.join()
        assertEquals(1,calls)
        assertTrue(read().events.single().answer.isEmpty())
        assertNull(session().previous(read()))
    }

    @Test fun noSendBeforeDurableWriteAndRetryOnlySaves() = runBlocking {
        val d = read()
        val plan = plan(d)
        full = true
        assertTrue(runCatching { session().send(d,plan) { _,_,_,_ -> calls++; error("unexpected") } }.isFailure)
        full = false
        assertEquals(0,calls)
        assertTrue(runCatching {
            session().send(d,plan) { _,_,_,_ ->
                calls++
                full = true
                DiagnosticReply("cached","11","next")
            }
        }.isFailure)
        full = false
        assertNull(session().previous(read()))
        session().retrySave(read(),requireNotNull(staged))
        assertEquals("cached",session().previous(read())?.answer)
        assertTrue(runCatching { session().retrySave(read(),requireNotNull(staged)) }.isFailure)
        assertEquals(1,calls)
    }

    @Test fun timeoutPersistsAcrossReopen() = runBlocking {
        val d = read()
        session().send(d,plan(d)) { _,_,_,_ -> calls++; throw SocketTimeoutException() }
        val pending = read().events.single()
        assertTrue(pending.state.contains("可能已计费"))
        assertNull(session().previous(read()))
        assertEquals(1,calls)
    }

    @Test fun focusFiltersBeforeApplyingLimit() {
        val tags = (1L..8L).map { TagEntity("tag$it",id=it,enableAi=it!=1L,categoryOnly=it==2L) }
        assertEquals(emptyList<Long>(),TagSuggestionRequestBuilder.focusIds(tags))
        assertEquals(listOf(3L,4L,5L,6L,7L),TagSuggestionRequestBuilder.focusIds(tags,listOf(99L,3L)+(1L..8L)))
    }

    @Test fun manualEvidenceHasPriorityButDoesNotSurviveExclusionOrRevocation() {
        val decision = PreferenceDecision(1,PreferenceJudgment.POSITIVE,PreferenceSource.HUMAN_ADD)
        val original = LearningCase("v",1,1,"test",listOf(1L),listOf(decision),"","",listOf("cover"),"cover","hash")
        val manual = original.copy(corrections=listOf(HumanEvidence(1,"人工依据","proof","digest")))
        val tags = listOf(TagEntity("蓝",id=1))
        val cases = List(PreferenceLearningPolicy.MAX_IMAGES) { original.copy(id="a$it") } + manual
        val leaves = PreferenceLearningPlanner.leaves(cases,tags,emptyMap())
        assertTrue(leaves.all { it.photos.size <= PreferenceLearningPolicy.MAX_IMAGES })
        assertEquals("proof",leaves.flatMap { it.photos }.single { it.caseId=="v" }.path)
        assertTrue(leaves.any { "人工依据" in it.input("n") })
        assertNotEquals(manual.stamp(),original.stamp())
        assertNull(manual.inLearningScope(setOf(1L)))
        assertEquals("cover",PreferenceLearningPlanner.leaves(listOf(original),tags,emptyMap()).single().photos.single().path)
    }
}
