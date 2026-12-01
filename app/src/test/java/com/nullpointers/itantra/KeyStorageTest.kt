package com.nullpointers.itantra

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Team key at rest (#13): TeamKeys with a fake KeyWrap standing in for AndroidKeyStore. */
class KeyStorageTest {
    /** One "phone's keystore": AES-GCM under a key only this object holds. [broken] = the keystore throws. */
    class FakeWrap(var broken: Boolean = false) : KeyWrap {
        private val k = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
        var wraps = 0
        override fun wrap(plain: ByteArray, aad: ByteArray): ByteArray {
            if (broken) throw java.security.KeyStoreException("keystore unavailable")
            wraps++
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            return iv + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv)); updateAAD(aad); doFinal(plain) }
        }
        override fun unwrap(blob: ByteArray, aad: ByteArray): ByteArray {
            if (broken) throw java.security.KeyStoreException("keystore unavailable")
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 0, 12)); updateAAD(aad); doFinal(blob, 12, blob.size - 12)
            }
        }
    }

    private fun tmp(): File = Files.createTempDirectory("tk").toFile().resolve("teamkey.properties")
    /** MainActivity.keyFrom: what every older build derives from the passphrase. */
    private fun keyFrom(p: String): ByteArray? =
        if (p.isBlank()) null else java.security.MessageDigest.getInstance("SHA-256").digest(p.trim().toByteArray()).copyOf(16)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun storedWrappedNeverPlain() {
        val f = tmp(); val w = FakeWrap()
        val k = TeamKeys.Key(3, ByteArray(16) { (it * 7).toByte() })
        TeamKeys(f, w).set(k)
        assertTrue(k.same(TeamKeys(f, w).load().current))                      // survives a restart
        val disk = f.readText()
        for (enc in listOf(hex(k.bytes), Base64.getEncoder().encodeToString(k.bytes), String(k.bytes, Charsets.ISO_8859_1)))
            assertFalse("key bytes on disk", disk.contains(enc))
        TeamKeys(f, w).clear()
        val st = TeamKeys(f, w).load(); assertNull(st.current); assertFalse(st.unreadable)
    }

    @Test fun migratesOldPassphraseOnceWithoutLosingIt() {
        val f = tmp(); val w = FakeWrap()
        var pref: String? = "  flood team 7 "
        val st = TeamKeys(f, w).migrate(pref, ::keyFrom) { pref = null }
        assertNull("passphrase forgotten only after the wrapped key read back", pref)
        assertEquals(0, st.current!!.kid); assertArrayEquals(keyFrom("flood team 7"), st.current!!.bytes)
        assertTrue(st.current!!.same(TeamKeys(f, w).migrate(pref, ::keyFrom) { fail("nothing left to forget") }.current))
        // an old phone still on the passphrase and a migrated one hear each other
        val old = SecureLink(keyFrom("flood team 7")!!, 0x0A0A0A0A)
        val new = SecureLink(TeamKeys(f, w).load().current!!.bytes, 0x0B0B0B0B)
        assertNotNull(new.admit(old.seal(ReliableCtrl.make(4, ReliableCtrl.ACK_BYTE))))
        assertNotNull(old.admit(new.seal(ReliableCtrl.make(4, ReliableCtrl.ACK_BYTE))))
    }

    @Test fun brokenKeystoreKeepsThePassphraseAndTheKey() {
        val f = tmp(); val w = FakeWrap(broken = true)
        var pref: String? = "flood team 7"
        val st = TeamKeys(f, w).migrate(pref, ::keyFrom) { pref = null }
        assertEquals("flood team 7", pref)                                      // nothing forgotten
        assertArrayEquals(keyFrom("flood team 7"), st.current!!.bytes)         // this run still keyed
        assertFalse(f.exists() && f.readText().contains("cur.key"))
        try { TeamKeys(f, w).set(TeamKeys.Key(1, ByteArray(16))); fail("set reported success") } catch (_: Exception) { }
        w.broken = false                                                       // next start, keystore back
        val st2 = TeamKeys(f, w).migrate(pref, ::keyFrom) { pref = null }
        assertNull(pref); assertArrayEquals(keyFrom("flood team 7"), st2.current!!.bytes)
    }

    @Test fun crashBetweenStoreAndForget() {
        val f = tmp(); val w = FakeWrap()
        val k = TeamKeys.Key(0, keyFrom("flood team 7")!!)
        TeamKeys(f, w).set(k)                                                  // stored, then the app died
        var pref: String? = "flood team 7"
        val st = TeamKeys(f, w).migrate(pref, ::keyFrom) { pref = null }
        assertNull(pref); assertTrue(k.same(st.current)); assertEquals(1, w.wraps)   // not wrapped twice
        var blank: String? = "   "
        val st2 = TeamKeys(tmp(), w).migrate(blank, ::keyFrom) { blank = null }
        assertNull(blank); assertNull(st2.current); assertFalse(st2.unreadable)   // old open mode stays open mode
    }

    @Test fun otherPhoneOrTamperedFileIsUnreadableNotOpenMode() {
        val f = tmp(); val w = FakeWrap()
        TeamKeys(f, w).set(TeamKeys.Key(2, ByteArray(16) { 9 }))
        val copy = tmp(); f.copyTo(copy)
        assertTrue(TeamKeys(copy, FakeWrap()).load().unreadable)               // copied to a phone with another keystore
        val edited = tmp(); edited.writeText(f.readText().replace("cur.kid=2", "cur.kid=3"))
        assertTrue(TeamKeys(edited, w).load().unreadable)                      // kid is bound to the blob
        val flipped = tmp()
        flipped.writeText(f.readLines().joinToString("\n") { l ->
            if (!l.startsWith("cur.key=")) l else "cur.key=" + Base64.getEncoder().encodeToString(
                Base64.getDecoder().decode(l.removePrefix("cur.key=").replace("\\", "")).also { it[20] = (it[20].toInt() xor 1).toByte() })
        })
        assertTrue(TeamKeys(flipped, w).load().unreadable)
        assertTrue(TeamKeys(f, FakeWrap(broken = true)).load().unreadable)
        // a passphrase left over from an old build still takes over an unreadable store
        var pref: String? = "flood team 7"
        val st = TeamKeys(copy, FakeWrap()).migrate(pref, ::keyFrom) { pref = null }
        assertNull(pref); assertFalse(st.unreadable); assertArrayEquals(keyFrom("flood team 7"), st.current!!.bytes)
    }

    @Test fun keyShapeChecked() {
        for (bad in listOf({ TeamKeys.Key(16, ByteArray(16)) }, { TeamKeys.Key(-1, ByteArray(16)) }, { TeamKeys.Key(0, ByteArray(15)) }))
            try { bad(); fail("accepted") } catch (_: IllegalArgumentException) { }
    }
}
