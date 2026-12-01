package com.nullpointers.itantra

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Kotlin port of p0/secure.py: authenticated frames (#13). With a team key set, every frame class (text,
 * phrase, delivery ACK/NACK, and so everything a relay envelope carries) goes out in one SEC wrapper:
 *
 *   ver 0|lang 13|prio · seq · plen(2) · sv:4|kid:4 · node id(4) · counter(4)        ← AAD, readable keyless
 *   AES-128-GCM(inner frame minus its CRC), nonce = 8 zero bytes + counter · tag (first TAG bytes) · CRC-16
 *
 * +21 B per frame. prio/seq stay in the clear for ReliableSender and the relay; the normal CRC stays, so
 * firmware/lora-bridge carries SEC frames unchanged. Keys: HKDF-SHA256 from the team key, one send key per
 * node id. Every member can derive every send key, so a valid tag means "a team member sent this", not which
 * phone. Byte-identical to the Python reference via testvectors_sec.json.
 */
object Secure {
    const val SEC_LANG = 13
    const val SV = 1
    /** GCM tag bytes on the wire. 8 vs 16 is still an open question on #13: change it here and in p0/secure.py. */
    const val TAG = 8
    const val HDR = 13
    const val OVERHEAD = HDR + TAG
    const val MAX_CTR = 0xFFFFFFFFL
    const val WINDOW = 64
    private const val MIN_LEN = HDR + 4 + TAG + 2
    private val SALT = "itantra/sec/v1".toByteArray()
    private val INFO_SEND = "itantra/sec/v1/send".toByteArray()

    // drop reasons, same strings as p0/secure.py
    const val DOWNGRADE = "downgrade"; const val MALFORMED = "malformed"; const val UNKNOWN = "unknown"
    const val FORGED = "forged"; const val ORIGIN = "origin"; const val ENVELOPE = "envelope"
    const val SELF = "self"; const val REPLAY = "replay"

    class Reject(val reason: String, msg: String = reason) : IllegalArgumentException(msg)

    fun isSec(b: ByteArray) = b.size >= 6 && ((b[0].toInt() shr 2) and 0xF) == SEC_LANG

