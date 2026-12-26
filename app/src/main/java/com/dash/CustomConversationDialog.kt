package com.dash

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.util.Patterns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dash.agent.voice.LocalVoice
import com.dash.control.CustomConversation
import com.dash.control.CustomEndpoint
import com.dash.control.CustomTask
import com.dash.control.LiveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object CustomConversationDialog {
    fun show(
        context: Context,
        requestMicrophone: (((Boolean) -> Unit) -> Unit),
        onControl: (String) -> Unit,
        onClosed: () -> Unit,
    ): AlertDialog {
        val engine = CustomConversation.active
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val input = editor(context, InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            minLines = 2
            maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(4_000))
        }
        val history = TextView(context).apply {
            setText(R.string.conversation_empty)
            setPadding(0, context.dp(16), 0, context.dp(8))
        }
        val status = statusView(context)
        val mic = secondaryButton(context, R.string.conversation_dictate).apply {
            visibility = if (LocalVoice.onDeviceAvailable(context)) View.VISIBLE else View.GONE
        }
        val phone = secondaryButton(context, R.string.conversation_phone)
        val draft = secondaryButton(context, R.string.conversation_draft)
        val clear = secondaryButton(context, R.string.conversation_clear)
        val form = form(context).apply {
            label(R.string.conversation_privacy)
            label(R.string.conversation_message, input)
            addView(input, MATCH_PARENT, WRAP_CONTENT)
            addView(status, MATCH_PARENT, WRAP_CONTENT)
            addView(phone, MATCH_PARENT, WRAP_CONTENT)
            addView(mic, MATCH_PARENT, WRAP_CONTENT)
            addView(draft, MATCH_PARENT, WRAP_CONTENT)
            addView(history, MATCH_PARENT, WRAP_CONTENT)
            addView(clear, MATCH_PARENT, WRAP_CONTENT)
        }
        val prompt = AlertDialog.Builder(context)
            .setTitle(R.string.conversation_title)
            .setView(form.scroll())
            .setPositiveButton(R.string.conversation_send, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        prompt.showSecurely(form)
        val send = prompt.getButton(AlertDialog.BUTTON_POSITIVE).apply { filterTouchesWhenObscured = true }
        var busy = false
        var waitingForPermission = false
        var listening: LocalVoice.Listening? = null
        var finishingDictation = false
        var review: AlertDialog? = null
        var controlInput: String? = null

        fun idle() = prompt.isShowing && !busy && !waitingForPermission && listening == null &&
            review?.isShowing != true

        fun updateControls() {
            val available = idle()
            send.isEnabled = available
            phone.isEnabled = available
            draft.isEnabled = available
            clear.isEnabled = available
            input.isEnabled = !busy && review?.isShowing != true
            val dictating = listening != null
            mic.isEnabled = available || dictating && !finishingDictation
            mic.setText(if (dictating) R.string.conversation_stop_dictating else R.string.conversation_dictate)
        }

        fun showStatus(message: CharSequence?) {
            status.text = message
            if (!message.isNullOrEmpty()) status.post {
                if (prompt.isShowing && status.text.isNotEmpty()) {
                    status.requestRectangleOnScreen(Rect(0, 0, status.width, status.height))
                }
            }
        }

        fun renderHistory(endpoint: CustomEndpoint?) {
            val turns = endpoint?.let(engine::transcript).orEmpty()
            history.text = if (turns.isEmpty()) context.getText(R.string.conversation_empty) else
                turns.subList((turns.size - 4).coerceAtLeast(0), turns.size).joinToString("\n\n") { turn ->
                    context.getString(R.string.conversation_turn, turn.user, turn.reply)
                }
        }

        fun stopWork() {
            scope.cancel()
            val activeMic = listening
            listening = null
            activeMic?.cancel()
        }

        fun close() {
            stopWork()
            prompt.dismiss()
        }

        fun withEndpoint(progress: Int, action: suspend (CustomEndpoint) -> Unit) {
            if (!idle()) return
            busy = true
            updateControls()
            showStatus(context.getText(progress))
            scope.launch {
                try {
                    val endpoint = withContext(Dispatchers.IO) { CustomEndpointSettings.load(context.applicationContext) }
                    if (!prompt.isShowing) return@launch
                    if (endpoint == null) showStatus(context.getText(R.string.conversation_configure))
                    else action(endpoint)
                } catch (e: LiveError) {
                    if (prompt.isShowing) showStatus(e.message ?: context.getText(R.string.conversation_failed))
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (prompt.isShowing) showStatus(context.getText(R.string.conversation_interrupted))
                } finally {
                    busy = false
                    if (prompt.isShowing) updateControls()
                }
            }
        }

        fun submittedText(): String? {
            if (!idle()) return null
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                input.error = context.getText(R.string.conversation_message_required)
                input.requestFocus()
                return null
            }
            return text
        }

        fun startDictation() {
            if (!idle()) return
            val started = LocalVoice.listenOnDevice(context) { text, _ ->
                if (!prompt.isShowing || listening == null) return@listenOnDevice
                listening = null
                finishingDictation = false
                updateControls()
                if (text == null) {
                    showStatus(context.getText(R.string.conversation_dictation_failed))
                } else {
                    if (input.text.isNotEmpty()) input.append("\n")
                    input.append(text)
                    input.setSelection(input.length())
                    showStatus(context.getText(R.string.conversation_dictation_ready))
                }
            }
            listening = started
            updateControls()
            showStatus(context.getText(if (started == null) R.string.conversation_dictation_failed else R.string.conversation_listening))
        }

        fun withMicrophone(start: () -> Unit) {
            if (!idle()) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                start()
                return
            }
            waitingForPermission = true
            updateControls()
            requestMicrophone { granted ->
                if (prompt.isShowing && waitingForPermission) {
                    waitingForPermission = false
                    updateControls()
                    if (granted) start()
                    else showStatus(context.getText(R.string.conversation_microphone_denied))
                }
            }
        }

        // Dash must not keep listening after the user leaves it.
        form.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            val activeMic = listening
            if (!focused && activeMic != null) {
                activeMic.cancel()
                listening = null
                finishingDictation = false
                updateControls()
                showStatus(context.getText(R.string.conversation_dictation_failed))
            }
        }
        prompt.setOnCancelListener { stopWork() }
        prompt.setOnDismissListener {
            stopWork()
            review?.dismiss()
            input.text.clear()
            history.text = null
            val task = controlInput
            controlInput = null
            onClosed()
            task?.let(onControl)
        }
        prompt.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { close() }
        mic.setOnClickListener {
            val activeMic = listening
            if (activeMic != null && !finishingDictation) {
                finishingDictation = true
                updateControls()
                showStatus(context.getText(R.string.conversation_finishing_dictation))
                activeMic.stop()
            } else {
                withMicrophone(::startDictation)
            }
        }
        send.setOnClickListener {
            val text = submittedText() ?: return@setOnClickListener
            withEndpoint(R.string.conversation_sending) { endpoint ->
                engine.ask(endpoint, text)
                if (prompt.isShowing) {
                    input.text.clear()
                    renderHistory(endpoint)
                    showStatus(context.getText(R.string.conversation_reply_ready))
                    // The newest turn is last; bring it into view.
                    history.post {
                        history.requestRectangleOnScreen(
                            Rect(0, (history.height - context.dp(120)).coerceAtLeast(0), history.width, history.height))
                    }
                }
            }
        }
        phone.setOnClickListener {
            val text = submittedText() ?: return@setOnClickListener
            if (text.length > 1_000 || !CustomTask.allowed(text)) {
                input.error = context.getText(R.string.conversation_phone_invalid)
                input.requestFocus()
                return@setOnClickListener
            }
            withEndpoint(R.string.conversation_loading) {
                controlInput = text
                close()
            }
        }
        draft.setOnClickListener {
            val text = submittedText() ?: return@setOnClickListener
            withEndpoint(R.string.conversation_drafting) { endpoint ->
                val result = engine.draft(endpoint, text)
                if (prompt.isShowing) {
                    renderHistory(endpoint)
                    showStatus(null)
                    review = reviewDraft(context, result.recipient.orEmpty(), result.subject, result.body) {
                        review = null
                        if (prompt.isShowing) updateControls()
                    }
                }
            }
        }
        clear.setOnClickListener {
            if (!idle()) return@setOnClickListener
            val forgotten = engine.clear()
            renderHistory(null)
            showStatus(context.getText(if (forgotten) R.string.conversation_cleared else R.string.clear_learned_failed))
        }
        withEndpoint(R.string.conversation_loading) { endpoint ->
            renderHistory(endpoint)
            showStatus(null)
        }
        return prompt
    }

    private fun reviewDraft(
        context: Context,
        recipient: String,
        subject: String,
        body: String,
        onClosed: () -> Unit,
    ): AlertDialog {
        val to = editor(context, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS).apply { setText(recipient) }
        val subjectField = editor(context, InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { setText(subject) }
        val bodyField = editor(context, InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            minLines = 4
            maxLines = 12
            setText(body)
        }
        val status = statusView(context)
        val form = form(context).apply {
            label(R.string.conversation_review_help)
            label(R.string.conversation_recipient, to)
            addView(to, MATCH_PARENT, WRAP_CONTENT)
            label(R.string.conversation_subject, subjectField)
            addView(subjectField, MATCH_PARENT, WRAP_CONTENT)
            label(R.string.conversation_body, bodyField)
            addView(bodyField, MATCH_PARENT, WRAP_CONTENT)
            addView(status, MATCH_PARENT, WRAP_CONTENT)
        }
        val prompt = AlertDialog.Builder(context)
            .setTitle(R.string.conversation_review)
            .setView(form.scroll())
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.conversation_open_email, null)
            .setOnDismissListener {
                to.text.clear()
                subjectField.text.clear()
                bodyField.text.clear()
                onClosed()
            }
            .create()
        prompt.showSecurely(form)
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                val address = to.text.toString().trim()
                val editedSubject = subjectField.text.toString()
                val editedBody = bodyField.text.toString()
                if (!validAddress(address)) {
                    to.error = context.getText(R.string.conversation_recipient_invalid)
                    to.requestFocus()
                    return@setOnClickListener
                }
                if (editedSubject.length > 998 || editedSubject.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
                    subjectField.error = context.getText(R.string.conversation_subject_invalid)
                    subjectField.requestFocus()
                    return@setOnClickListener
                }
                if (editedBody.length > 16_000) {
                    bodyField.error = context.getText(R.string.conversation_body_invalid)
                    bodyField.requestFocus()
                    return@setOnClickListener
                }
                // Only the reviewed recipient is part of the URI. Text is not parsed as URI headers.
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(address, "@")}"))
                    .putExtra(Intent.EXTRA_SUBJECT, editedSubject)
                    .putExtra(Intent.EXTRA_TEXT, editedBody)
                try {
                    context.startActivity(intent)
                    prompt.dismiss()
                } catch (_: ActivityNotFoundException) {
                    status.setText(R.string.conversation_no_email_app)
                } catch (_: SecurityException) {
                    status.setText(R.string.conversation_no_email_app)
                }
            }
        }
        return prompt
    }

    private fun validAddress(address: String): Boolean {
        if (address.isEmpty()) return true
        if (address.length > 254 || '%' in address || !Patterns.EMAIL_ADDRESS.matcher(address).matches()) return false
        val local = address.substringBefore('@')
        return local.length <= 64 && !local.startsWith('.') && !local.endsWith('.') && ".." !in local
    }

    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun AlertDialog.showSecurely(form: LinearLayout) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        show()
        form.requestFocus()
    }

    private fun form(context: Context) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(24), context.dp(8), context.dp(24), context.dp(8))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        isFocusableInTouchMode = true
    }

    private fun LinearLayout.scroll() = ScrollView(context).apply { addView(this@scroll, MATCH_PARENT, WRAP_CONTENT) }

    private fun LinearLayout.label(resource: Int, field: View? = null) {
        addView(TextView(context).apply {
            setText(resource)
            if (field != null) {
                labelFor = field.id
                setPadding(0, context.dp(8), 0, 0)
            }
        }, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun editor(context: Context, variation: Int) = EditText(context).apply {
        id = View.generateViewId()
        isSingleLine = variation and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or variation
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        isSaveEnabled = false
        isSaveFromParentEnabled = false
        filterTouchesWhenObscured = true
    }

    private fun statusView(context: Context) = TextView(context).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun secondaryButton(context: Context, title: Int) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        setText(title)
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = context.dp(48)
        filterTouchesWhenObscured = true
    }
}
