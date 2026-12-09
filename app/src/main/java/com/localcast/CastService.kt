package com.localcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Sender: MediaProjection -> VirtualDisplay -> H.264 encoder (surface input, CBR, no B-frames)
 * -> small drop-oldest queue -> TCP_NODELAY socket. If the network falls behind we drop frames
 * and ask the encoder for a keyframe instead of letting latency build up.
 */
class CastService : Service() {
    enum class State { CONNECTING, LIVE, STOPPED, ERROR }

    companion object {
        const val ACTION_START = "com.localcast.START"
        const val ACTION_STOP = "com.localcast.STOP"
        private const val CHANNEL = "cast"

        @Volatile var running = false
        @Volatile var lastState = State.STOPPED
        @Volatile var lastMsg = ""
        @Volatile var listener: ((State, String) -> Unit)? = null
        private val ui = Handler(Looper.getMainLooper())

        fun publish(s: State, msg: String) {
            lastState = s
            lastMsg = msg
            ui.post { listener?.invoke(s, msg) }
        }
    }

    private class Item(val gen: Int, val type: Int, val pts: Long, val data: ByteArray)

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayBlockingQueue<Item>(4)

    @Volatile private var generation = 0
    @Volatile private var waitKey = false
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var failed = false
    @Volatile private var live = false
    @Volatile private var bytesSent = 0L
    @Volatile private var dropped = 0

    private var inputSurface: Surface? = null
    private var vd: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var socket: Socket? = null
    private var writer: Proto.Writer? = null
    private var audioRec: AudioRecord? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var encW = 0
    private var encH = 0
    private var dpi = 320
    private var host = ""
    private var pin = 0
    private var shortSide = 720
    private var fps = 30
    private var wantAudio = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        running = true
        failed = false
        live = false
        host = intent.getStringExtra("host") ?: ""
        pin = intent.getIntExtra("pin", 0)
        shortSide = intent.getIntExtra("short", 720)
        fps = intent.getIntExtra("fps", 30)
        wantAudio = intent.getBooleanExtra("audio", false)
        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data")

