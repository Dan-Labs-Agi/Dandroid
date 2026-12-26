package com.dash.control

import android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED as PAUSED
import android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED as RESUMED
import android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED as STOPPED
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

    private fun over(
        vararg events: Pair<Int, String>, now: Long = 10_000, inUse: Boolean = true,
        started: Long = 0, at: Long = 0,
    ): Boolean {
        val screens = PayWatch.Screens("example.bank", payment, started)
        events.forEachIndexed { time, (type, app) -> screens.see(type, app, "Main", at + time) }
        return screens.over(now, inUse, "example.home")
    }

    @Test fun neverComesBackOverAPaymentScreenThatIsNotStopped() {
        val opened = RESUMED to "example.bank"
        val paused = PAUSED to "example.bank"
        val stopped = STOPPED to "example.bank"
        val home = RESUMED to "example.home"
        val shop = RESUMED to "example.shop"
        assertTrue(over(opened, paused, home, stopped))
        // Split screen: the other app is the last resumed, and the payment is still there.
        assertFalse(over(opened, shop))
        assertFalse(over(opened, paused, shop))
        // The same screen opened again over itself: the stop belongs to the one underneath.
        assertFalse(over(opened, paused, opened, stopped, shop))
        // Nothing known about the payment app's screens.
        assertFalse(over(shop))
        assertFalse(over(opened, paused, home, stopped, now = 500))
        // Locked or dark, only the home screen says the payment was left.
        assertTrue(over(opened, paused, home, stopped, inUse = false))
        assertFalse(over(opened, paused, shop, stopped, inUse = false))
    }

    @Test fun oneCopyOfAScreenDoesNotCloseAnother() {
        val opened = RESUMED to "example.bank"
        val paused = PAUSED to "example.bank"
        val stopped = STOPPED to "example.bank"
        val home = RESUMED to "example.home"
        // Two instances side by side: one going away leaves the other.
        assertFalse(over(opened, opened, paused, stopped, home))
        assertTrue(over(opened, opened, paused, stopped, paused, stopped, home))
    }

    @Test fun anEarlierPaymentDoesNotEndThisWatch() {
        val left = arrayOf(RESUMED to "example.bank", PAUSED to "example.bank",
            RESUMED to "example.home", STOPPED to "example.bank")
        assertFalse(over(*left, started = 60_000, now = 70_000))
        assertTrue(over(*left, started = 60_000, at = 58_000, now = 70_000))
    }

    @Test fun switchingBackOnKeepsOtherServices() {
        assertEquals("dash/Controls", PayWatch.withService(null, "dash/Controls"))
        assertEquals("a/Reader:b/Switch:dash/Controls", PayWatch.withService("a/Reader:b/Switch", "dash/Controls"))
        assertEquals("dash/Controls:a/Reader", PayWatch.withService("dash/Controls:a/Reader", "dash/Controls"))
    }

    @Test fun everyOwnersOwnUpiAppsAreFoundWithoutTheList() {
        // What answers a UPI link on this phone is enough: these two, and one no list has ever heard of.
        val answering = listOf("money.super.payments", "com.google.android.apps.nbu.paisa.user", "example.newbank")
        assertEquals(answering.toSet(), PayApps.detected(answering, "com.dash", "example.home"))
    }

    @Test fun chatShopHomeAndDashAreNotPaymentApps() {
        val answering = listOf("example.bank", "com.whatsapp", "com.truecaller", "example.home", "com.dash")
        assertEquals(setOf("example.bank"), PayApps.detected(answering, "com.dash", "example.home"))
    }
}
