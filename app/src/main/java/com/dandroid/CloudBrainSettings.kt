package com.dandroid

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.dandroid.agent.CloudExecutor

/**
 * Settings for the cloud brain: base URL, model, key.
 *
 * The base URL field is empty on a fresh install and says what a base URL looks like in its hint.
 * Nothing is prefilled on purpose. The router this app is built against listens on a computer's
 * loopback, so a default would fail on the phone with no explanation; an empty field plus a plain
 * message beats a silent 10-second timeout.
 */
object CloudBrainSettings {

    /** Shown as the hint, not saved. Loopback only answers on the computer that runs the router. */
    const val BASE_HINT = "http://127.0.0.1:4191/v1"

    fun dialog(context: Context, onSaved: () -> Unit): AlertDialog {
        val density = context.resources.displayMetrics.density
        fun dp(n: Int) = (n * density).toInt()

        val base = EditText(context).apply {
            hint = context.getString(R.string.cloud_brain_base_hint, BASE_HINT)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(CloudExecutor.savedBaseUrl(context))
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        val model = EditText(context).apply {
            hint = context.getString(R.string.cloud_brain_model_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(CloudExecutor.savedModel(context))
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        val key = EditText(context).apply {
            hint = context.getString(R.string.cloud_brain_key_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(CloudExecutor.savedKey(context))
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(base, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(model, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(key, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val prompt = AlertDialog.Builder(context)
            .setTitle(R.string.cloud_brain_menu)
            .setMessage(R.string.cloud_brain_explain)
            .setView(box)
            .setPositiveButton(R.string.vault_save) { _, _ ->
                val url = base.text.toString().trim()
                CloudExecutor.save(context, url, model.text.toString(), key.text.toString())
                Toast.makeText(
                    context,
                    if (url.isEmpty()) R.string.cloud_brain_cleared else R.string.cloud_brain_saved,
                    Toast.LENGTH_LONG,
                ).show()
                onSaved()
            }
            .setNeutralButton(R.string.openai_key_clear) { _, _ ->
                CloudExecutor.save(context, "", "", "")
                Toast.makeText(context, R.string.cloud_brain_cleared, Toast.LENGTH_LONG).show()
                onSaved()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                base.text.clear()
                model.text.clear()
                key.text.clear()
            }
            .create()
        prompt.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        prompt.show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        prompt.getButton(AlertDialog.BUTTON_NEUTRAL).filterTouchesWhenObscured = true
        return prompt
    }
}
