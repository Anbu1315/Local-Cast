package com.localcast

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** Semantic design tokens: neutral dark surfaces, colour reserved for status. */
object Tok {
    val background = 0xFF0A0A0A.toInt()
    val card = 0xFF171717.toInt()
    val border = 0xFF2E2E2E.toInt()
    val accent = 0xFF262626.toInt()
    val foreground = 0xFFFAFAFA.toInt()
    val muted = 0xFFA1A1A1.toInt()
    val primary = 0xFFE5E5E5.toInt()
    val primaryFg = 0xFF171717.toInt()
    val primaryPressed = 0xFFCFCFCF.toInt()
    // status colours
    val running = 0xFF22D3EE.toInt()
    val active = 0xFF4ADE80.toInt()
    val idle = 0xFFFACC15.toInt()
    val error = 0xFFF87171.toInt()
    val offline = 0xFF737373.toInt()
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun Context.rounded(fill: Int, stroke: Int = 0, strokeDp: Int = 0, radiusDp: Int = 10): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

/** Normal / pressed / focused (D-pad ring) states, so remotes work on projectors. */
fun Context.interactiveBg(fill: Int, stroke: Int, pressed: Int, radiusDp: Int = 8): StateListDrawable =
    StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(pressed, Tok.foreground, 2, radiusDp))
        addState(intArrayOf(android.R.attr.state_pressed), rounded(pressed, stroke, 1, radiusDp))
        addState(intArrayOf(), rounded(fill, stroke, 1, radiusDp))
    }

fun Context.label(
    s: String, sp: Float = 14f, color: Int = Tok.foreground,
    style: Int = Typeface.NORMAL, mono: Boolean = false
): TextView = TextView(this).apply {
    text = s
    textSize = sp
    setTextColor(color)
    setTypeface(if (mono) Typeface.MONOSPACE else Typeface.DEFAULT, style)
}

fun Context.heading(s: String): TextView =
    label(s.uppercase(), 12f, Tok.muted, Typeface.BOLD).apply { letterSpacing = 0.08f }

fun Context.button(s: String, primary: Boolean = false, onClick: () -> Unit): TextView =
    label(s, 15f, if (primary) Tok.primaryFg else Tok.foreground, Typeface.BOLD).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        isFocusable = true
        isClickable = true
        background = if (primary) interactiveBg(Tok.primary, 0, Tok.primaryPressed)
        else interactiveBg(Tok.card, Tok.border, Tok.accent)
        setOnClickListener { onClick() }
    }

fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Tok.card, Tok.border, 1, 12)
    setPadding(dp(16), dp(16), dp(16), dp(16))
}

fun Context.dot(color: Int, sizeDp: Int = 10): View = View(this).apply {
    background = GradientDrawable().apply { setShape(GradientDrawable.OVAL); setColor(color) }
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

fun View.setDot(color: Int) { (background as GradientDrawable).setColor(color) }

fun View.pulse(on: Boolean) {
    (tag as? ObjectAnimator)?.cancel()
    alpha = 1f
    if (on) {
        val a = ObjectAnimator.ofFloat(this, View.ALPHA, 1f, 0.3f).apply {
            duration = 800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
        tag = a
        a.start()
    } else tag = null
}

fun LinearLayout.add(
    v: View, topDp: Int = 0,
    w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    weight: Float = 0f, startDp: Int = 0
): View {
    addView(v, LinearLayout.LayoutParams(w, h, weight).apply {
        topMargin = context.dp(topDp)
        marginStart = context.dp(startDp)
    })
    return v
}

class Segmented(
    ctx: Context, private val options: List<String>, var index: Int,
    private val onChange: (Int) -> Unit = {}
) : LinearLayout(ctx) {
    private val cells = ArrayList<TextView>()

    init {
        orientation = HORIZONTAL
        background = ctx.rounded(Tok.card, Tok.border, 1, 10)
        setPadding(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3))
        options.forEachIndexed { i, s ->
            val c = ctx.label(s, 14f, Tok.muted, Typeface.BOLD).apply {
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(0, ctx.dp(10), 0, ctx.dp(10))
                setOnClickListener { select(i) }
            }
            addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            cells.add(c)
        }
        paint()
    }

    fun select(i: Int) { index = i; paint(); onChange(i) }

    private fun paint() {
        cells.forEachIndexed { i, c ->
            val on = i == index
            c.setTextColor(if (on) Tok.primaryFg else Tok.muted)
            c.background = context.interactiveBg(if (on) Tok.primary else 0, 0, if (on) Tok.primaryPressed else Tok.accent, 8)
        }
    }
}
