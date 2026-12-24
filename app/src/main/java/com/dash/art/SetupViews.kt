package com.dash.art

import android.content.Context
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.widget.*
import com.dash.AccessGuide
import com.dash.R
import kotlin.math.roundToInt

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
private val ink = 0xffe6e6e6.toInt()
private val muted = 0xffa1a1a6.toInt()

// MainActivity already accounts for the system bars and display cutout.
private fun View.setPagePadding(top: Int = 0) {
    val side = context.dp(30)
    setPadding(side, top, side, context.dp(24))
}

private fun Context.label(words: CharSequence, size: Int = 15, color: Int = muted, weight: Int = 500) =
    TextView(this).apply {
        text = words
        textSize = size.toFloat()
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }

private fun Context.title(words: CharSequence) = label(words, 24, ink).apply {
    letterSpacing = -.008f
    isAccessibilityHeading = true
    minimumHeight = lineHeight
}

private fun Context.pill(words: String, primary: Boolean = true, tap: () -> Unit) =
    Button(this).apply {
        text = words
        isAllCaps = false
        textSize = 17f
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(60)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        filterTouchesWhenObscured = true
        stateListAnimator = null
        setTextColor(if (primary) Color.BLACK else ink)
        background = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(if (primary) Color.WHITE else 0xff262626.toInt())
        }
        setOnClickListener { tap() }
    }

private fun Context.still() = ImageView(this).apply {
    setImageResource(R.drawable.cursor)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** A static introduction: the mascot, a greeting, the iOS waitlist and Next. */
internal class WelcomeView(context: Context, waitlist: () -> Unit = {}, next: () -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPagePadding(top = context.dp(48))
        addView(Space(context), LayoutParams(MATCH_PARENT, 0, 1f))
        val size = context.dp(160)
        addView(context.still(), LayoutParams(size, size))
        addView(context.title(context.getString(R.string.greeting)),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(32) })
        addView(context.label(context.getString(R.string.welcome_detail), size = 17),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })
        addView(Space(context), LayoutParams(MATCH_PARENT, 0, 1f))
        addView(context.pill(context.getString(R.string.ios_waitlist), false, waitlist),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
        addView(context.pill(context.getString(R.string.next), tap = next), MATCH_PARENT, WRAP_CONTENT)
    }
}

internal enum class Scene { SIGN_IN, ACCESS, HOME }

private fun Context.illustration(scene: Scene) = FrameLayout(this).apply {
    if (scene == Scene.HOME) setBackgroundResource(R.drawable.widget_button)
    val size = dp(if (scene == Scene.HOME) 112 else 160)
    val gravity = if (scene == Scene.HOME) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
    addView(still(), FrameLayout.LayoutParams(size, size, gravity).apply {
        if (scene == Scene.HOME) topMargin = dp(24)
    })
}

/** The two account and access steps share a title, illustration and footer. */
internal class SetupView(
    context: Context, access: Boolean, back: () -> Unit, private val primary: () -> Unit, skip: () -> Unit,
    alternative: Pair<String, () -> Unit>? = null
) : LinearLayout(context) {
    private val heading = context.title("")
    private val detail = context.label("").apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val action = context.pill("", tap = primary)
    private val later = context.pill(if (access) "Skip for now" else context.getString(R.string.custom_task_model), false, skip)
    private val other = alternative?.let { (label, tap) -> context.pill(label, false, tap) }
    private val center: FrameLayout

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(4))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
        addView(heading, MATCH_PARENT, WRAP_CONTENT)
        val kind = if (access) Scene.ACCESS else Scene.SIGN_IN
        center = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val side = minOf(context.dp(if (access) 344 else 280), measuredWidth, measuredHeight)
                val exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
                getChildAt(0).measure(exact, exact)
            }
        }
        center.addView(context.illustration(kind), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        addView(center, LayoutParams(MATCH_PARENT, context.dp(180), 1f))
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(20) })
        addView(action, MATCH_PARENT, WRAP_CONTENT)
        other?.let { addView(it, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) }) }
        addView(later, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
    }

    fun showAccessHelp(retrying: Boolean, appInfo: () -> Unit, guide: () -> Unit,
                       profile: AccessGuide = AccessGuide.ANDROID) {
        detail.setTextColor(ink)
        detail.textSize = 17f
        val galaxy = profile != AccessGuide.ANDROID
        val controls = context.getString(R.string.controls_name)
        if (retrying || galaxy) {
            later.background = null
            later.setTextColor(muted)
            later.textSize = 15f
        }
        if (retrying) {
            val retry = if (galaxy) context.getString(R.string.galaxy_retry, controls)
                else TextUtils.expandTemplate(context.getText(R.string.retry_help), controls)
            show(context.getString(R.string.retry_title), retry,
                context.getString(R.string.open_accessibility), canSkip = true)
            action.setOnClickListener { primary() }
            later.setText(R.string.still_blocked)
            later.setOnClickListener { guide() }
        } else if (galaxy) {
            show(context.getString(R.string.access_help_title), context.getString(R.string.galaxy_help, controls),
                context.getString(R.string.open_app_info), canSkip = true)
            action.setOnClickListener { appInfo() }
            later.setText(R.string.open_accessibility)
            later.setOnClickListener { primary() }
        } else {
            show(context.getString(R.string.access_help_title), context.getText(R.string.access_help),
                context.getString(R.string.open_app_info))
            action.setOnClickListener { appInfo() }
        }
    }

    fun show(title: String, body: CharSequence, button: String, canSkip: Boolean = false, busy: Boolean = false) {
        heading.text = title
        heading.visibility = if (title.isEmpty()) INVISIBLE else VISIBLE
        detail.text = body
        detail.visibility = if (body.isEmpty()) INVISIBLE else VISIBLE
        action.text = button
        action.isEnabled = !busy
        action.alpha = if (busy) .6f else 1f
        later.visibility = if (canSkip) VISIBLE else GONE
        other?.visibility = later.visibility
    }
}

