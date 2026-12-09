package com.localcast

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Wire format (TCP, one connection, sender -> receiver):
 *   hello : int MAGIC, int PIN                (receiver answers 1 byte: 1 = ok, 0 = refused)
 *   frame : byte type, long ptsUs, int len, payload
 *   CONFIG payload = int width, int height, H.264 SPS/PPS (Annex-B)
 *   AUDIO payload  = raw PCM 16-bit stereo 48 kHz
 * receiver -> sender: single byte REQ_KEY asks for a fresh keyframe.
 */
object Proto {
    const val TCP_PORT = 47800
    const val DISCOVERY_PORT = 47801
    const val MAGIC = 0x4C434331

    const val CONFIG = 0
    const val VIDEO_KEY = 1
    const val VIDEO = 2
    const val AUDIO = 3
    const val PING = 4

    const val REQ_KEY = 1
    const val AUDIO_RATE = 48000

    class Frame(val type: Int, val pts: Long, val data: ByteArray)

    class Writer(private val out: OutputStream) {
        /** One write() per frame so TCP_NODELAY sends header + payload together. */
        fun write(type: Int, pts: Long, data: ByteArray, len: Int = data.size) {
            val buf = ByteArray(13 + len)
            buf[0] = type.toByte()
            ByteBuffer.wrap(buf).apply { putLong(1, pts); putInt(9, len) }
            System.arraycopy(data, 0, buf, 13, len)
            synchronized(this) { out.write(buf); out.flush() }
        }
    }

    fun read(inp: DataInputStream): Frame {
        val type = inp.readUnsignedByte()
        val pts = inp.readLong()
        val len = inp.readInt()
        if (len < 0 || len > 8_000_000) throw IOException("bad frame length")
        val d = ByteArray(len)
        inp.readFully(d)
        return Frame(type, pts, d)
    }
}
