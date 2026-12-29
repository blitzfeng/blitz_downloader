package com.blitz.downloader.cloud

import com.blitz.core.nas.NasError
import com.blitz.core.nas.NasFailure
import org.junit.Assert.*
import org.junit.Test

class HomeBackupTest {
    private val home = BackupTarget.HOME
    private val vps = BackupTarget.VPS
    private val account = Account("https://home.invalid:5245/dav/", "fixture", "synthetic")

    @Test fun newShortcutsDefaultToHomeWithoutReassigningLegacyWork() {
        assertEquals(home, BackupPolicy.resolve(null))
        assertEquals(home, BackupPolicy.resolve("obsolete"))
        for (target in listOf(vps, home, vps)) {
            assertEquals(target, BackupPolicy.resolve(target.name))
            assertEquals(vps, BackupTarget.fromWork(null))
            assertEquals(home, BackupTarget.fromWork(home.name))
        }
    }

    @Test fun onlyExplicitVpsSelectionAllowsOptedInTagBackup() {
        for (selected in BackupTarget.entries) {
            for (target in BackupTarget.entries) {
                assertEquals(selected == vps && target == vps,
                    BackupPolicy.allowsTags(selected, target, enabled = true, paused = false))
                assertFalse(BackupPolicy.allowsTags(selected, target, enabled = false, paused = false))
                assertFalse(BackupPolicy.allowsTags(selected, target, enabled = true, paused = true))
            }
        }
    }

    @Test fun homeShortcutRequiresConfirmedMatchingAccountLibraryAndSavedSite() {
        val config = Config(account, "demo", Scope(false,false,false), null, false, true, false)
        val site = "https://home.invalid:5245/"
        val selected = BackupPolicy.resolve(null)
        val destination = selected.destination(account, "demo")
        fun ready(root: String?) = BackupPolicy.ready(selected, config, config.generation, destination, root)
        assertTrue(ready(site))
        assertFalse(ready(null))
        assertFalse(ready(""))
        assertFalse(ready("https://other.invalid:5245/"))
        assertFalse(ready("https://home.invalid:5246/"))
        assertFalse(BackupPolicy.ready(selected, null, config.generation, destination, site))
        assertFalse(BackupPolicy.ready(selected, config, "old", destination, site))
        assertFalse(BackupPolicy.ready(selected, config, config.generation, selected.destination(account, "other"), site))
        assertFalse(BackupPolicy.ready(selected, config, config.generation, config.destination, site))
        assertTrue(BackupPolicy.ready(vps, config, config.generation, config.destination, null))
    }

    @Test fun fullDiskShortcutAndSavedRootUseExactlyTheExistingBackupDirectory() {
        val site = "https://home.invalid:5245/"
        val folder = HomeBackupRoot.FULL_DISK
        val full = Account(folder.address(site), account.user, account.password)
        assertEquals(site + "dav/BlitzDownloader/", full.address)
        assertEquals(folder, HomeBackupRoot.check(full.root().encodedPath))
        assertTrue(HomeBackupRoot.matches(site, full.address))
        assertTrue(HomeBackupRoot.matches(site, account.address))
        assertFalse(HomeBackupRoot.matches(null, full.address))
        assertFalse(HomeBackupRoot.matches("https://other.invalid:5245/", full.address))
        val config = Config(full, "demo", Scope(false,false,false), null, false, true, false)
        val destination = home.destination(full, "demo")
        assertTrue(BackupPolicy.ready(home, config, config.generation, destination, site))
        assertFalse(BackupPolicy.ready(home, config, config.generation, home.destination(account, "demo"), site))
        for (path in listOf("/dav/v1/", "/dav/Media/", "/dav/blitzdownloader/",
                "/dav/BlitzDownloader/extra/", "/dav/BlitzDownloader/../", "/dav/%42litzDownloader/")) {
            assertFalse(HomeBackupRoot.matches(site, site.removeSuffix("/") + path))
            assertThrows(Problem::class.java) { HomeBackupRoot.check(path) }
        }
    }

    @Test fun legacyWorkerAndStateStayOnVps() {
        assertEquals(vps, BackupTarget.fromWork(null))
        assertEquals(home, BackupTarget.fromWork("HOME"))
        assertNull(BackupTarget.fromWork("other"))
        assertEquals("cloud_queue", vps.queue)
        assertEquals("cloud", vps.directory)
        assertEquals("blitz.cloud.v1", vps.alias)
        assertEquals("cloud-publish", vps.work)
        assertNotEquals(vps.queue, home.queue)
        assertNotEquals(vps.directory, home.directory)
        assertNotEquals(vps.alias, home.alias)
        assertNotEquals(vps.work, home.work)
        assertNotEquals(vps.notificationId, home.notificationId)
    }

    @Test fun destinationIsStableAcrossRoutesButBoundToTargetSiteAccountAndLibrary() {
        val id = home.destination(account, "demo")
        val old = hash(account.destination() + "demo")
        assertEquals(old, vps.destination(account, "demo"))
        assertNotEquals(old, id)
        assertEquals(id, home.destination(Account(account.address.dropLast(1), account.user, "new"), "demo"))
        assertNotEquals(id, home.destination(Account("https://else.invalid:5245/dav/", account.user, "new"), "demo"))
        assertNotEquals(id, home.destination(Account(account.address, "other", "new"), "demo"))
        assertNotEquals(id, home.destination(account, "other"))
    }

    @Test fun releasedVpsVideoIsAnExplicitGapAndDoesNotAuthorizeReleaseFromHome() {
        val bytes = "fixture".byteInputStream().transfer()
        val member = Member(1,"video","media/${bytes.sha256.take(2)}/${bytes.sha256}.mp4",bytes.size,bytes.sha256)
        val link = VideoLink("work", vps.destination(account, "demo"), "vps-version", member,
            "Download/bDouyin/videos/fixture.mp4", "", true)
        val gap = link.homeGap("work", false)
        assertTrue(gap.description.contains("VPS"))
        assertFalse(gap.description.contains(link.path))
        assertNotEquals(gap.signature, link.copy(path = "changed").homeGap("work", false).signature)
        val catalog = Catalog(1, "demo", "version", emptyList(), emptyList(), emptyList())
        val plan = Plan(catalog, emptyMap(), null, emptyList(), emptyList(), listOf(gap))
        assertThrows(Problem::class.java) { plan.requireApproved(emptySet()) }
        assertThrows(Problem::class.java) { plan.requireApproved(setOf(gap.signature)) }
        assertTrue(plan.cloudPaths.isEmpty())
        assertTrue(plan.unique.isEmpty())
        val config = Config(account, "demo", Scope(false,false,false), null, false, true, false)
        assertThrows(Problem::class.java) { link.copy(target = home.destination(account, "demo")).remote(config) }
    }

    @Test fun policyFailuresPauseWithSpecificSafeReason() {
        for (reason in listOf(NasError.WIFI_REQUIRED, NasError.NETWORK_CHANGED, NasError.CLOSED, NasError.TARGET)) {
            val failure = NasFailure(reason)
            assertFalse(retryable(failure, 0))
            assertEquals(reason.hint, failure.display())
        }
    }
}
