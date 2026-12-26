package com.dash.agent.safety

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** Each owner has their own UPI apps: whatever answers a UPI payment link counts as one. */
object PayApps {
    /** They answer UPI links too, but are mostly used for other things, which switching off would break. */
    private val everyday = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "com.truecaller",
        "in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping",
    )

    fun refresh(context: Context) {
        val packages = context.packageManager
        val answering = packages.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("upi://pay")),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            // Only a screen another app can open answers a payment link.
            .filter { it.activityInfo.exported }.map { it.activityInfo.packageName }
        val home = packages.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))?.activityInfo?.packageName
        SafetyLists.paymentPackages = SafetyLists.knownPaymentPackages + detected(answering, context.packageName, home)
    }

    internal fun detected(answering: List<String>, self: String, home: String?): Set<String> =
        answering.filterTo(mutableSetOf()) { it !in everyday && it != self && it != home }
}