    /** RFC 5869 with HMAC-SHA256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
        val prk = hmac(salt, ikm)
        var t = ByteArray(0); var okm = ByteArray(0); var i = 1
        while (okm.size < len) { t = hmac(prk, t + info + byteArrayOf(i++.toByte())); okm += t }
        return okm.copyOf(len)
    }

    /** Send keys of one team key, cached per node id (bounded: forged frames carry made-up node ids). */
    class Keys(teamKey: ByteArray, val kid: Int = 0) {
        private val ikm = teamKey.copyOf()
        private val cache = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ByteArray>?) = size > CACHE
        }

        init { require(teamKey.isNotEmpty()) { "empty team key" }; require(kid in 0..15) { "bad key id" } }

        @Synchronized fun sendKey(node: Long): ByteArray = cache.getOrPut(node) { hkdf(ikm, SALT, INFO_SEND + u32(node), 16) }

        companion object { const val CACHE = 64 }
    }

    private fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun u32(b: ByteArray, off: Int) = (0..3).fold(0L) { a, i -> (a shl 8) or (b[off + i].toLong() and 0xFF) }
    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
    private fun crcOf(f: ByteArray) = u16(f, f.size - 2)
    private fun withCrc(body: ByteArray) = Frame.crc16(body).let { body + byteArrayOf((it ushr 8).toByte(), it.toByte()) }
    private fun nonce(ctr: Long) = ByteArray(8) + u32(ctr)

    /** AES-128-GCM encrypt: ciphertext || full 16 B tag. */
    private fun gcm(key: ByteArray, nonce: ByteArray, aad: ByteArray, pt: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(pt)
        }

    /** inner frame (with its CRC) → SEC frame. The caller guarantees (node, ctr) is never reused under one team key. */
    fun seal(keys: Keys, node: Long, ctr: Long, inner: ByteArray): ByteArray {
        require(node in 0..MAX_CTR && ctr in 0..MAX_CTR) { "bad node id / counter" }
        require(inner.size >= 6 && Frame.crc16(inner, inner.size - 2) == crcOf(inner)) { "inner frame is not a valid frame" }
        val lang = (inner[0].toInt() shr 2) and 0xF
        require(lang != SEC_LANG && lang != RelayEnvelope.RELAY_LANG) { "seal the inner frame, then envelope it" }
        val pt = inner.copyOf(inner.size - 2)
        val plen = 1 + 4 + 4 + pt.size + TAG
        val hdr = byteArrayOf(((SEC_LANG shl 2) or (inner[0].toInt() and 3)).toByte(), inner[1],
            (plen ushr 8).toByte(), plen.toByte(), ((SV shl 4) or keys.kid).toByte()) + u32(node) + u32(ctr)
        return withCrc(hdr + gcm(keys.sendKey(node), nonce(ctr), hdr, pt).copyOf(pt.size + TAG))
    }

    data class Opened(val inner: ByteArray, val node: Long, val ctr: Long)

    /** SEC frame → inner frame (CRC re-added), node, counter. Throws [Reject]. No replay check: see [SecureLink]. */
    fun unseal(keys: Keys, b: ByteArray): Opened {
        if (!isSec(b) || b.size < MIN_LEN) throw Reject(MALFORMED, "short or not SEC")
        if (Frame.crc16(b, b.size - 2) != crcOf(b)) throw Reject(MALFORMED, "CRC mismatch")
        if (u16(b, 2) != b.size - 6) throw Reject(MALFORMED, "length mismatch")
        if ((b[0].toInt() and 0xFF) shr 6 != 0) throw Reject(UNKNOWN, "reserved ver bits set")
        val svkid = b[4].toInt() and 0xFF
        if (svkid shr 4 != SV) throw Reject(UNKNOWN, "unknown sv")
        if (svkid and 0xF != keys.kid) throw Reject(UNKNOWN, "unknown key id")
        val node = u32(b, 5); val ctr = u32(b, 9)
        val key = keys.sendKey(node)
        val ct = b.copyOfRange(HDR, b.size - 2 - TAG)
        // Short GCM tags are not portable across Android providers (AndroidKeyStore refuses < 96 bits), so decrypt
        // with CTR from counter block 2 (exactly what GCM does) and compare the first TAG bytes of the full tag.
        val pt = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(nonce(ctr) + byteArrayOf(0, 0, 0, 2)))
            doFinal(ct)
        }
        val tag = gcm(key, nonce(ctr), b.copyOf(HDR), pt).copyOfRange(ct.size, ct.size + TAG)
        if (!MessageDigest.isEqual(tag, b.copyOfRange(b.size - 2 - TAG, b.size - 2))) throw Reject(FORGED, "auth failed")
        // authentic from here on: these only catch a sender bug, never a forgery
        if ((pt[0].toInt() and 3) != (b[0].toInt() and 3) || pt[1] != b[1]) throw Reject(MALFORMED, "inner prio/seq differ from the header")
        val ilang = (pt[0].toInt() shr 2) and 0xF
        if (ilang == SEC_LANG || ilang == RelayEnvelope.RELAY_LANG || u16(pt, 2) != pt.size - 4) throw Reject(MALFORMED, "bad inner frame")
        return Opened(withCrc(pt), node, ctr)
    }
}

/**
 * Send counter (p0/secure.py Counter). [save] gets the first counter NOT yet reserved and must be durable before
 * any counter below it goes on the wire: a crash skips values, never reuses one (a reused GCM nonce leaks the key stream).
 */
class SecCounter(load: () -> Long?, private val save: (Long) -> Unit, private val block: Int = 64) {
    private var next = load() ?: 0L
    private var limit = next

    @Synchronized
    fun take(): Long {
        check(next <= Secure.MAX_CTR) { "send counter exhausted: needs a new team key" }
        if (next >= limit) { val l = minOf(next + block, Secure.MAX_CTR + 1); save(l); limit = l }   // save first: a failed save hands out nothing
        return next++
    }
}

/** Per node id: high-water mark + bitmap of the [Secure.WINDOW] counters at or below it. Mark persisted via [save]. */
class ReplayWindow(
    private val load: (Long) -> Long? = { null },
    private val save: (Long, Long) -> Unit = { _, _ -> },
    private val nodes: Int = 256,
) {
    private class St(var hwm: Long, var bits: Long)
    private val state = object : LinkedHashMap<Long, St>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, St>?) = size > nodes
    }

    @Synchronized
    fun accept(node: Long, ctr: Long): Boolean {
        // after a restart (or LRU eviction) everything at or below the stored mark counts as seen
        val s = state.getOrPut(node) { load(node)?.let { St(it, -1L) } ?: St(-1L, 0L) }
        if (ctr > s.hwm) {
            val shift = ctr - s.hwm
            s.bits = if (shift < Secure.WINDOW) (s.bits shl shift.toInt()) or 1L else 1L
            s.hwm = ctr
            save(node, ctr)
            return true
        }
        val gap = s.hwm - ctr
        if (gap >= Secure.WINDOW || (s.bits ushr gap.toInt()) and 1L != 0L) return false
        s.bits = s.bits or (1L shl gap.toInt())
        return true
    }
}