        startInForeground()
        if (data == null) { fail("Capture permission missing"); return START_NOT_STICKY }
        acquireLocks()
        publish(State.CONNECTING, "Connecting to $host…")
        Thread({ connectThenStart(code, data) }, "cast-connect").start()
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen casting", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentTitle("Casting your screen")
            .setContentText("Tap Stop to end the session")
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun acquireLocks() {
        // Low-latency Wi-Fi mode: stops the radio power-saving that adds 20-100 ms spikes.
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "localcast:wifi").apply {
            setReferenceCounted(false); acquire()
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localcast:cpu").apply {
            setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L)
        }
    }

    // ---- connection -------------------------------------------------------------------------

    private fun connectThenStart(code: Int, data: Intent) {
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.sendBufferSize = 192 * 1024      // small buffer: back-pressure shows up fast, so we can drop
            s.trafficClass = 0x10              // IPTOS_LOWDELAY
            s.connect(InetSocketAddress(host, Proto.TCP_PORT), 4000)
            s.soTimeout = 4000
            socket = s
            val dos = DataOutputStream(s.getOutputStream())
            dos.writeInt(Proto.MAGIC)
            dos.writeInt(pin)
            dos.flush()
            if (s.getInputStream().read() != 1) throw IOException("Wrong PIN, or the receiver is busy")
            s.soTimeout = 0
            writer = Proto.Writer(s.getOutputStream())
            main.post { if (running) startPipeline(code, data) }
            Thread({ writerLoop() }, "cast-writer").start()
            Thread({ readerLoop(s) }, "cast-reader").start()
            Thread({ statsLoop() }, "cast-stats").start()
        } catch (e: Exception) {
            fail(e.message ?: "Could not connect")
        }
    }

    private fun writerLoop() {
        try {
            while (running) {
                val item = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (item.gen != generation) continue
                writer?.write(item.type, item.pts, item.data)
                bytesSent += item.data.size
            }
        } catch (e: Exception) {
            fail("Receiver disconnected")
        }
    }

    private fun readerLoop(s: Socket) {
        try {
            val inp = s.getInputStream()
            while (running) {
                val b = inp.read()
                if (b < 0) break
                if (b == Proto.REQ_KEY) main.post { requestKey() }
            }
        } catch (_: Exception) {}
        fail("Receiver disconnected")
    }

    private fun statsLoop() {
        var last = bytesSent
        try {
            while (running) {
                Thread.sleep(1000)
                writer?.write(Proto.PING, 0, ByteArray(0))     // keeps an idle (static-screen) link alive
                val now = bytesSent
                val mbps = (now - last) * 8.0 / 1e6
                last = now
                if (live) publish(State.LIVE, String.format(Locale.US, "Live · %dx%d · %.1f Mbps · %d dropped", encW, encH, mbps, dropped))
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            fail("Receiver disconnected")
        }
    }

    // ---- capture + encode -------------------------------------------------------------------

    private fun startPipeline(code: Int, data: Intent) {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            projection = p
            // Android 14+ requires a callback before createVirtualDisplay.
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { fail("Screen capture ended") } }
            }, main)
            val (w, h) = captureSize()
            startEncoder(w, h)
            vd = p.createVirtualDisplay(
                "LocalCast", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null
            )
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, main)
            if (wantAudio) startAudio(p)
            live = true
            publish(State.LIVE, "Live")
        } catch (e: Exception) {
            fail(e.message ?: "Could not start capture")
        }
    }

    @Suppress("DEPRECATION")
    private fun captureSize(): Pair<Int, Int> {
        val m = DisplayMetrics()
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        dpi = m.densityDpi
        var w = m.widthPixels
        var h = m.heightPixels
        val short = minOf(w, h)
        if (short > shortSide) {
            val f = shortSide.toFloat() / short
            w = (w * f).toInt()
            h = (h * f).toInt()
        }
        return Pair(w and 7.inv(), h and 7.inv())
    }

    private fun buildEncoder(w: Int, h: Int, baseline: Boolean): MediaCodec {
        val bitrate = (w.toLong() * h * fps * 0.15).toInt().coerceIn(2_000_000, 25_000_000)
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)                 // real-time
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)             // no reordering delay
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L) // static screen still produces output
            // Baseline = no B-frames by definition, so the decoder can output every frame immediately.
            if (baseline) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    private fun startEncoder(w: Int, h: Int) {
        val c = try { buildEncoder(w, h, true) } catch (e: Exception) { buildEncoder(w, h, false) }
        inputSurface = c.createInputSurface()
        c.start()
        queue.clear()
        waitKey = false
        encoder = c
        encW = w
        encH = h
        val gen = ++generation
        Thread({ drain(c, gen, w, h) }, "enc-drain").start()
    }

    private fun releaseEncoder() {
        generation++
        val c = encoder
        encoder = null
        try { c?.stop() } catch (_: Exception) {}
        try { c?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
    }

    private fun drain(c: MediaCodec, gen: Int, w: Int, h: Int) {
        val info = MediaCodec.BufferInfo()
        try {
            while (gen == generation && running) {
                val i = c.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val data = ByteArray(info.size)
                    buf.get(data)
                    emit(gen, w, h, info.flags, info.presentationTimeUs, data)
                }
                c.releaseOutputBuffer(i, false)
            }
        } catch (e: IOException) {
            if (gen == generation && running) fail("Receiver disconnected")
        } catch (e: Exception) {
            if (gen == generation && running) fail("Encoder stopped: ${e.message}")
        }
    }

    private fun emit(gen: Int, w: Int, h: Int, flags: Int, pts: Long, data: ByteArray) {
        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            val p = ByteBuffer.allocate(8 + data.size).putInt(w).putInt(h).put(data).array()
            writer?.write(Proto.CONFIG, 0, p)
            return
        }
        val key = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val type = if (key) Proto.VIDEO_KEY else Proto.VIDEO
        if (waitKey) {                       // after a drop, P-frames are useless until the next keyframe
            if (!key) { dropped++; return }
            waitKey = false
            queue.clear()
        }
        if (!queue.offer(Item(gen, type, pts, data))) {
            dropped++
            queue.clear()
            waitKey = true
            requestKey()
        }
    }

    private fun requestKey() {
        try {
            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    /** Phone rotated: restart the encoder at the new size and re-point the same virtual display. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running || vd == null) return
            val (w, h) = captureSize()
            if (w == encW && h == encH) return
            try {
                releaseEncoder()
                startEncoder(w, h)
                vd?.resize(w, h, dpi)
                vd?.surface = inputSurface
            } catch (e: Exception) {
                fail("Rotation failed: ${e.message}")
            }
        }
    }

    // ---- audio (optional) -------------------------------------------------------------------

    private fun startAudio(p: MediaProjection) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Proto.AUDIO_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val min = AudioRecord.getMinBufferSize(Proto.AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(maxOf(min, 19200))
                .build()
            audioRec = rec
            rec.startRecording()
            Thread({
                val buf = ByteArray(3840)               // 20 ms of 48 kHz stereo 16-bit
                try {
                    while (running) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) writer?.write(Proto.AUDIO, 0, buf, n)
                    }
                } catch (_: Exception) {}
            }, "cast-audio").start()
        } catch (_: Exception) {
            audioRec = null      // video keeps working without audio
        }
    }

    // ---- shutdown ---------------------------------------------------------------------------

    private fun fail(msg: String) {
        if (!running || failed) return
        failed = true
        publish(State.ERROR, msg)
        main.post { stopSelf() }
    }

    override fun onDestroy() {
        running = false
        live = false
        try { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        try { audioRec?.stop() } catch (_: Exception) {}
        audioRec?.release()
        audioRec = null
        releaseEncoder()
        vd?.release()
        vd = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { socket?.close() } catch (_: Exception) {}
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
        queue.clear()
        if (!failed) publish(State.STOPPED, "Stopped")
        super.onDestroy()
    }
}
