package com.localcast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException

class SenderActivity : Activity() {
    companion object {
        private const val REQ_CAPTURE = 1
        private const val REQ_PERMS = 2
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var hostField: EditText
    private lateinit var pinField: EditText
    private lateinit var list: LinearLayout
    private lateinit var hint: TextView
    private lateinit var resSeg: Segmented
    private lateinit var fpsSeg: Segmented
    private lateinit var audioSwitch: Switch
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var mainBtn: TextView

    private var found: Map<String, String> = emptyMap()
    private var selectedIp: String? = null
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("lc", MODE_PRIVATE)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }
        col.add(label("Send this screen", 20f, Tok.foreground, Typeface.BOLD))
        col.add(label("Mirror to a LocalCast receiver on the same Wi-Fi or hotspot.", 14f, Tok.muted), 4)

        col.add(heading("Receivers"), 24)
        val rc = card()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hint = label("Searching…", 13f, Tok.muted)
        rc.add(list)
        rc.add(hint, 8)
        rc.add(button("Rescan") { scan() }, 12)
        col.add(rc, 8)

        col.add(heading("Or enter manually"), 24)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hostField = input("Receiver address", prefs.getString("host", "") ?: "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        pinField = input("PIN", prefs.getInt("pin", 0).let { if (it == 0) "" else it.toString() }, InputType.TYPE_CLASS_NUMBER)
        row.add(hostField, 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        row.add(pinField, 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 8)
        col.add(row, 8)

        col.add(heading("Quality"), 24)
        resSeg = Segmented(this, listOf("720p", "1080p"), prefs.getInt("res", 0))
        fpsSeg = Segmented(this, listOf("30 fps", "60 fps"), prefs.getInt("fps", 0))
        col.add(resSeg, 8)
        col.add(fpsSeg, 8)
        val audioRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        audioSwitch = Switch(this).apply { isChecked = prefs.getBoolean("audio", true) }
        audioRow.add(label("Share audio", 15f, Tok.foreground), 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        audioRow.addView(audioSwitch)
        col.add(audioRow, 14)

        val st = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusDot = dot(Tok.offline)
        statusText = label("Ready", 14f, Tok.muted)
        st.addView(statusDot)
        st.add(statusText, 0, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f, 10)
        col.add(st, 28)
        mainBtn = button("Start casting", primary = true) { onMainClick() }
        col.add(mainBtn, 10)

        val tip = card()
        tip.add(label("For the lowest lag use a 5 GHz network. If one phone is the hotspot, set its band to 5 GHz in hotspot settings and keep the two devices close.", 13f, Tok.muted))
        col.add(tip, 20)

        setContentView(ScrollView(this).apply { setBackgroundColor(Tok.background); isFillViewport = true; addView(col) })
        mainBtn.requestFocus()
        render()
    }

    override fun onResume() {
        super.onResume()
        CastService.listener = { s, m -> status(s, m) }
        status(CastService.lastState, if (CastService.lastMsg.isEmpty()) "Ready" else CastService.lastMsg)
        if (!CastService.running) scan()
    }

    override fun onPause() {
        CastService.listener = null
        super.onPause()
    }

    private fun input(hintText: String, value: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        setText(value)
        textSize = 16f
        typeface = Typeface.MONOSPACE
        setTextColor(Tok.foreground)
        setHintTextColor(Tok.offline)
        setSingleLine(true)
        inputType = type
        background = rounded(Tok.card, Tok.border, 1, 8)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    // ---- discovery --------------------------------------------------------------------------

    private fun scan() {
        if (scanning) return
        scanning = true
        hint.text = "Searching…"
        Thread {
            val res = LinkedHashMap<String, String>()
            try {
                val sock = DatagramSocket()
                sock.broadcast = true
                sock.soTimeout = 150
                val msg = "LCC?".toByteArray()
                repeat(4) {
                    for (b in Net.broadcasts()) {
                        try { sock.send(DatagramPacket(msg, msg.size, b, Proto.DISCOVERY_PORT)) } catch (_: Exception) {}
                    }
                    val end = SystemClock.elapsedRealtime() + 450
                    while (SystemClock.elapsedRealtime() < end) {
                        try {
                            val p = DatagramPacket(ByteArray(128), 128)
                            sock.receive(p)
                            val parts = String(p.data, 0, p.length).split("|")
                            val ip = p.address.hostAddress
                            if (parts[0] == "LCC!" && ip != null) res[ip] = parts.getOrElse(1) { "Receiver" }
                        } catch (_: SocketTimeoutException) {}
                    }
                }
                sock.close()
            } catch (_: Exception) {}
            runOnUiThread { scanning = false; found = res; render() }
        }.start()
    }

    private fun render() {
        list.removeAllViews()
        for ((ip, name) in found) {
            val sel = ip == selectedIp
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = interactiveBg(if (sel) Tok.accent else Tok.card, if (sel) Tok.offline else Tok.border, Tok.accent, 8)
                setOnClickListener { selectedIp = ip; hostField.setText(ip); render() }
            }
            r.addView(dot(Tok.active))
            r.add(label(name, 15f, Tok.foreground, Typeface.BOLD), 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 10)
            r.addView(label(ip, 13f, Tok.muted, mono = true))
            list.add(r, 6)
        }
        hint.text = if (found.isEmpty() && !scanning) "No receivers found. Open Receive on the projector, or type its address below." else if (scanning) "Searching…" else "${found.size} found"
    }

    // ---- start / stop -----------------------------------------------------------------------

    private fun onMainClick() {
        if (CastService.running) {
            startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP))
            return
        }
        val host = hostField.text.toString().trim()
        val pin = pinField.text.toString().toIntOrNull()
        if (host.isEmpty() || pin == null) { status(CastService.State.ERROR, "Enter the receiver address and PIN"); return }
        val need = ArrayList<String>()
        if (audioSwitch.isChecked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERMS) else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) askCapture()   // denied audio just means "no audio"
    }

    private fun askCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) { status(CastService.State.ERROR, "Screen capture was not allowed"); return }
        val host = hostField.text.toString().trim()
        val pin = pinField.text.toString().toIntOrNull() ?: 0
        prefs.edit().putString("host", host).putInt("pin", pin).putInt("res", resSeg.index)
            .putInt("fps", fpsSeg.index).putBoolean("audio", audioSwitch.isChecked).apply()
        val i = Intent(this, CastService::class.java).setAction(CastService.ACTION_START)
            .putExtra("code", resultCode).putExtra("data", data)
            .putExtra("host", host).putExtra("pin", pin)
            .putExtra("short", if (resSeg.index == 0) 720 else 1080)
            .putExtra("fps", if (fpsSeg.index == 0) 30 else 60)
            .putExtra("audio", audioSwitch.isChecked)
        startForegroundService(i)
    }

    private fun status(st: CastService.State, msg: String) {
        statusText.text = msg
        statusDot.setDot(
            when (st) {
                CastService.State.CONNECTING -> Tok.idle
                CastService.State.LIVE -> Tok.running
                CastService.State.ERROR -> Tok.error
                CastService.State.STOPPED -> Tok.offline
            }
        )
        statusDot.pulse(st == CastService.State.LIVE)
        val active = st == CastService.State.CONNECTING || st == CastService.State.LIVE
        mainBtn.text = if (active) "Stop casting" else "Start casting"
        mainBtn.background = interactiveBg(if (active) Tok.error else Tok.primary, 0, Tok.primaryPressed)
    }
}
