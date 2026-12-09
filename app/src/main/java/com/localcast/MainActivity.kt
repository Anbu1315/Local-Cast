package com.localcast

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val colW = minOf(resources.displayMetrics.widthPixels - dp(40), dp(520))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(32), 0, dp(32)) }
        col.add(label("LocalCast", 28f, Tok.foreground, Typeface.BOLD))
        col.add(label("Low-lag screen casting over your local Wi-Fi or hotspot. No internet, no accounts.", 14f, Tok.muted), 6)

        val send = choice("Send this screen", "Mirror this device to a projector or another device.") {
            startActivity(Intent(this, SenderActivity::class.java))
        }
        val receive = choice("Receive (projector mode)", "Show another device's screen here.") {
            startActivity(Intent(this, ReceiverActivity::class.java))
        }
        col.add(send, 28)
        col.add(receive, 12)

        col.add(heading("How it works"), 28)
        col.add(
            label(
                "1. Put both devices on the same Wi-Fi, or turn on a hotspot on either one and join it from the other.\n" +
                    "2. On the projector open Receive and note the address and PIN.\n" +
                    "3. On the phone open Send, pick the projector and tap Start casting.",
                14f, Tok.muted
            ).apply { setLineSpacing(0f, 1.2f) }, 8
        )

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(col, LinearLayout.LayoutParams(colW, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Tok.background)
            addView(wrap)
        })
        send.requestFocus()
    }

    private fun choice(title: String, sub: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        isClickable = true
        background = interactiveBg(Tok.card, Tok.border, Tok.accent, 12)
        setPadding(dp(18), dp(18), dp(18), dp(18))
        add(label(title, 18f, Tok.foreground, Typeface.BOLD))
        add(label(sub, 14f, Tok.muted), 4)
        setOnClickListener { onClick() }
    }
}
