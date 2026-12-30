package com.blitz.downloader.cloud

import com.blitz.core.nas.NasError
import com.blitz.core.nas.NasFailure
import org.junit.Assert.*
import org.junit.Test

class HomeBackupTest {
    private val home = BackupTarget.HOME
    private val vps = BackupTarget.VPS
    private val account = Account("https://home.invalid:5245/dav/", "fixture", "synthetic")

    @Test fun onlyExplicitHomeSwitchCoversNewGaps() {
        fun config(skip: Boolean?) = Config(account,"demo",Scope(false,false,false),null,false,true,false,
            approvedGaps = setOf("known"),skipMissing = skip)
        val gaps = listOf("known","new").map { MediaGap("work","video","缺少封面",true,it) }
        assertEquals(setOf("known","new"),config(true).allowedGaps(home,gaps))
        assertTrue(config(false).allowedGaps(home,gaps).isEmpty())
        assertEquals(setOf("known"),config(null).allowedGaps(home,gaps))
        assertFalse(config(null).prefersSkipping)
        assertEquals(setOf("known"),config(true).allowedGaps(vps,gaps))
        assertTrue(config(true).allowedGaps(home,emptyList()).isEmpty())
        assertFalse(json.toJson(gaps.first().copy(displayName="本机标题")).contains("本机标题"))
    }

    @Test fun homeSelectionNeverChoosesArbitraryLibrary() {
        assertTrue(safeId.matches(requireNotNull(homeLibrary(emptyList(), null))))
        assertEquals("only", homeLibrary(listOf("only"), null))
        assertNull(homeLibrary(listOf("one","two"), null))
        assertNull(homeLibrary(listOf("one","two"), "absent"))
        assertEquals("two", homeLibrary(listOf("one","two"), "two"))
    }

    @Test fun personalTargetDoesNotInheritManualAuthorityOrRotateWithSession() {
        val site = "https://home.invalid:5245/"
        val scope = "a".repeat(64)
        val one = Account.personal(site, scope)
        val renewed = json.fromJson(json.toJson(one), Account::class.java)
        assertEquals(one.destination(), renewed.destination())
        assertEquals("", renewed.password)
        assertEquals(home.destination(one, "demo"), home.destination(Account.personal(site, scope), "demo"))
        assertNotEquals(one.destination(), Account.personal(site, "b".repeat(64)).destination())
        assertNotEquals(one.destination(), Account.personal("https://other.invalid:5245/", scope).destination())
        assertNotEquals(one.destination(), Account(one.address, "personal", "synthetic").destination())
        assertNotEquals(home.destination(one, "demo"), home.destination(one, "other"))
        assertThrows(IllegalArgumentException::class.java) { WebDav(one) }
        val old = json.fromJson("""{"address":"https://home.invalid:5245/dav/","user":"fixture","password":"synthetic"}""",
            Account::class.java)
        assertNull(old.personalId)
        assertEquals(account.destination(), old.destination())
        val denied = com.blitz.core.nas.PersonalFailure("设备已撤销")
        assertFalse(retryable(denied, 0))
        assertEquals("设备已撤销", denied.display())
    }

    @Test fun authorizedPersonalShortcutNeedsOnlyBackupSetupUntilConfirmed() {
        val site = "https://home.invalid:5246/"
        val id = PersonalBackupState("a".repeat(64), ready = true, backup = true)
        val personal = Account.personal(site, id.scope)
        val saved = Config(personal, "demo", Scope(false,false,false), null, false, true, false)
        fun check(config: Config?, login: PersonalBackupState? = id, url: String? = site,
                  generation: String? = config?.generation, destination: String? = config?.let {
                      home.destination(it.account, it.library)
                  }) = BackupPolicy.shortcutBlocker(home, config, generation, destination, url, login)
        assertEquals(QuickBackup.PREPARE, check(null))
        assertEquals(QuickBackup.REFRESH, check(null, id.copy(ready = false, backup = false)))
        assertEquals(QuickBackup.AUTHORIZE, check(saved, id.copy(backup = false)))
        assertEquals(QuickBackup.SETUP, check(saved, null))
        assertEquals(QuickBackup.SETUP, check(null, null))
        assertEquals(QuickBackup.PREPARE, check(saved, id.copy(scope = "b".repeat(64))))
        assertEquals(QuickBackup.PREPARE, check(saved, url = "https://other.invalid:5246/"))
        assertEquals(QuickBackup.PREPARE, check(saved, generation = null))
        assertEquals(QuickBackup.PREPARE, check(saved, generation = "old"))
        assertEquals(QuickBackup.PREPARE, check(saved, destination = home.destination(personal, "other")))
        val manual = Config(account, "demo", Scope(false,false,false), null, false, false, false)
        assertEquals(QuickBackup.PREPARE, check(manual))
        assertNull(check(manual, null, "https://home.invalid:5245/"))
        assertNull(check(saved))
        assertNull(BackupPolicy.shortcutBlocker(vps, manual, manual.generation, manual.destination, null, null))
    }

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
