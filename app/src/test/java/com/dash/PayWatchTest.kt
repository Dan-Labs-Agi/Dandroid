package com.dash.control

import com.dash.agent.safety.PayApps
import org.junit.Assert.*
import org.junit.Test

class PayWatchTest {
    private val payment = setOf("example.bank", "example.upi")

    @Test fun comesBackOnlyOnceThePaymentIsLeft() {
        assertFalse(PayWatch.left("example.bank", payment))
        assertFalse(PayWatch.left("example.upi", payment))
        assertFalse(PayWatch.left("com.android.systemui", payment))
        assertFalse(PayWatch.left("com.google.android.permissioncontroller", payment))
        assertTrue(PayWatch.left("example.launcher", payment))
        assertTrue(PayWatch.left("example.shop", payment))
    }

    @Test fun switchingBackOnKeepsOtherServices() {
        assertEquals("dash/Controls", PayWatch.withService(null, "dash/Controls"))
        assertEquals("a/Reader:b/Switch:dash/Controls", PayWatch.withService("a/Reader:b/Switch", "dash/Controls"))
        assertEquals("dash/Controls:a/Reader", PayWatch.withService("dash/Controls:a/Reader", "dash/Controls"))
    }

    @Test fun chatShopHomeAndDashAreNotPaymentApps() {
        val answering = listOf("example.bank", "com.whatsapp", "com.truecaller", "example.home", "com.dash")
        assertEquals(setOf("example.bank"), PayApps.detected(answering, "com.dash", "example.home"))
    }
}
