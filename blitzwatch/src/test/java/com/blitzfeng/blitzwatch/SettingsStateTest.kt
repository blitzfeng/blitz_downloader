package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.data.*
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.ui.*
import com.blitzfeng.blitzwatch.playback.Space
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class SettingsStateTest {
    private val scope = LibraryScope("https://localhost/", 3, "demo")
    private val rev = HomeRevision(scope, "a", 1, "v", "digest", 0)
    private val local = LibraryState(scope, 0, 10000, revision = rev, session = 3)

    @Test fun savedIsNotTestOrSyncSuccess() {
        val blank = ConnectionState(Step.IDLE)
        assertTrue(blank.savedSummary(LibraryState()).contains("尚未配置"))
        assertTrue(blank.copy(locked = true).savedSummary(LibraryState()).contains("授权读取失败"))
        val draft = blank.copy(saved = scope, step = Step.READY, permission = "草稿", password = "秘密")
        val text = draft.savedSummary(local)
        assertTrue(text.contains("尚未检查"))
        assertFalse(text.contains("草稿") || text.contains("秘密"))
        assertTrue(SettingsSync(local, null, null).summary.contains("0 条视频"))
        val building = SettingsSync(LibraryState(scope, checking = true), null, null)
        assertFalse(building.enabled)
        assertTrue(building.summary.contains("正在建立") && building.counts.contains("待查"))
        val offline = SettingsSync(local.copy(count = 8, problem = Problem.NETWORK), null, null)
        assertTrue(offline.summary.contains("8 条") && offline.summary.contains("已保留"))
        assertFalse(SettingsSync(local.copy(problem = Problem.EXPIRED), null, null).enabled)
    }

    @Test fun lateStatusAndRebinding() {
        val old = SyncStatus("a", session = 3, result = "列表只读")
        assertNull(local.copy(session = 4).currentStatus(old))
        assertNull(local.copy(scope = scope.copy(accountId = 5)).currentStatus(old))
        assertNull(local.copy(problem = Problem.EXPIRED).currentStatus(old))
        val data = ListTotals(false, 1, 12345, "服务备份失败", 17, 6, 2, "旧记录")
        val blocked = SettingsSync(local, null, data.copy(isolated = true))
        assertNull(blocked.totals)
        assertFalse(blocked.summary.contains("17 张") || blocked.summary.contains("旧记录"))
        assertTrue(SettingsSync(local, old.copy(issue = SyncIssue.SPACE), data).isolated)
        val restored = SettingsSync(local, local.currentStatus(old), data)
        for (label in listOf("列表只读", "17 张", "6 项待同步", "服务备份失败", "冲突副本"))
            assertTrue(restored.summary.contains(label))
        assertTrue(SettingsSync(local, old.copy(issue = SyncIssue.MISSING), data).summary.contains("未部署"))
    }

    @Test fun firstAndLaterReadErrors() = runBlocking {
        var attempt = 0
        val stored = WatchSettings(appearance = Appearance.DARK)
        val model = PreferenceState(this, flow {
            if (++attempt == 1) throw IOException("秘密")
            emit(stored)
            if (attempt == 2) throw IOException("秘密")
        }).apply { start() }
        yield()
        assertTrue(model.state.value.temporary)
        model.save(Preference.THEME) { fail("临时值不应写回") }
        model.retryRead()
        yield()
        assertTrue(model.state.value.readFailed)
        assertFalse(model.state.value.temporary)
        assertEquals(stored, model.state.value.settings)
        model.save(Preference.THEME) { fail("中断时不应写入") }
        model.retryRead()
        yield()
        assertTrue(model.state.value.writable)
        assertEquals(stored, model.state.value.settings)
    }

    @Test fun sameItemSerializesWhileOtherFailuresSurvive() = runBlocking {
        val disk = MutableStateFlow(WatchSettings())
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val model = PreferenceState(owner, disk).apply { start() }
            model.state.first { it.writable }
            val gate = CompletableDeferred<Unit>()
            model.save(Preference.COUNT) { gate.await(); throw IOException("秘密") }
            model.save(Preference.COUNT) { disk.value = disk.value.copy(playCount = PlayCount(99)) }
            model.save(Preference.THEME) { throw IOException("秘密") }
            model.save(Preference.LOOP) { disk.value = disk.value.copy(loop = true) }
            val pending = model.state.first { it.settings?.loop == true }
            assertEquals(setOf(Preference.COUNT), pending.saving)
            assertEquals(3, pending.settings?.playCount?.times)
            gate.complete(Unit)
            val saved = model.state.first { it.settings?.playCount?.times == 99 }
            assertEquals(setOf(Preference.THEME), saved.failed)
            assertFalse(saved.notice(Preference.THEME)!!.contains("秘密"))
            model.save(Preference.THEME) { disk.value = disk.value.copy(appearance = Appearance.DARK) }
            assertTrue(model.state.first { it.settings?.appearance == Appearance.DARK }.failed.isEmpty())
            assertEquals(disk.value, PreferenceState(owner, disk).apply { start() }.state.first { it.writable }.settings)
        } finally {
            owner.cancel()
        }
    }

    @Test fun storageRequiresFreshSnapshotEvenIfBusyWasNeverObserved() = runBlocking {
        val actions = StorageActions(this)
        val before = StorageSnapshot(actions.revision, Space(14541L, 0, null, 20000), null, null)
        assertTrue(actions.ready(before))
        actions.quota(1L) {}
        actions.awaitIdle()
        assertFalse(actions.busy)
        assertFalse(actions.ready(before))
        val after = before.copy(revision = actions.revision, space = Space(0, 0, null, 0))
        assertTrue(actions.ready(after))
        val gate = CompletableDeferred<Unit>()
        actions.quota(2L) { gate.await(); throw IOException() }
        assertFalse(actions.ready(after))
        actions.quota(3L) { fail("在途写入不可重入") }
        gate.complete(Unit)
        actions.awaitIdle()
        assertFalse(actions.ready(after))
        assertFalse(actions.ready(before))
        assertTrue(actions.ready(after.copy(revision = actions.revision)))
        assertTrue(actions.quotaResult!!.contains("未保存"))
    }
}
