package com.nullpointers.itantra

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pairing string for a random team key (#13), shown as a QR code and pasted on the joining phone:
 *
 *   "ITANTRA:1:" + base32( kid(1) · team key(16) · check(3) )        = 42 characters
 *
 * check = SHA-256("itantra/pair/v1" · kid · key), first 3 bytes. It catches a mistyped or cut-off paste, not an
 * attacker: whoever can change the string can recompute it, and whoever can read it has the team key. Upper-case
 * base32 and ':' are all in the QR alphanumeric set, so the code stays small (version 3, 29x29 at level M).
 * The "1" is the format version; a phone refuses a newer one instead of guessing.
 */
object Pairing {
    const val PREFIX = "ITANTRA:"
    const val V = 1
    private const val CHECK = 3
    private const val CHARS = ((1 + TeamKeys.SIZE + CHECK) * 8 + 4) / 5     // 32
    private const val B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun newKey(rng: SecureRandom = SecureRandom()): ByteArray = ByteArray(TeamKeys.SIZE).also { rng.nextBytes(it) }

    private fun sha(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }
    private fun check(kid: Int, key: ByteArray) = sha("itantra/pair/v1".toByteArray(), byteArrayOf(kid.toByte()), key).copyOf(CHECK)

    fun encode(k: TeamKeys.Key): String {
        val body = byteArrayOf(k.kid.toByte()) + k.bytes
        return "$PREFIX$V:" + base32(body + check(k.kid, k.bytes))
    }

    /** Pasted text → key. Case, spaces and line breaks are ignored. Throws IllegalArgumentException with a reason. */
    fun decode(text: String): TeamKeys.Key {
        val s = text.filterNot { it.isWhitespace() }.uppercase()
        require(s.startsWith(PREFIX)) { "it doesn't start with $PREFIX" }
        val rest = s.removePrefix(PREFIX)
        val v = rest.substringBefore(':').toIntOrNull()
        require(v != null && rest.contains(':')) { "no format version" }
        require(v == V) { "format $v is from a newer iTantra, update this phone" }
        val body = rest.substringAfter(':')
        require(body.length == CHARS) { "wrong length (${body.length} of $CHARS characters), it may be cut off" }
        val raw = unbase32(body)
        val kid = raw[0].toInt() and 0xFF
        require(kid in 0..15) { "bad key id" }
        val key = raw.copyOfRange(1, 1 + TeamKeys.SIZE)
        require(MessageDigest.isEqual(check(kid, key), raw.copyOfRange(1 + TeamKeys.SIZE, raw.size))) { "check failed, it was mistyped or cut off" }
        return TeamKeys.Key(kid, key)
    }

    /**
     * Short key fingerprint to compare by eye across phones ("1A2B-3C4D"). For a guessable passphrase it helps an offline
     * guess no more than any captured SEC frame already does.
     */
    fun fingerprint(key: ByteArray): String =
        sha("itantra/fp/v1".toByteArray(), key).copyOf(4).joinToString("") { "%02X".format(it.toInt() and 0xFF) }.let { it.take(4) + "-" + it.drop(4) }

    /** QR modules for [text], quiet zone of 2 included; rows of dark = true. zxing core only (no camera, no Android). */
    fun qr(text: String): Array<BooleanArray> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2))
        return Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }

    fun base32(b: ByteArray): String {
        val out = StringBuilder()
        var buf = 0; var bits = 0
        for (x in b) {
            buf = (buf shl 8) or (x.toInt() and 0xFF); bits += 8
            while (bits >= 5) { out.append(B32[(buf ushr (bits - 5)) and 31]); bits -= 5 }
        }
        if (bits > 0) out.append(B32[(buf shl (5 - bits)) and 31])
        return out.toString()
    }

    fun unbase32(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var buf = 0; var bits = 0
        for (c in s) {
            val v = B32.indexOf(c)
            require(v >= 0) { "'$c' is not a pairing character" }
            buf = (buf shl 5) or v; bits += 5
            if (bits >= 8) { out.write((buf ushr (bits - 8)) and 0xFF); bits -= 8 }
        }
        return out.toByteArray()
    }
}