/** Reuse the setup artwork and controls, with a small lock attached to the mascot. */
private class DashAccessView(context: Context, switch: () -> Unit) :
    LinearLayout(context) {
    private val title = context.title("")
    private val detail = context.label("").apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setLinkTextColor(0xffc9a3f5.toInt())
        movementMethod = LinkMovementMethod.getInstance()
    }
    private val reason = context.label("").apply {
        alpha = .6f
        setTextIsSelectable(true)
    }
    private val action = context.pill(context.getString(R.string.switch_account), tap = switch)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(30), 0, context.dp(30), 0)
        val side = context.dp(204)
        addView(AccessArt(context), side, side)
        addView(title, MATCH_PARENT, WRAP_CONTENT)
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(reason, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(action, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = context.dp(24)
            action.setPadding(context.dp(28), context.dp(12), context.dp(28), context.dp(12))
        })
    }

    fun show(signing: Boolean, finishing: Boolean, canResume: Boolean, error: String?, server: String?) {
        title.setText(if (signing) R.string.switch_account else R.string.dash_access_title)
        detail.text = when {
            signing && !finishing -> "Finish sign-in in your browser, then return here."
            signing || !error.isNullOrEmpty() -> error
            else -> context.getText(R.string.dash_access_detail)
        }
        detail.visibility = if (detail.text.isEmpty()) GONE else VISIBLE
        val shown = !signing && error.isNullOrEmpty()
        reason.text = if (shown) context.getString(R.string.dash_access_reason, server ?: "no reason given") else ""
        reason.visibility = if (shown) VISIBLE else GONE
        action.text = when {
            finishing -> "Finishing sign-in…"
            !signing -> context.getString(R.string.switch_account)
            canResume -> "Continue sign-in"
            else -> "Opening sign-in…"
        }
        action.isEnabled = !signing || canResume
        action.alpha = if (action.isEnabled) 1f else .6f
    }
}

