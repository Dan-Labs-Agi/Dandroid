package com.dandroid.agent

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.dandroid.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * plan2 P6: asks the user before a risky action. Launched from the agent's service; apps with a
 * bound accessibility service may start activities from the background. No answer within
 * [TIMEOUT_MS], or leaving the dialog, counts as "no".
 */
class ConfirmActivity : Activity() {
    companion object {
        const val TIMEOUT_MS = 60_000L
        private const val EXTRA_MESSAGE = "message"
        @Volatile private var pending: CompletableDeferred<Boolean>? = null

        suspend fun ask(context: Context, message: String): Boolean {
            val answer = CompletableDeferred<Boolean>()
            pending?.complete(false)
            pending = answer
            context.startActivity(Intent(context, ConfirmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_NO_HISTORY)
                .putExtra(EXTRA_MESSAGE, message))
            return (withTimeoutOrNull(TIMEOUT_MS) { answer.await() } ?: false).also { answer.complete(false) }
        }
    }

    private var answered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty()
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_title)
            .setMessage(message)
            .setPositiveButton(R.string.confirm_allow) { _, _ -> reply(true) }
            .setNegativeButton(R.string.confirm_stop) { _, _ -> reply(false) }
            .setOnCancelListener { reply(false) }
            .show()
    }

    private fun reply(yes: Boolean) {
        if (answered) return
        answered = true
        pending?.complete(yes)
        finish()
    }

    override fun onDestroy() {
        reply(false)
        super.onDestroy()
    }
}
