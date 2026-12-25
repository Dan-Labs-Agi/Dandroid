package com.dash.agent.vault

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import com.dash.R

/**
 * plan2 P9: add and remove vault entries. Typed only (never voice), behind a biometric or
 * screen-lock check, and FLAG_SECURE so the screen is never captured, including by Dash's own
 * screen reader for the local model.
 */
class VaultActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        title = getString(R.string.vault_title)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val label = EditText(this).apply { hint = getString(R.string.vault_label_hint); setSingleLine() }
        val kinds = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        Vault.Kind.entries.forEachIndexed { i, kind ->
            // Checked before it is added, so the group starts on the first kind.
            kinds.addView(RadioButton(this).apply { id = i + 1; isChecked = i == 0; text = kind.name.lowercase().replaceFirstChar(Char::uppercase) })
        }
        val secret = EditText(this).apply {
            hint = getString(R.string.vault_value_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val apps = EditText(this).apply { hint = getString(R.string.vault_apps_hint); setSingleLine() }
        val save = Button(this).apply { text = getString(R.string.vault_save) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        save.setOnClickListener {
            val chars = CharArray(secret.length()).also { android.text.TextUtils.getChars(secret.text, 0, it.size, it, 0) }
            val kind = Vault.Kind.entries[kinds.checkedRadioButtonId - 1]
            val packages = apps.text.split(',', ' ').map(String::trim).filter(String::isNotEmpty)
            withUnlock {
                try {
                    Vault.save(this, label.text.toString(), kind, packages, chars)
                    label.text.clear(); secret.text.clear(); apps.text.clear()
                    refresh()
                    toast(getString(R.string.vault_saved))
                } catch (e: Vault.Locked) {
                    toast(getString(R.string.vault_locked))
                } catch (e: IllegalArgumentException) {
                    toast(e.message.orEmpty())
                } catch (e: Exception) {
                    // Most often: no secure screen lock, which the Keystore key requires.
                    toast(getString(R.string.vault_needs_lock))
                } finally { chars.fill('\u0000') }
            }
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@VaultActivity).apply { setText(R.string.vault_explain) })
            listOf(label, kinds, secret, apps, save).forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
            addView(TextView(this@VaultActivity).apply { setText(R.string.vault_entries); setPadding(0, pad, 0, 0) })
            addView(list)
        }
        setContentView(ScrollView(this).apply { addView(form) })
        refresh()
    }

    private fun refresh() {
        list.removeAllViews()
        val entries = Vault.entries(this)
        if (entries.isEmpty()) list.addView(TextView(this).apply { setText(R.string.vault_empty) })
        for (entry in entries) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = "${entry.label} · ${entry.kind.name.lowercase()}\n${Placeholders.of(entry.id)} → ${entry.apps.joinToString()}"
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = getString(R.string.vault_delete)
                setOnClickListener {
                    AlertDialog.Builder(this@VaultActivity).setMessage(getString(R.string.vault_delete_confirm, entry.label))
                        .setPositiveButton(R.string.vault_delete) { _, _ -> Vault.delete(this@VaultActivity, entry.id); refresh() }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }
            })
            list.addView(row)
        }
    }

    private fun withUnlock(action: () -> Unit) {
        if (Vault.isUnlocked(this)) return action()
        VaultUnlock.prompt(this, getString(R.string.vault_unlock_title)) { ok -> if (ok) action() else toast(getString(R.string.vault_locked)) }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
