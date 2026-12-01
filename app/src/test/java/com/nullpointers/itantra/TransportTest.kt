package com.nullpointers.itantra

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException

/** The shared read loop every bearer uses: frames are self-delimiting by the header length. */
class TransportTest {
    private val vc = VarnaCode(javaClass.getResourceAsStream("/codebooks.json")!!.readBytes().decodeToString())

    @Test fun splitsBackToBackFramesAndStopsAtEof() {
        val f1 = Frame.pack(vc, "पानी बढ़ रहा है", "hi", Frame.NORMAL, 1)
        val f2 = Frame.pack(vc, "", "hi", Frame.ACK, 1)          // 9-byte ACK
        val f3 = Frame.pack(vc, "Cyclone landfall in 2 hours", "en", Frame.ALERT, 2)
        val stream = DataInputStream(ByteArrayInputStream(f1 + f2 + f3))
        val got = mutableListOf<ByteArray>()
        try { pumpFrames(stream) { got += it } } catch (_: EOFException) { }
        assertEquals(3, got.size)
        assertArrayEquals(f1, got[0]); assertArrayEquals(f2, got[1]); assertArrayEquals(f3, got[2])
        assertEquals(Frame.ACK, got[1][0].toInt() and 3)
        assertEquals(2, got[2][1].toInt() and 0xFF)
    }

    @Test fun truncatedFrameNeverDelivered() {
        val f = Frame.pack(vc, "Send boats to ward 7", "en", Frame.NORMAL, 9)
        val got = mutableListOf<ByteArray>()
        try { pumpFrames(DataInputStream(ByteArrayInputStream(f.copyOf(f.size - 3)))) { got += it } }
        catch (_: EOFException) { }
        assertTrue("partial frame must not surface", got.isEmpty())
    }

    /** header + plen bytes of payload + 2 CRC bytes; pumpFrames only frames, the CRC is checked later. */
    private fun raw(plen: Int, fill: Int = 0x5A) = byteArrayOf(0, 7, (plen ushr 8).toByte(), plen.toByte()) + ByteArray(plen + 2) { fill.toByte() }

    private fun pump(bytes: ByteArray, max: Int = MAX_FRAME): Pair<List<ByteArray>, List<Int>> {
        val got = mutableListOf<ByteArray>(); val over = mutableListOf<Int>()
        try { pumpFrames(DataInputStream(ByteArrayInputStream(bytes)), max, { over += it }) { got += it } } catch (_: EOFException) { }
        return got to over
    }

    @Test fun oversizeFrameSkippedCountedAndStreamStaysInSync() {
        val f1 = Frame.pack(vc, "पानी बढ़ रहा है", "hi", Frame.NORMAL, 1)
        val f2 = Frame.pack(vc, "Cyclone landfall in 2 hours", "en", Frame.ALERT, 2)
        val (got, over) = pump(f1 + raw(0xFFFF) + f2 + raw(5000) + f1)
        assertEquals(3, got.size)
        assertArrayEquals(f1, got[0]); assertArrayEquals(f2, got[1]); assertArrayEquals(f1, got[2])
        assertEquals(listOf(0xFFFF + 6, 5006), over)
    }

    @Test fun capIsInclusive() {
        val (got, over) = pump(raw(MAX_FRAME - 6) + raw(MAX_FRAME - 5) + raw(0))
        assertEquals(listOf(MAX_FRAME, 6), got.map { it.size }); assertEquals(listOf(MAX_FRAME + 1), over)
        val (g2, o2) = pump(raw(300) + raw(10), max = 255)                 // the LoRa bridge's cap, if a bearer wants it
        assertEquals(listOf(16), g2.map { it.size }); assertEquals(listOf(306), o2)
    }

    @Test fun truncatedOversizeFrameNeverDeliveredOrCounted() {
        val (got, over) = pump(raw(9000).copyOf(5000))
        assertTrue(got.isEmpty()); assertTrue(over.isEmpty())             // EOF while skipping: the peer is gone
    }

    @Test fun longTypedTextStillFitsSealedAndRelayed() {
        val keys = Secure.Keys(ByteArray(16) { 1 })
        for ((lang, line) in listOf("en" to "Water is rising near the school, send two boats and a medic. ", "hi" to "स्कूल के पास पानी बढ़ रहा है, दो नाव और एक डॉक्टर भेजो। ")) {
            val text = line.repeat(2000 / line.length + 1).take(2000)
            val inner = Frame.pack(vc, text, lang, Frame.NORMAL, 3, prosody = 0x26, location = 19.07 to 72.88)
            val wire = RelayEnvelope.wrap(Secure.seal(keys, 0x01020304, 1, inner), 0x0304, 3, 0)
            assertTrue("$lang: 2000 chars = ${wire.size} B", wire.size <= MAX_FRAME)
            val (got, over) = pump(wire)
            assertArrayEquals(wire, got.single()); assertTrue(over.isEmpty())
        }
    }
}
