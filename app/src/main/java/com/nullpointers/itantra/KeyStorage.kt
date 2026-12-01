package com.nullpointers.itantra

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals a small secret at rest. [KeystoreWrap] on a phone, a fake in JVM tests. [aad] binds a blob to what it holds. */
interface KeyWrap {
    fun wrap(plain: ByteArray, aad: ByteArray): ByteArray
    /** Throws if this phone can't open [blob]: another phone's file, a wiped keystore, a tampered blob or [aad]. */
    fun unwrap(blob: ByteArray, aad: ByteArray): ByteArray
}

/**
 * AES-256-GCM key generated inside AndroidKeyStore (TEE-backed on most phones); its bytes never reach the app.
 * Blob = version(1) · IV(12, picked by the keystore) · ciphertext · tag(16). No user-auth binding on purpose: the app
 * has to send while the screen is off. So this protects the team key in files, backups and copies of app data, not
 * on an unlocked or rooted phone that is running the app.
 */
class KeystoreWrap(private val alias: String = ALIAS) : KeyWrap {
    private fun existing(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as? SecretKey

    private fun create(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        generateKey()
    }

    override fun wrap(plain: ByteArray, aad: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, existing() ?: create())
        updateAAD(aad)
        val ct = doFinal(plain)
        byteArrayOf(V) + iv + ct
    }

    override fun unwrap(blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < 1 + 12 + 16 || blob[0] != V) throw GeneralSecurityException("unknown key blob")
        val k = existing() ?: throw GeneralSecurityException("no wrapping key on this phone")   // never create one here
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 1, 12))
            updateAAD(aad)
            doFinal(blob, 13, blob.size - 13)
        }
    }

    companion object {
        const val ALIAS = "itantra.teamkey.v1"
        private const val V: Byte = 1
    }
}

/**
 * The team key at rest (#13): its own key=value file in noBackupFilesDir, next to sec.properties, so Auto Backup and
 * device transfer never carry it. Key bytes only reach the disk wrapped by [wrap]; the blob's AAD names its kid, so an
 * edited kid in the file makes the key unreadable instead of reusing it under another id.
 *
 * Rotation: storing a key with another kid keeps the old one as [State.previous] for [grace] ms (SecureLink still
 * accepts it on receive, never sends with it). After that [load] deletes it from the file. A new key with the same
 * kid replaces the current one outright: two keys can't share a kid on the wire.
 */
class TeamKeys(
    file: File,
    private val wrap: KeyWrap,
    private val now: () -> Long = System::currentTimeMillis,
    val grace: Long = GRACE_MS,
) {
    class Key(val kid: Int, val bytes: ByteArray) {
        init { require(kid in 0..15) { "bad key id" }; require(bytes.size == SIZE) { "team key must be $SIZE bytes" } }
        fun same(o: Key?) = o != null && o.kid == kid && o.bytes.contentEquals(bytes)
    }

    /** [unreadable] = a key is stored but this phone can't open it: the app must fail closed, never drop to open mode. */
    class State(val current: Key?, val unreadable: Boolean = false, val previous: Key? = null, val previousUntil: Long = 0L)

    private val store = SecStore(file)

    private fun aad(kid: Int) = "itantra/teamkey/v1/kid=$kid".toByteArray()
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    private fun read(slot: String): Key? {
        val blob = store.text("$slot.key") ?: return null
        val kid = store.get("$slot.kid")?.toInt() ?: throw GeneralSecurityException("no kid")
        return Key(kid, wrap.unwrap(Base64.getDecoder().decode(blob), aad(kid)))
    }

    private fun slot(name: String, k: Key?) =
        mapOf("$name.kid" to k?.kid?.toString(), "$name.key" to k?.let { b64(wrap.wrap(it.bytes, aad(it.kid))) })

    fun load(): State {
        val cur = try { read(CUR) } catch (e: Exception) { return State(null, unreadable = true) }
        val until = store.get(UNTIL) ?: 0L
        val prev = try { read(PREV) } catch (e: Exception) { null }   // an unreadable old key is just gone
        if (prev == null || cur == null || now() >= until || prev.kid == cur.kid) {
            if (store.text("$PREV.key") != null) try { dropPrevious() } catch (e: Exception) { }
            return State(cur)
        }
        return State(cur, previous = prev, previousUntil = until)
    }

    /**
     * Wraps and stores [k], then reads it back: a key that can't be read back is never reported as saved. The key it
     * replaces stays accepted for [grace] if its kid differs. Storing the current key again changes nothing.
     */
    fun set(k: Key) {
        val st = load()
        val cur = st.current
        if (k.same(cur)) return
        // same kid: replaced outright, an older key still in its window stays (load() keeps kids apart)
        val keep = if (cur != null && cur.kid != k.kid) slot(PREV, cur) + (UNTIL to (now() + grace).toString()) else emptyMap()
        store.write(slot(CUR, k) + keep)
        if (!k.same(load().current)) throw GeneralSecurityException("team key did not read back")
    }

    /** Stop accepting the old key now (a phone that had it was lost, or everyone has moved). */
    fun dropPrevious() = store.write(slot(PREV, null) + (UNTIL to null))

    fun clear() = store.write(slot(CUR, null) + slot(PREV, null) + (UNTIL to null))

    /** kid for a brand-new key: the one after the current kid, skipping the kid still in its grace window. */
    fun nextKid(st: State = load()): Int {
        val c = st.current?.kid ?: return 1                 // 0 stays what a passphrase gives
        val n = (c + 1) and 0xF
        return if (n == st.previous?.kid) (n + 1) and 0xF else n
    }

    /**
     * One-time move of the passphrase that older builds kept in plain SharedPreferences ([legacyPass]). The derived key
     * (kid 0, what every older phone uses) is wrapped and read back first; only then is [forget] called. If the keystore
     * fails, the passphrase stays where it was and the returned state still carries the key, so nothing is lost and
     * the next start tries again. A key already in the store wins (the last run stored it, then died before forget).
     */
    fun migrate(legacyPass: String?, derive: (String) -> ByteArray?, forget: () -> Unit): State {
        if (legacyPass == null) return load()
        val stored = load()
        if (stored.current != null) { forget(); return stored }
        val k = derive(legacyPass)?.let { Key(0, it) }
        if (k == null) { forget(); return stored }                    // blank passphrase = open mode, nothing to move
        return try { set(k); forget(); State(k) } catch (e: Exception) { State(k) }
    }

    companion object {
        const val SIZE = 16
        /** How long the old key is still heard after a rotation: a day of meeting the team to re-pair. */
        const val GRACE_MS = 24 * 3600 * 1000L
        private const val CUR = "cur"
        private const val PREV = "prev"
        private const val UNTIL = "prev.until"
    }
}