/**
 * One phone with a team key: [seal] everything it sends, [admit] everything it receives (RelayTransport does,
 * before dedup, relay or delivery). admit → null = dropped and counted in [drops]. Rx.unverified is only ever
 * true for a non-SEC frame let in by [allowLegacy]: show it marked, never ACK, relay or ALERT it.
 *
 * Key rotation: [seal] always uses the current key and kid. [previous] (the key this phone used before, another kid)
 * is still accepted on receive until [previousUntil] on [now]'s clock, so phones that haven't joined the new key yet
 * are heard; after that its frames drop as "unknown". Counters and the replay window are per node id, not per key.
 */
class SecureLink(
    teamKey: ByteArray,
    val node: Long,
    private val counter: SecCounter = SecCounter({ null }, {}),
    private val replay: ReplayWindow = ReplayWindow(),
    @Volatile var allowLegacy: Boolean = false,
    kid: Int = 0,
    previous: Pair<ByteArray, Int>? = null,
    private val previousUntil: Long = 0L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val keys = Secure.Keys(teamKey, kid)
    private val previous = previous?.let { (k, id) -> require(id != kid) { "previous key needs its own kid" }; Secure.Keys(k, id) }
    private val dropCount = HashMap<String, Int>()
    @Volatile var unverified = 0; private set

    data class Rx(val frame: ByteArray, val node: Long?, val unverified: Boolean)

    fun seal(inner: ByteArray): ByteArray = Secure.seal(keys, node, counter.take(), inner)

    fun drops(): Map<String, Int> = synchronized(dropCount) { HashMap(dropCount) }

    private fun drop(reason: String): Rx? { synchronized(dropCount) { dropCount[reason] = (dropCount[reason] ?: 0) + 1 }; return null }

    /** [env] = the relay envelope [b] arrived in, if any: its origin must be the sealed node id. */
    fun admit(b: ByteArray, env: ByteArray? = null): Rx? {
        if (!Secure.isSec(b)) {
            if (!allowLegacy) return drop(Secure.DOWNGRADE)   // plain, old VER_ENC, phrase, ctrl: all the same here
            synchronized(dropCount) { unverified++ }
            return Rx(b, null, true)
        }
        // byte 4 picks the key; it is in the AAD, so a relabelled kid fails the tag of the key it points at
        val prev = previous?.takeIf { (b[4].toInt() and 0xF) == it.kid && now() < previousUntil }
        val o = try { Secure.unseal(prev ?: keys, b) } catch (e: Secure.Reject) { return drop(e.reason) }
        if (o.node == node) return drop(Secure.SELF)        // our own frame reflected back at us
        if (env != null) {
            val origin = ((env[4].toInt() and 0xFF) shl 8) or (env[5].toInt() and 0xFF)
            if (origin.toLong() != (o.node and 0xFFFF)) return drop(Secure.ORIGIN)
            if ((env[0].toInt() and 3) != (b[0].toInt() and 3) || env[1] != b[1]) return drop(Secure.ENVELOPE)
        }
        if (!replay.accept(o.node, o.ctr)) return drop(Secure.REPLAY)
        return Rx(o.inner, o.node, false)
    }
}

/**
 * key=value file for SEC state (node id, reserved counter, per-node high-water marks). MainActivity keeps it in
 * noBackupFilesDir: an Auto Backup restore must never bring back an old counter. Writes are atomic (tmp + rename).
 */
class SecStore(private val file: File) {
    private val p = Properties().also { p ->
        // unreadable = empty: MainActivity then picks a new node id, so an unknown counter can never be reused
        try { if (file.exists()) file.inputStream().use { p.load(it) } } catch (e: Exception) { p.clear() }
    }

    @Synchronized fun get(k: String): Long? = p.getProperty(k)?.toLongOrNull()
    @Synchronized fun text(k: String): String? = p.getProperty(k)

    fun put(vararg kv: Pair<String, Long>) = write(kv.associate { (k, v) -> k to v.toString() })

    /** Sets every key of [kv] (null = remove it) in one atomic write. */
    @Synchronized
    fun write(kv: Map<String, String?>) {
        for ((k, v) in kv) if (v == null) p.remove(k) else p.setProperty(k, v)
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { p.store(it, null); it.fd.sync() }
        if (!tmp.renameTo(file)) throw IOException("could not replace $file")
    }
}
