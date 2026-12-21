package com.blitz.downloader.cloud

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CloudVideoTest {
    @Test fun restoredKeysRemainStableAndIndependent() {
        val original = "local-file-" + "0".repeat(64)
        assertEquals(original, videoKey(original,1,2))
        assertEquals("123",videoKey("123",3,4))
        assertEquals(videoKey("",1,3),videoKey(" ",1,3))
        assertNotEquals(videoKey("",1,3),videoKey("",2,3))
        assertNotEquals(videoKey("",1,3),videoKey("",1,4))
        assertTrue(runCatching { videoKey("",0,0) }.isFailure)
    }

    @Test fun rangesAreBoundedAndNeverFollowRedirects() {
        var code = 206
        var range = "bytes 3-5/8"
        var data = "abc"
        var requests = 0
        val builder = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests++
            assertEquals("example.invalid",req.url.host)
            assertEquals("bytes=3-5",req.header("Range"))
            assertEquals("identity",req.header("Accept-Encoding"))
            assertFalse(req.url.toString().contains("password"))
            Response.Builder().code(code).message("test").request(req).protocol(Protocol.HTTP_1_1)
                .header("Location","https://other.invalid/").header("Content-Range",range)
                .body(data.toResponseBody()).build()
        }
        val client = WebDav(Account("https://example.invalid/dav/","user","password"),builder)
        fun read() = client.range("v1/library/media/content.mp4",3,3,8)
        fun rejected() = assertTrue(runCatching { read() }.exceptionOrNull() is IOException)
        assertArrayEquals("abc".toByteArray(),read())
        code = 302
        rejected()
        code = 200
        rejected()
        code = 206
        range = "bytes 2-4/8"
        rejected()
        range = "bytes 3-5/8"
        data = "ab"
        rejected()
        data = "abcd"
        rejected()
        assertTrue(runCatching { client.range("x",7,2,8) }.isFailure)
        assertEquals(6,requests)
    }
}
