package com.localcast

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Projector side: TCP server + discovery responder + low-latency H.264 decoder straight to a SurfaceView. */
class ReceiverActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var root: FrameLayout
    private lateinit var sv: SurfaceView
    private lateinit var overlay: View
    private lateinit var ipText: TextView
    private lateinit var ipMore: TextView
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var pin: String

    @Volatile private var surface: Surface? = null
    @Volatile private var running = false
    @Volatile private var client: Socket? = null
    private var server: ServerSocket? = null
    private var disc: DatagramSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mcLock: WifiManager.MulticastLock? = null
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = lp
        hideBars()

        val prefs = getSharedPreferences("lc", MODE_PRIVATE)
        var p = prefs.getInt("rpin", 0)
        if (p !in 1000..9999) { p = (1000..9999).random(); prefs.edit().putInt("rpin", p).apply() }
        pin = p.toString()

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        sv = SurfaceView(this)
        sv.holder.addCallback(this)
        root.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = buildOverlay()
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun buildOverlay(): View {
        val colW = minOf(resources.displayMetrics.widthPixels - dp(48), dp(560))
        val c = card().apply { setPadding(dp(28), dp(28), dp(28), dp(28)) }
        val st = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusDot = dot(Tok.idle)
        statusText = label("Waiting for a sender", 14f, Tok.muted)
        st.addView(statusDot)
        st.add(statusText, 0, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f, 10)
        c.add(st)
        c.add(label("Ready to receive", 24f, Tok.foreground, Typeface.BOLD), 14)
        c.add(heading("Address"), 24)
        ipText = label("…", 40f, Tok.foreground, Typeface.BOLD, true)
        c.add(ipText, 6)
        ipMore = label("", 13f, Tok.muted, mono = true)
        c.add(ipMore, 4)
        c.add(heading("PIN"), 20)
        c.add(label(pin, 40f, Tok.foreground, Typeface.BOLD, true), 6)
        c.add(label("On the sending device open LocalCast → Send. This screen is listed as ${Build.MODEL}, or type the address and PIN.", 14f, Tok.muted), 24)
        return FrameLayout(this).apply {
            setBackgroundColor(Tok.background)
            addView(c, FrameLayout.LayoutParams(colW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
    }

    // ---- lifecycle --------------------------------------------------------------------------

    override fun onStart() {
        super.onStart()
        running = true
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "localcast:rx").apply { setReferenceCounted(false); acquire() }
        mcLock = wm.createMulticastLock("localcast:mc").apply { setReferenceCounted(false); acquire() }
        Thread({ acceptLoop() }, "rx-accept").start()
        Thread({ discoveryLoop() }, "rx-discovery").start()
        ui.post(refreshIp)
    }

    override fun onStop() {
        running = false
        ui.removeCallbacks(refreshIp)
        try { client?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        try { disc?.close() } catch (_: Exception) {}
        wifiLock?.let { if (it.isHeld) it.release() }
        mcLock?.let { if (it.isHeld) it.release() }
        super.onStop()
    }

    private val refreshIp = object : Runnable {
        override fun run() {
            if (!running) return
            val ips = Net.localIps()
            ipText.text = ips.firstOrNull() ?: "No network"
            ipMore.text = if (ips.size > 1) "Also: " + ips.drop(1).joinToString("  ") else ""
            ipMore.visibility = if (ips.size > 1) View.VISIBLE else View.GONE
            ui.postDelayed(this, 3000)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) { surface = holder.surface }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        try { client?.close() } catch (_: Exception) {}
    }

    // ---- network ----------------------------------------------------------------------------

    private fun discoveryLoop() {
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(Proto.DISCOVERY_PORT))
            disc = s
            val buf = ByteArray(64)
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (String(p.data, 0, p.length) == "LCC?") {
                    val reply = "LCC!|${Build.MODEL}|${Proto.TCP_PORT}".toByteArray()
                    s.send(DatagramPacket(reply, reply.size, p.address, p.port))
                }
            }
        } catch (_: Exception) {}
    }

    private fun acceptLoop() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(Proto.TCP_PORT))
            server = ss
            while (running) {
                val s = ss.accept()
                client = s
                try {
                    serve(s)
                } catch (_: Exception) {
                } finally {
                    try { s.close() } catch (_: Exception) {}
                    client = null
                    ui.post { showIdle() }
                }
            }
        } catch (_: Exception) {
            if (running) ui.post { statusDot.setDot(Tok.error); statusText.text = "Port ${Proto.TCP_PORT} is busy" }
        }
    }

    private fun serve(s: Socket) {
        s.tcpNoDelay = true
        s.soTimeout = 4000                       // sender pings every second; silence = gone
        val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 128 * 1024))
        val out = s.getOutputStream()
        val magic = inp.readInt()
        val given = inp.readInt()
        if (magic != Proto.MAGIC || given.toString() != pin) { out.write(0); out.flush(); return }
        out.write(1)
        out.flush()
        ui.post { showConnected() }

        var dec: VideoDecoder? = null
        val audio = PcmPlayer()
        val requestKey = { try { out.write(Proto.REQ_KEY); out.flush() } catch (_: Exception) {} }
        try {
            while (running) {
                val f = Proto.read(inp)
                when (f.type) {
                    Proto.CONFIG -> {
                        val bb = ByteBuffer.wrap(f.data)
                        val w = bb.getInt()
                        val h = bb.getInt()
                        val csd = f.data.copyOfRange(8, f.data.size)
                        val surf = prepareSurface(w, h) ?: return
                        dec?.release()
                        dec = VideoDecoder(surf, requestKey).also { it.start(w, h, csd) }
                    }
                    Proto.VIDEO_KEY, Proto.VIDEO -> dec?.feed(f)
                    Proto.AUDIO -> audio.play(f.data)
                }
            }
        } finally {
            dec?.release()
            audio.release()
        }
    }

    /** Fit the SurfaceView to the stream's aspect ratio (letterbox) and hand back its Surface. */
    private fun prepareSurface(w: Int, h: Int): Surface? {
        val latch = CountDownLatch(1)
        ui.post {
            val rw = root.width
            val rh = root.height
            if (rw > 0 && rh > 0) {
                val scale = minOf(rw.toFloat() / w, rh.toFloat() / h)
                sv.layoutParams = FrameLayout.LayoutParams((w * scale).toInt(), (h * scale).toInt(), Gravity.CENTER)
            }
            sv.holder.setFixedSize(w, h)
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        SystemClock.sleep(30)
        return surface
    }

    private fun showConnected() {
        overlay.visibility = View.GONE
        statusDot.setDot(Tok.running)
        statusText.text = "Receiving"
    }

    private fun showIdle() {
        overlay.visibility = View.VISIBLE
        statusDot.setDot(Tok.idle)
        statusText.text = "Waiting for a sender"
    }
}

