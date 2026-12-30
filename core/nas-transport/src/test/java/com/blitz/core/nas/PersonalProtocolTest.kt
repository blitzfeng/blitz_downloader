package com.blitz.core.nas

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test

class PersonalProtocolTest {
    @Test fun directGatewayHasSeparateFixedPort() {
        val url = "https://home.invalid:5246/"
        assertThrows(IllegalArgumentException::class.java) { siteAddress(url) }
        assertEquals(5246, siteAddress(url, personal = true).port)
        assertThrows(IllegalArgumentException::class.java) { siteAddress("https://home.invalid:5247", true) }
        val profile = EasyTierProfile.device("test", "a".repeat(43)+"=", "udp://192.0.2.1:11010", "10.2.3", 5246)
        assertTrue("10.2.4.1:5246" in profile.config(9000, address = 15))
    }

    @Test fun personalCoordinationRequiresSameHostAndPin() {
        val host = "vps.test"
        val uri = "wss://$host/nas-coord/v1"
        val key = "A".repeat(43) + "="
        fun create(peer: String, pin: String?) =
            EasyTierProfile.device("test", "b".repeat(43)+"=", peer, "10.2.3", 5246, pin, host)
        val text = create(uri, key).config(9000, address = 15)
        assertTrue("peer_public_key = \"$key\"" in text)
        assertTrue("disable_relay_data = true" in text)
        assertFalse("network_secret" in text)
        for (peer in listOf(uri+"?x", uri.replace(host, "other.test"), uri.replace("wss:", "ws:"),
            uri.replace(host, "$host:8443"), "udp://192.0.2.1:11010")) {
            assertThrows(IllegalArgumentException::class.java) { create(peer, key) }
        }
        for (pin in listOf(null, "bad", key + "\n")) {
            assertThrows(IllegalArgumentException::class.java) { create(uri, pin) }
        }
    }

    @Test fun onlyConfirmedOriginAndPrefix() {
        assertEquals("https://vps.invalid:8443/files/nas-api/v1/login",
            personalSite("https://VPS.invalid:8443/files").control("login").toString())
        for (raw in listOf("http://host/", "https://foo@host/", "https://host/%2f", "https://host/../a",
            "https://host//", "https://host/?q=x", "https://host/#a", "https://host/test\\name")) {
            assertThrows(IllegalArgumentException::class.java) { personalSite(raw) }
        }
    }

    @Test fun signExactResourceAndNeverForwardManualCredentials() {
        val root = siteAddress("https://home.test:5245/")
        val original = Request.Builder().url(root.resolve("/d/a%20b?sign=abc")!!)
            .header("Authorization","manual").build()
        val req = gatewayRequest(original)
        assertNull(req.header("Authorization"))
        val signed = proofBytes(req,"123","nonce","",byteArrayOf()).decodeToString().lines()
        assertEquals(listOf("GET","/nas-access/v1/d/a%20b?sign=abc","123","nonce"), signed.take(4))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", signed[5])
        assertThrows(NasFailure::class.java) {
            gatewayRequest(original.newBuilder().url(root.resolve("/api/auth/login")!!).post("".toRequestBody()).build())
        }
    }

    @Test fun playlistLeaseAndProofAreRestrictedToKnownRoutesAndBoundedEdits() {
        val site = siteAddress("https://home.test:5246/", personal = true)
        val root = "/watch-api/v1/libraries/home-1/"
        fun req(path: String, body: RequestBody? = null) = Request.Builder().url(site.resolve(root + path)!!)
            .apply { if (body != null) post(body) }.build()
        fun personal(r: Request) = allowed(site, NasUse.OPENLIST, r, personalWatch = true)
        val json = "application/json".toMediaType()
        val bytes = """{"name":"家庭 列表"}""".toByteArray()
        val edit = req("operations", bytes.toRequestBody(json))
        for (r in listOf(req("access"), req("snapshot"), req("changes?generation=g&after=0&limit=4"), edit)) {
            assertTrue(personal(r))
            assertFalse(allowed(site, NasUse.OPENLIST, r))
            assertFalse(allowed(site, NasUse.WEBDAV, r, personalWatch = true))
        }
        val body = requireNotNull(playlistProofBody(edit))
        assertArrayEquals(bytes, body)
        val proof = proofBytes(gatewayRequest(edit), "123", "nonce", "auth", body).decodeToString().lines()
        assertEquals("/nas-access/v1" + root + "operations", proof[1])
        assertEquals(bytes.toByteString().sha256().hex(), proof[5])
        assertNull(playlistProofBody(req("snapshot")))
        assertNull(playlistProofBody(edit.newBuilder().url(site.resolve("/api/fs/list")!!).build()))
        for (r in listOf(req("operations"), req("operations?x=1", edit.body), req("snapshot", edit.body),
            req("access?x=1"), req("changes"), req("changes?generation=g&after=1&limit=4&other=yes"),
            req("../short:home-1/access"), req("operations", bytes.toRequestBody()),
            req("operations", ByteArray(MAX_PLAYLIST_BYTES.toInt() + 1).toRequestBody(json)))) {
            assertFalse(personal(r))
        }
        fun wrongBody(once: Boolean) = req("operations", object : RequestBody() {
            override fun contentType() = json
            override fun contentLength() = 2L
            override fun isOneShot() = once
            override fun writeTo(sink: BufferedSink) { check(!once); sink.write(bytes) }
        })
        assertFalse(personal(wrongBody(true)))
        assertThrows(NasFailure::class.java) { playlistProofBody(wrongBody(true)) }
        assertThrows(NasFailure::class.java) { playlistProofBody(wrongBody(false)) }
    }

    @Test fun credentialNeverEnablesManualExportOrAnotherRoute() {
        val profile = EasyTierProfile.device("test","a".repeat(43)+"=","udp://192.0.2.1:11010","10.2.3")
        val text = profile.config(9999, true, address = 14)
        assertTrue("local_private_key" in text && "network_secret" !in text)
        assertTrue("10.2.3.14/24" in text && "10.2.4.1:5245" in text)
        assertTrue("no_tun = true" in text && "disable_relay_data = true" in text)
        assertThrows(IllegalStateException::class.java) { profile.savedFields() }
        assertThrows(IllegalArgumentException::class.java) {
            EasyTierProfile.device("test","a".repeat(43)+"=","tcp://192.0.2.1:11010","10.2.3")
        }
    }
}
