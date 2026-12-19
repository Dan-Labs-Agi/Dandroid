package com.dandroid.glasses

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesDiscoveryTest {
    @Test fun emptyCacheDoesNotCountAsEvidenceOfAnUnsupportedProfile() {
        val discovery = GlassesDiscovery()
        assertTrue(discovery.retryMissingService("A", empty = true))
        assertFalse(discovery.retryMissingService("A", empty = false))

        discovery.ready("A")
        repeat(3) { assertTrue(discovery.retryMissingService("A", empty = true)) }
        assertTrue(discovery.retryMissingService("A", empty = false))
        assertFalse(discovery.retryMissingService("A", empty = false))
    }

    @Test fun onlyThePreviouslyReadyAddressGetsOneRetryForAPartialList() {
        val discovery = GlassesDiscovery()
        discovery.ready("A")
        assertFalse(discovery.retryMissingService("B", empty = false))
        assertTrue(discovery.retryMissingService("A", empty = false))
        assertFalse(discovery.retryMissingService("A", empty = false))
        discovery.ready("A")
        assertTrue(discovery.retryMissingService("A", empty = false))
    }
}
