package com.blitz.downloader.probe

import androidx.test.platform.app.InstrumentationRegistry
import android.net.ConnectivityManager
import com.easytier.jni.EasyTierJNI
import org.junit.Assert.*
import org.junit.Test
import java.net.*

class NativeSmoke {
    @Test fun encryptedConfigurationSurvivesReopenAndRejectsTampering() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "probe.settings.test"
        val file = java.io.File(ctx.noBackupFilesDir,name)
        val vault = ProbeVault(ctx,name)
        val profile = Profile.parse("""
            ipv4 = "10.10.20.7/24"
            network_name = "temporary-test-network"
            network_secret = "temporary-test-secret"
            uri = "udp://127.0.0.1:11010"
            irrelevant = "discarded"
        """)
        try {
            vault.save(ProbeSettings(profile,"test.invalid","test","dummy-password","Videos",
                key="dummy-api-token",model="sample",compact=false,selectCell=true,video=true))
            val data = file.readBytes()
            assertFalse(data.decodeToString().contains("dummy-"))
            val restored = requireNotNull(ProbeVault(ctx,name).load())
            assertTrue(restored.profile?.savedFields() == profile.savedFields())
            assertFalse(restored.encode().decodeToString().contains("discarded"))
            assertTrue(restored.site == "test.invalid" && restored.login == "test" && restored.folder == "Videos")
            assertTrue(restored.password == "dummy-password" && restored.key == "dummy-api-token")
            assertTrue(restored.model == "sample" && restored.video && !restored.compact && restored.selectCell)
            data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
            file.writeBytes(data)
            assertTrue(runCatching { vault.load() }.isFailure)
            val old = org.json.JSONObject(restored.encode().decodeToString())
            for (k in listOf("seconds","mib","lanes","kib","compare")) old.remove(k)
            assertEquals(SpeedPlan(),ProbeSettings.decode(old.toString().toByteArray()).speed)
            val custom = SpeedPlan(120,512,8,4096,false)
            vault.save(ProbeSettings(speed=custom))
            assertEquals(custom,vault.load()?.speed)
            old.remove("dualStack")
            assertTrue(ProbeSettings.decode(old.toString().toByteArray()).dualStack)
            vault.save(ProbeSettings(dualStack=false))
            assertFalse(requireNotNull(vault.load()).dualStack)
            vault.save(ProbeSettings())
            assertNull(vault.load()?.profile)
        } finally {
            vault.clear()
        }
        assertNull(vault.load())
        assertFalse(file.exists())
    }

    @Test fun startAndReleaseTwice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.blitz.downloader.nasprobe",ctx.packageName)
        val profile = Profile.parse("""
            ipv4 = "10.10.20.7/24"
            network_name = "blitz-local-test"
            network_secret = "local-only-test-secret"
            uri = "udp://127.0.0.1:11010"
        """)
        val net = requireNotNull(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork)
        repeat(2) {
            val tunnel = Tunnel(profile)
            EasyTierJNI.selectNetwork(net.networkHandle)
            assertEquals(0,EasyTierJNI.runNetworkInstance(profile.config(tunnel.port,compact = it == 1)))
            try {
                Thread.sleep(2300)
                assertTrue("选网失败",EasyTierJNI.boundSockets() > 0)
                assertFalse(tunnel.connected())
                assertFalse(tunnel.quicActive())
                Socket("127.0.0.1",tunnel.port).close()
            } finally {
                EasyTierJNI.deleteNetworkInstance("blitz-probe")
                EasyTierJNI.selectNetwork(0)
            }
            Thread.sleep(500)
            ServerSocket(tunnel.port,1,InetAddress.getByName("127.0.0.1")).close()
        }
    }

    @Test fun localPair() = pair(true)
    @Test fun systemPair() = pair(false)

    @Test fun localV6Pair() = pair(false,true)

    private fun pair(selectCell: Boolean, v6: Boolean = false) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val net = requireNotNull(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork)
        val profile = Profile.parse("""
            ipv4 = "10.10.20.7/24"
            network_name = "blitz-test-pair"
            network_secret = "local-only-test-secret"
            uri = "udp://127.0.0.1:11010"
        """)
        var path = ""
        val tunnel = Tunnel(profile) { path = it }
        val endpoint = if (v6) "[::1]" else "127.0.0.1"
        val other = """
            instance_name = "local-nas"
            hostname = "local-nas"
            ipv4 = "10.10.20.1/24"
            dhcp = false
            listeners = ["udp://$endpoint:11010"]
            [network_identity]
            network_name = "blitz-test-pair"
            network_secret = "local-only-test-secret"
            [[proxy_network]]
            cidr = "127.0.0.1/32"
            mapped_cidr = "10.10.21.1/32"
            [flags]
            private_mode = true
            enable_ipv6 = $v6
            no_tun = true
            bind_device = false
            use_smoltcp = true
            disable_upnp = true
            disable_relay_data = true
        """.trimIndent()
        EasyTierJNI.selectNetwork(if (selectCell) net.networkHandle else 0L)
        try {
            assertEquals(0, EasyTierJNI.runNetworkInstance(other))
            assertEquals(0, EasyTierJNI.runNetworkInstance(profile.config(tunnel.port,compact=true).replace("udp://127.0.0.1:11010","udp://$endpoint:11010")))
            for (n in 1..30) {
                if (tunnel.connected()) break
                Thread.sleep(500)
            }
            assertTrue("未确认直连",tunnel.connected())
            assertTrue(path, path.contains(if (v6) "首次 IPv6" else "首次 IPv4"))
            assertTrue(hasPeer(requireNotNull(EasyTierJNI.collectNetworkInfos(4))))
            if (!selectCell) assertEquals(0,EasyTierJNI.boundSockets())
            ServerSocket(5245,1,InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout=12000
                Socket("127.0.0.1",tunnel.port).use { client ->
                    client.soTimeout=5000
                    client.getOutputStream().write(88)
                    server.accept().use { dst ->
                        dst.soTimeout=5000
                        assertEquals(88,dst.getInputStream().read())
                        dst.getOutputStream().write(93)
                        assertEquals(93,client.getInputStream().read())
                        assertTrue("无法确认 QUIC",tunnel.quicActive())
                    }
                }
            }
        } finally {
            runCatching { EasyTierJNI.deleteNetworkInstance("blitz-probe") }
            runCatching { EasyTierJNI.deleteNetworkInstance("local-nas") }
            EasyTierJNI.selectNetwork(0)
        }
    }

    @Test fun packagedVideoFrames() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = java.io.File.createTempFile("test-motion",".mp4",ctx.cacheDir)
        val reader = android.media.MediaMetadataRetriever()
        try {
            ctx.resources.openRawResource(com.blitz.downloader.R.raw.probe_motion).use { src ->
                file.outputStream().use { src.copyTo(it) }
            }
            reader.setDataSource(file.path)
            for ((time,x) in listOf(250000L to 60,1500000L to 260)) {
                val frame = requireNotNull(reader.getFrameAtTime(time,android.media.MediaMetadataRetriever.OPTION_CLOSEST))
                val color = frame.getPixel(x,120)
                assertTrue(android.graphics.Color.red(color)>180 && android.graphics.Color.green(color)<80)
                frame.recycle()
            }
        } finally { reader.release(); file.delete() }
    }
}