private class AccessArt(context: Context) : View(context) {
    private val mascot = requireNotNull(context.getDrawable(R.drawable.cursor)).apply { setBounds(53, 61, 175, 183) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = RadialGradient(120f, 120f, 120f, 0x669d6be3, Color.TRANSPARENT, Shader.TileMode.CLAMP)

    override fun onDraw(canvas: Canvas) = with(canvas) {
        save()
        scale(this@AccessArt.width / 240f, this@AccessArt.height / 240f)
        paint.style = Paint.Style.FILL
        paint.shader = glow
        drawCircle(120f, 120f, 120f, paint)
        paint.shader = null
        save()
        rotate(-9f, 114f, 122f)
        mascot.draw(this)
        restore()
        paint.color = 0xff9d6be3.toInt()
        drawCircle(159f, 153f, 25f, paint)
        paint.color = Color.WHITE
        drawRoundRect(149f, 150f, 169f, 165f, 4f, 4f, paint)
        paint.strokeWidth = 3.6f
        paint.style = Paint.Style.STROKE
        drawRoundRect(153f, 141f, 165f, 158f, 6f, 6f, paint)
        restore()
    }
}

internal class HomeView(context: Context, start: () -> Unit, options: (View) -> Unit) :
    FrameLayout(context) {
    private val art = context.illustration(Scene.HOME)
    private val control = FrameLayout(context)
    private var access: DashAccessView? = null
    private val footer = LinearLayout(context)
    private val status = context.label("").apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val menu = ImageButton(context).apply {
        setImageResource(R.drawable.more)
        setBackgroundResource(R.drawable.more_background)
        contentDescription = context.getString(R.string.more_options)
        filterTouchesWhenObscured = true
        setOnClickListener { options(it) }
    }
    private val button = object : Button(context) {
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (isLongClickable) info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_LONG_CLICK, context.getString(R.string.more_options)))
        }

        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .94f else 1f
            (parent as? View)?.animate()?.scaleX(scale)?.scaleY(scale)
                ?.setInterpolator(if (pressed) null else OvershootInterpolator())
                ?.setDuration(if (pressed) 80 else 240)?.start()
        }
    }.apply {
        background = null
        isAllCaps = false
        letterSpacing = -.02f
        includeFontPadding = false
        stateListAnimator = null
        setTextColor(Color.WHITE)
        textSize = 23f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        setPadding(0, 0, 0, context.dp(32))
        filterTouchesWhenObscured = true
        setOnClickListener { start() }
        setOnLongClickListener { options(menu); true }
    }

    init {
        val size = context.dp(204)
        addView(menu, LayoutParams(context.dp(48), context.dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = context.dp(8)
            marginEnd = context.dp(14)
        })
        control.addView(art, MATCH_PARENT, MATCH_PARENT)
        control.addView(button, MATCH_PARENT, MATCH_PARENT)
        addView(control, LayoutParams(size, size, Gravity.CENTER))
        status.setPadding(context.dp(20), 0, context.dp(20), 0)
        addView(status, MATCH_PARENT, WRAP_CONTENT)
        footer.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPagePadding()
        }
        addView(footer, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }

    // Keep the button centered unless the footer or a multi-line error would overlap it.
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        val required = (access?.measuredHeight ?: control.measuredHeight) +
            (if (access == null) status.measuredHeight else 0) + footer.measuredHeight + context.dp(96)
        if (measuredHeight < required) super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(required, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        access?.let {
            // Center the visible artwork and controls between the menu and footer.
            // The top 52dp of the illustration is just the glow.
            val top = (menu.bottom + footer.top - it.height - context.dp(52)) / 2
            it.offsetTopAndBottom(top - it.top)
            return
        }
        val room = footer.top - status.measuredHeight - context.dp(32)
        control.offsetTopAndBottom(minOf(0, room - control.bottom))
        status.offsetTopAndBottom(control.bottom + context.dp(16) - status.top)
    }

    fun showAccount(signing: Boolean, finishing: Boolean, canResume: Boolean, error: String?, reason: String?,
                    switch: () -> Unit) {
        control.visibility = GONE
        status.visibility = GONE
        menu.visibility = if (signing) INVISIBLE else VISIBLE
        val panel = access ?: DashAccessView(context, switch).also {
            access = it
            addView(it, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        panel.show(signing, finishing, canResume, error, reason)
    }

    /** [action] runs when [message] is tapped. While [listening], [message] is the live text. */
    fun show(live: Boolean, pending: Boolean, message: String, action: (() -> Unit)? = null,
             listening: Boolean = false, model: String = "") {
        access?.let {
            removeView(it)
            access = null
            control.visibility = VISIBLE
        }
        button.text = if (live) "Stop" else "Start"
        button.contentDescription = context.getString(if (live) R.string.stop_session else R.string.start_voice)
        button.isEnabled = live || !pending
        button.isLongClickable = !live && !pending
        menu.visibility = if (live || pending) INVISIBLE else VISIBLE
        // A screen reader must not speak into the open microphone: its words would run as the task.
        status.accessibilityLiveRegion = if (listening) ACCESSIBILITY_LIVE_REGION_NONE else ACCESSIBILITY_LIVE_REGION_POLITE
        status.text = message.ifEmpty { model }
        status.visibility = if (status.text.isNullOrEmpty()) GONE else VISIBLE
        if (action != null) {
            status.setTextColor(0xffc9a3f5.toInt())
            status.minimumHeight = context.dp(48)
            status.setOnClickListener { action() }
            status.isFocusable = true
        } else {
            status.setOnClickListener(null)
            status.isClickable = false
            status.isFocusable = false
            status.minimumHeight = 0
            status.setTextColor(muted)
        }
    }
}
