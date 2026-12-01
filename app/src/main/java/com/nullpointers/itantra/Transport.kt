package com.nullpointers.itantra

import java.io.DataInputStream

/** A bearer for iTantra frames. Impls: NsdTransport (Wi-Fi/TCP), BtTransport (RFCOMM). */
interface Transport {
    fun start()
    /** @return number of peers the frame was written to */
    fun send(frame: ByteArray): Int
    fun stop()
}

/**
 * Largest frame a bearer reads: header + payload + CRC (#13). The LoRa bridge stops at 255 B; Wi-Fi and BT also carry
 * long typed text, and 2000 typed characters come to about 1.1-1.3 KB sealed and relayed, so 4 KiB leaves room. Without
 * a cap the 16-bit length field lets any peer ask for a 64 KiB allocation per frame. MainActivity refuses to send more.
 */
const val MAX_FRAME = 4096

/** Drops below the SEC layer, by reason (thread-safe). The settings sheet shows the total next to SecureLink.drops(). */
class DropCount {
    private val m = HashMap<String, Int>()
    fun add(reason: String) { synchronized(m) { m[reason] = (m[reason] ?: 0) + 1 } }
    fun snapshot(): Map<String, Int> = synchronized(m) { HashMap(m) }
    fun total(): Int = synchronized(m) { m.values.sum() }

    companion object {
        const val OVERSIZE = "oversize"
    }
}

/**
 * Shared read loop: frames are self-delimiting (len at bytes 2-3). Throws on disconnect.
 * A header announcing more than [maxFrame] bytes is read past in small chunks (never allocated), reported to
 * [onOversize] with the announced size, and the loop goes on with the next frame.
 */
fun pumpFrames(
    din: DataInputStream,
    maxFrame: Int = MAX_FRAME,
    onOversize: (Int) -> Unit = {},
    onFrame: (ByteArray) -> Unit,
): Nothing {
    val hdr = ByteArray(4)
    var scratch: ByteArray? = null
    while (true) {
        din.readFully(hdr)
        val plen = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
        if (plen + 6 > maxFrame) {
            val buf = scratch ?: ByteArray(512).also { scratch = it }
            var left = plen + 2
            while (left > 0) { val n = minOf(left, buf.size); din.readFully(buf, 0, n); left -= n }
            onOversize(plen + 6)
            continue
        }
        val rest = ByteArray(plen + 2)
        din.readFully(rest)
        onFrame(hdr + rest)
    }
}
