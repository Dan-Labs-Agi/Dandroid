package com.dash

import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.dash.control.CustomApi
import com.dash.control.CustomEndpoint
import com.dash.control.CustomTask
import com.dash.control.LiveError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object CustomEndpointSettings {
    private const val PREFS = "cloud_brain"
    private const val RECORD = "custom_endpoint"
    private const val SEEDED = "seeded_from_build"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "dash_custom_endpoint"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    private class Saved(val api: CustomApi, val baseUrl: String, val model: String, val sealedKey: String?)
    private class StorageError : Exception()

    private enum class Preset(val title: Int, val help: Int, val url: String = "", val model: String = "") {
        USB(R.string.custom_endpoint_usb, R.string.custom_endpoint_usb_help,
            "http://127.0.0.1:4191/v1", "zro/deepseek-v4.1-flash"),
        DEEPSEEK(R.string.custom_endpoint_deepseek, R.string.custom_endpoint_deepseek_help,
            "https://api.deepseek.com", "deepseek-flash"),
        OPENROUTER(R.string.custom_endpoint_openrouter, R.string.custom_endpoint_openrouter_help,
            "https://openrouter.ai/api/v1", "deepseek/deepseek-v4.1-flash-1214"),
        CUSTOM(R.string.custom_endpoint_manual, R.string.custom_endpoint_manual_help);

        fun matchesDestination(endpoint: CustomEndpoint) =
            endpoint.api == CustomApi.OPENAI && endpoint.baseUrl.trimEnd('/') == url
    }

    fun isConfigured(context: Context): Boolean = readSaved(context) != null

    fun load(context: Context): CustomEndpoint? {
        val saved = readSaved(context) ?: return null
        return try {
            CustomEndpoint(saved.api, saved.baseUrl, saved.model, readKey(saved))
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: StorageError) {
            null
        }
    }

    /**
     * Sets up the fast DeepSeek route once, with the key a debug build carries from .env. Returns true
     * only when it did, so a later choice or a cleared profile is never overridden.
     */
    fun seedFromBuild(context: Context): Boolean {
        val key = BuildConfig.FIREWORKS_API_KEY
        if (key.isEmpty() || prefs(context).getBoolean(SEEDED, false)) return false
        prefs(context).edit().putBoolean(SEEDED, true).apply()
        if (readSaved(context) != null) return false
        return try {
            save(context, CustomEndpoint(CustomApi.OPENAI, "https://api.fireworks.ai/inference/v1",
                "accounts/fireworks/routers/deepseek-v4p1-flash-1214-ultrafast", key), key)
            true
        } catch (_: StorageError) { false }
    }

    fun clear(context: Context) {
        if (!editWithoutLegacy(context).remove(RECORD).commit()) throw StorageError()
    }

    fun dialog(context: Context, onClosed: () -> Unit = {}, onSaved: () -> Unit): AlertDialog {
        val saved = readSaved(context)
        val initial = initialEndpoint(context, saved)
        val hasKey = saved?.sealedKey != null
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()

        fun field(hintRes: Int, variation: Int, initialText: String = "") = EditText(context).apply {
            id = View.generateViewId()
            setHint(hintRes)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            filterTouchesWhenObscured = true
            setText(initialText)
        }

        fun RadioGroup.option(label: CharSequence) = RadioButton(context).apply {
            id = View.generateViewId()
            text = label
            minimumHeight = dp(48)
            filterTouchesWhenObscured = true
            this@option.addView(this)
        }

        val routes = RadioGroup(context).apply { id = View.generateViewId() }
        val routeOptions = Preset.entries.filter { it != Preset.USB || BuildConfig.DEBUG }
            .associateWith { routes.option(context.getText(it.title)) }
        var preset = if (initial == null) routeOptions.keys.first() else routeOptions.keys.firstOrNull {
            it.matchesDestination(initial) && initial.model == it.model
        } ?: Preset.CUSTOM
        routes.check(routeOptions.getValue(preset).id)
        val guidance = TextView(context)

        val protocol = RadioGroup(context).apply { id = View.generateViewId() }
        val options = CustomApi.entries.associateWith { protocol.option(it.label) }
        protocol.check(options.getValue(initial?.api ?: CustomApi.OPENAI).id)
        val base = field(R.string.custom_endpoint_url_hint, InputType.TYPE_TEXT_VARIATION_URI, initial?.baseUrl ?: preset.url)
        val model = field(R.string.custom_endpoint_model_hint, InputType.TYPE_TEXT_VARIATION_NORMAL, initial?.model ?: preset.model)
        val key = field(R.string.custom_endpoint_key_hint, InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val removeKey = CheckBox(context).apply {
            setText(R.string.custom_endpoint_remove_key)
            minimumHeight = dp(48)
            visibility = if (hasKey) View.VISIBLE else View.GONE
            filterTouchesWhenObscured = true
        }
        val clearButton = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            setText(R.string.custom_endpoint_clear)
            isAllCaps = false
            minimumHeight = dp(48)
            filterTouchesWhenObscured = true
        }
        val status = TextView(context).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun LinearLayout.label(res: Int, field: View? = null) {
            addView(TextView(context).apply {
                setText(res)
                setPadding(0, dp(8), 0, 0)
                if (field != null) labelFor = field.id
            }, MATCH_PARENT, WRAP_CONTENT)
        }

        val manual = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            label(R.string.custom_endpoint_protocol, protocol)
            addView(protocol, MATCH_PARENT, WRAP_CONTENT)
            label(R.string.custom_endpoint_url, base)
            addView(base, MATCH_PARENT, WRAP_CONTENT)
            label(R.string.custom_endpoint_url_help)
            label(R.string.custom_endpoint_model, model)
            addView(model, MATCH_PARENT, WRAP_CONTENT)
        }
        val savedKeyControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            label(R.string.custom_endpoint_keep_key)
            addView(removeKey, MATCH_PARENT, WRAP_CONTENT)
        }
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            isFocusableInTouchMode = true
            label(R.string.custom_endpoint_explain)
            label(R.string.custom_endpoint_route, routes)
            addView(routes, MATCH_PARENT, WRAP_CONTENT)
            addView(guidance, MATCH_PARENT, WRAP_CONTENT)
            addView(manual, MATCH_PARENT, WRAP_CONTENT)
            label(R.string.custom_endpoint_key, key)
            addView(key, MATCH_PARENT, WRAP_CONTENT)
            addView(savedKeyControls, MATCH_PARENT, WRAP_CONTENT)
            addView(status, MATCH_PARENT, WRAP_CONTENT)
            addView(clearButton, MATCH_PARENT, WRAP_CONTENT)
        }
        val prompt = AlertDialog.Builder(context)
            .setTitle(R.string.custom_endpoint_title)
            .setView(ScrollView(context).apply { addView(form, MATCH_PARENT, WRAP_CONTENT) })
            .setPositiveButton(R.string.vault_save, null)
            .setNeutralButton(R.string.custom_endpoint_test, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                scope.cancel()
                key.text.clear()
                onClosed()
            }
            .create()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.show()
        form.requestFocus()
        val saveButton = prompt.getButton(AlertDialog.BUTTON_POSITIVE).apply { filterTouchesWhenObscured = true }
        val test = prompt.getButton(AlertDialog.BUTTON_NEUTRAL).apply { filterTouchesWhenObscured = true }
        val cancel = prompt.getButton(AlertDialog.BUTTON_NEGATIVE)
        removeKey.setOnCheckedChangeListener { _, remove ->
            if (remove) key.text.clear()
            key.isEnabled = !remove
        }

        fun showStatus(message: CharSequence?) {
            status.text = message
            if (!message.isNullOrEmpty()) status.post {
                status.requestRectangleOnScreen(Rect(0, 0, status.width, status.height))
            }
        }

        fun selectedApi() = options.entries.first { it.value.isChecked }.key

        fun updatePreset() {
            guidance.text = if (preset == Preset.CUSTOM) context.getText(preset.help) else
                context.getString(preset.help, preset.model)
            manual.visibility = if (preset == Preset.CUSTOM) View.VISIBLE else View.GONE
            val canKeepKey = hasKey && (preset == Preset.CUSTOM ||
                initial != null && preset.matchesDestination(initial))
            savedKeyControls.visibility = if (canKeepKey) View.VISIBLE else View.GONE
        }

        updatePreset()
        routes.setOnCheckedChangeListener { _, id ->
            val next = routeOptions.entries.first { it.value.id == id }.key
            if (next != Preset.CUSTOM) {
                val previous = try {
                    CustomEndpoint(selectedApi(), base.text.toString(), next.model, "")
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (previous == null || !next.matchesDestination(previous)) {
                    key.text.clear()
                    removeKey.isChecked = false
                }
                protocol.check(options.getValue(CustomApi.OPENAI).id)
                base.setText(next.url)
                model.setText(next.model)
            }
            preset = next
            updatePreset()
            showStatus(null)
        }

        fun setBusy(busy: Boolean, testing: Boolean) {
            for (option in routeOptions.values) option.isEnabled = !busy
            for (option in options.values) option.isEnabled = !busy
            base.isEnabled = !busy
            model.isEnabled = !busy
            key.isEnabled = !busy && !removeKey.isChecked
            removeKey.isEnabled = !busy
            test.isEnabled = !busy
            saveButton.isEnabled = !busy
            clearButton.isEnabled = !busy
            cancel.isEnabled = !busy || testing
            prompt.setCancelable(!busy || testing)
        }

        fun runAction(testing: Boolean, action: suspend () -> Unit) {
            setBusy(true, testing)
            showStatus(if (testing) context.getString(R.string.custom_endpoint_testing) else null)
            scope.launch {
                try {
                    action()
                    if (!testing) {
                        prompt.dismiss()
                        onSaved()
                    }
                } catch (e: IllegalArgumentException) {
                    showStatus(e.message ?: context.getString(R.string.custom_endpoint_invalid))
                } catch (e: LiveError) {
                    showStatus(e.message ?: context.getString(R.string.custom_endpoint_test_failed))
                } catch (_: StorageError) {
                    showStatus(context.getString(R.string.custom_endpoint_storage_error))
                } finally {
                    if (prompt.isShowing) setBusy(false, testing)
                }
            }
        }

        fun submit(testing: Boolean) {
            val api = selectedApi()
            val url = base.text.toString()
            val modelName = model.text.toString()
            val enteredKey = if (removeKey.isChecked) "" else key.text.toString().trim()
            val mayReuse = enteredKey.isEmpty() && !removeKey.isChecked
            runAction(testing) {
                val endpoint = withContext(Dispatchers.IO) {
                    val candidate = CustomEndpoint(api, url, modelName, enteredKey)
                    val keep = mayReuse && saved?.sealedKey != null && saved.api == candidate.api &&
                        saved.baseUrl == candidate.baseUrl
                    val secret = if (keep) readKey(checkNotNull(saved)) else enteredKey
                    val host = URI(candidate.baseUrl).host
                    require(!secret.isEmpty() || host != "api.deepseek.com" && host != "openrouter.ai") {
                        context.getString(R.string.custom_endpoint_provider_key_required)
                    }
                    val configured = if (keep) CustomEndpoint(api, candidate.baseUrl, candidate.model, secret) else candidate
                    if (!testing) save(context, configured, secret)
                    configured
                }
                if (testing) {
                    CustomTask.probe(endpoint)
                    val route = if (preset == Preset.CUSTOM) URI(endpoint.baseUrl).host ?: endpoint.api.label
                        else context.getString(preset.title)
                    showStatus(context.getString(R.string.custom_endpoint_test_success, route, endpoint.model))
                }
            }
        }
        test.setOnClickListener { submit(testing = true) }
        saveButton.setOnClickListener { submit(testing = false) }
        clearButton.setOnClickListener {
            runAction(testing = false) { withContext(Dispatchers.IO) { clear(context) } }
        }
        return prompt
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // New settings never read the plaintext key, and the old and new entries update in one commit.
    private fun editWithoutLegacy(context: Context) = prefs(context).edit()
        .remove("baseUrl").remove("model").remove("apiKey")

    private fun readSaved(context: Context): Saved? {
        val raw = prefs(context).getString(RECORD, null) ?: return null
        return try {
            val record = JSONObject(raw)
            Saved(CustomApi.valueOf(record.getString("api")), record.getString("baseUrl"),
                record.getString("model"), record.optString("key").ifEmpty { null })
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun initialEndpoint(context: Context, saved: Saved?): CustomEndpoint? = try {
        if (saved != null) {
            CustomEndpoint(saved.api, saved.baseUrl, saved.model, "")
        } else {
            val legacy = prefs(context)
            CustomEndpoint(CustomApi.OPENAI, legacy.getString("baseUrl", "").orEmpty(),
                legacy.getString("model", "auto").orEmpty().ifBlank { "auto" }, "")
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    /** For the debug build's test receiver only: run the same harness against another model. */
    internal fun replace(context: Context, baseUrl: String, model: String, key: String) =
        save(context, CustomEndpoint(CustomApi.OPENAI, baseUrl, model, key), key)

    private fun save(context: Context, endpoint: CustomEndpoint, key: String) {
        val record = JSONObject().put("api", endpoint.api.name).put("baseUrl", endpoint.baseUrl)
            .put("model", endpoint.model)
        if (key.isNotEmpty()) record.put("key", sealKey(endpoint.api, endpoint.baseUrl, key))
        if (!editWithoutLegacy(context).putString(RECORD, record.toString()).commit()) throw StorageError()
    }

    private fun readKey(saved: Saved): String {
        val encoded = saved.sealedKey ?: return ""
        return keystoreOperation {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            require(blob.size > IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(create = false), GCMParameterSpec(128, blob, 0, IV_BYTES))
            cipher.updateAAD(destination(saved.api, saved.baseUrl))
            val plain = cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
            try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
        }
    }

    private fun sealKey(api: CustomApi, baseUrl: String, key: String): String = keystoreOperation {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey(create = true))
        cipher.updateAAD(destination(api, baseUrl))
        val plain = key.toByteArray(Charsets.UTF_8)
        try { Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP) } finally { plain.fill(0) }
    }

    private fun destination(api: CustomApi, baseUrl: String) = "${api.name}\u0000$baseUrl".toByteArray(Charsets.UTF_8)

    private inline fun <T> keystoreOperation(block: () -> T): T {
        try {
            return block()
        } catch (_: GeneralSecurityException) {
            throw StorageError()
        } catch (_: IOException) {
            throw StorageError()
        } catch (_: ProviderException) {
            throw StorageError()
        } catch (_: IllegalArgumentException) {
            throw StorageError()
        }
    }

    @Synchronized
    private fun keystoreKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) throw StorageError()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }
}
