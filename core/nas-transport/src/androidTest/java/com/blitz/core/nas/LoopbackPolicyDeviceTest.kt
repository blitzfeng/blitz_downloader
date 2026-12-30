package com.blitz.core.nas

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class LoopbackPolicyDeviceTest {
    @Test fun watchAndStandardLibraryRemainSeparate() {
        if (!BuildConfig.AUTO_LOOPBACK || !BuildConfig.EASYTIER_PACKAGED || "arm64-v8a" !in Build.SUPPORTED_ABIS) {
            assertNull(LoopbackPolicy.status())
            return
        }
        val result = LoopbackPolicy.status()
        assertTrue("回环自检结果 $result", result in listOf(0, 1, 13))
        repeat(5) { assertEquals(result, LoopbackPolicy.status()) }
        InstrumentationRegistry.getArguments().getString("expectedLoopback")?.let {
            assertEquals(it.toInt(), result)
        }
    }
}