/** H.264 decoder in low-latency mode. Only the newest decoded frame is ever rendered. */
private class VideoDecoder(private val surface: Surface, private val requestKey: () -> Unit) {
    private var codec: MediaCodec? = null
    @Volatile private var alive = false
    @Volatile private var waitKey = false
    private var thread: Thread? = null

    fun start(w: Int, h: Int, cfg: ByteArray) {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        var idx = -1
        for (i in 4 until cfg.size - 3) {
            if (cfg[i] == 0.toByte() && cfg[i + 1] == 0.toByte() && cfg[i + 2] == 0.toByte() && cfg[i + 3] == 1.toByte()) { idx = i; break }
        }
        if (idx > 0) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.copyOfRange(0, idx)))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(cfg.copyOfRange(idx, cfg.size)))
        } else fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(1_000_000, w * h))
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)   // Android 11+

        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(fmt, surface, null, 0)
        c.start()
        codec = c
        alive = true
        thread = Thread({ drain(c) }, "rx-render").also { it.start() }
    }

    fun feed(f: Proto.Frame) {
        val c = codec ?: return
        if (waitKey && f.type == Proto.VIDEO) return
        if (f.type == Proto.VIDEO_KEY) waitKey = false
        try {
            val i = c.dequeueInputBuffer(20_000)
            if (i < 0) { waitKey = true; requestKey(); return }      // decoder behind: drop, resync on next keyframe
            val buf = c.getInputBuffer(i) ?: return
            buf.clear()
            buf.put(f.data)
            c.queueInputBuffer(i, 0, f.data.size, f.pts, 0)
        } catch (_: Exception) {}
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var pending = -1
        try {
            while (alive) {
                val i = c.dequeueOutputBuffer(info, if (pending >= 0) 0 else 10_000)
                if (i >= 0) {
                    if (pending >= 0) c.releaseOutputBuffer(pending, false)   // newer frame exists: skip the stale one
                    pending = i
                } else if (pending >= 0) {
                    c.releaseOutputBuffer(pending, true)                      // render immediately, no timestamp wait
                    pending = -1
                }
            }
        } catch (_: Exception) {}
    }

    fun release() {
        alive = false
        try { thread?.join(300) } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }
}

/** Low-latency PCM playback; non-blocking writes drop audio instead of building up delay. */
private class PcmPlayer {
    private var track: AudioTrack? = null

    fun play(d: ByteArray) {
        val t = track ?: create().also { track = it }
        t.write(d, 0, d.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    private fun create(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(Proto.AUDIO_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(Proto.AUDIO_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min * 2, 19200))
            .build()
        t.play()
        return t
    }

    fun release() {
        try { track?.stop() } catch (_: Exception) {}
        track?.release()
        track = null
    }
}
