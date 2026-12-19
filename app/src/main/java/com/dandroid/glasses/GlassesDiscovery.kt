package com.dandroid.glasses

/** A successful Android discovery can still return an empty or partially rebuilt service cache. */
internal class GlassesDiscovery {
    private var verifiedAddress: String? = null

    fun ready(address: String) { verifiedAddress = address }

    /** Called only when neither supported service UUID was found. Never authorizes a subscription. */
    fun retryMissingService(address: String, empty: Boolean): Boolean {
        if (empty) return true
        // Give a previously working link one fresh GATT before rejecting a nonempty list.
        if (address != verifiedAddress) return false
        verifiedAddress = null
        return true
    }
}
