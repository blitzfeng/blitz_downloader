package com.blitz.core.nas

import org.junit.Assert.*
import org.junit.Test

class LoopbackPolicyTest {
    @Test fun onlyDevicePermissionErrorsEnableCompatibility() {
        for (code in listOf(1, 13)) {
            assertTrue(LoopbackPolicy.restricted(code))
            assertTrue(LoopbackPolicy.summary(code).contains("车机兼容"))
        }
        for (code in listOf(null, 0, -1, -2, -3, 19, 98, 101, 110)) {
            assertFalse(LoopbackPolicy.restricted(code))
            assertTrue(LoopbackPolicy.summary(code).contains("标准组网"))
        }
    }
}
