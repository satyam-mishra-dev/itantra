package com.nullpointers.itantra

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom
import kotlin.random.Random

/** QR pairing (#13): the pairing string, its checks, and the QR it turns into (decoded back with zxing's reader). */
class PairingTest {
    private val rng = Random(13)
    private fun key(kid: Int) = TeamKeys.Key(kid, rng.nextBytes(16))
    private val QR_ALNUM = ('0'..'9') + ('A'..'Z') + " $%*+-./:".toList()

    @Test fun roundTripEveryKid() {
        for (kid in 0..15) repeat(20) {
            val k = key(kid)
            val s = Pairing.encode(k)
            assertTrue(s, s.startsWith("ITANTRA:1:")); assertEquals(42, s.length)
            assertTrue("QR alphanumeric only: $s", s.all { it in QR_ALNUM })
            assertTrue(k.same(Pairing.decode(s)))
        }
    }

    @Test fun base32MatchesRfc4648() {
        // RFC 4648 section 10 test vectors, padding dropped
        for ((plain, enc) in listOf("" to "", "f" to "MY", "fo" to "MZXQ", "foo" to "MZXW6", "foob" to "MZXW6YQ",
                                    "fooba" to "MZXW6YTB", "foobar" to "MZXW6YTBOI")) {
            assertEquals(enc, Pairing.base32(plain.toByteArray()))
            if (enc.length % 8 == 0 || plain.isEmpty()) assertEquals(plain, String(Pairing.unbase32(enc)))
        }
    }

    @Test fun pastedTextIsForgiving() {
        val k = key(3)
        val s = Pairing.encode(k)
        for (pasted in listOf(" $s\n", s.lowercase(), s.chunked(7).joinToString(" "), s.chunked(20).joinToString("\n")))
            assertTrue(pasted, k.same(Pairing.decode(pasted)))
    }

    @Test fun badStringsRefusedWithAReason() {
        val s = Pairing.encode(key(7))
        val cases = mapOf(
            "" to "doesn't start", "hello" to "doesn't start", "ITANTRA:" to "no format version",
            "ITANTRA:2:" + s.substring(10) to "newer iTantra", "ITANTRA:x:" + s.substring(10) to "no format version",
            s.dropLast(1) to "wrong length", s + "A" to "wrong length", s.dropLast(1) + "1" to "not a pairing character",
        )
        for ((bad, why) in cases)
            try { Pairing.decode(bad); fail("accepted '$bad'") } catch (e: IllegalArgumentException) { assertTrue("$bad: ${e.message}", e.message!!.contains(why)) }
        // every single-character typo in the code part is caught (the 24-bit check, or the kid range)
        val b32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var n = 0
        for (i in 10 until s.length) for (c in b32) if (c != s[i]) {
            val typo = s.substring(0, i) + c + s.substring(i + 1)
            try { Pairing.decode(typo); fail("typo at $i accepted") } catch (_: IllegalArgumentException) { n++ }
        }
        assertEquals(32 * 31, n)
    }

    @Test fun fingerprintStableAndShort() {
        val k = key(1)
        assertEquals(Pairing.fingerprint(k.bytes), Pairing.fingerprint(k.bytes.copyOf()))
        assertTrue(Pairing.fingerprint(k.bytes).matches(Regex("[0-9A-F]{4}-[0-9A-F]{4}")))
        assertEquals(1000, (1..1000).map { Pairing.fingerprint(key(1).bytes) }.toSet().size)
        assertEquals(16, Pairing.newKey(SecureRandom()).size)
        assertFalse(Pairing.newKey().contentEquals(Pairing.newKey()))
    }

    @Test fun qrDecodesBackToTheSameKey() {
        for (kid in listOf(0, 1, 9, 15)) {
            val k = key(kid)
            val code = Pairing.encode(k)
            val rows = Pairing.qr(code)
            assertEquals(29 + 4, rows.size)                                   // version 3 (29x29) + 2-module quiet zone
            assertTrue(rows.all { it.size == rows.size })
            val scale = 4; val w = rows.size * scale
            val px = IntArray(w * w) { i -> if (rows[i / w / scale][i % w / scale]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
            val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, w, px))),
                mapOf(DecodeHintType.PURE_BARCODE to true))
            assertEquals(code, read.text)
            assertTrue(k.same(Pairing.decode(read.text)))
        }
    }

    @Test fun joinedPhoneHearsTheShowingPhone() {
        val shown = TeamKeys.Key(4, Pairing.newKey())
        val joined = Pairing.decode(Pairing.encode(shown))
        val a = SecureLink(shown.bytes, 0x0A0A0A0A, kid = shown.kid)
        val b = SecureLink(joined.bytes, 0x0B0B0B0B, kid = joined.kid)
        val inner = ReliableCtrl.make(9, ReliableCtrl.ACK_BYTE)
        assertArrayEquals(inner, b.admit(a.seal(inner))!!.frame)
        assertArrayEquals(inner, a.admit(b.seal(inner))!!.frame)
    }
}
