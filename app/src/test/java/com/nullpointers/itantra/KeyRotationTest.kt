package com.nullpointers.itantra

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** kid rotation (#13): a new key takes the next kid, the old kid is heard for a grace window, then dropped. */
class KeyRotationTest {
    private val A = ByteArray(16) { 0x11 }
    private val B = ByteArray(16) { 0x22 }
    private val C = ByteArray(16) { 0x33 }
    private val ack = ReliableCtrl.make(4, ReliableCtrl.ACK_BYTE)
    private var t = 1_000L
    private fun tmp(): File = Files.createTempDirectory("rot").toFile().resolve("teamkey.properties")
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun kidOf(sec: ByteArray) = sec[4].toInt() and 0xF

    @Test fun kidVectorMatchesPython() {
        val v = JSONObject(javaClass.getResourceAsStream("/testvectors_sec.json")!!.readBytes().decodeToString())
        val x = v.getJSONObject("seal_kid")
        val keys = Secure.Keys(unhex(v.getString("team_key")), x.getInt("kid"))
        val sec = unhex(x.getString("sec"))
        assertArrayEquals(sec, Secure.seal(keys, x.getLong("node"), x.getLong("ctr"), unhex(x.getString("inner"))))
        assertEquals(5, kidOf(sec))
        assertArrayEquals(unhex(x.getString("inner")), Secure.unseal(keys, sec).inner)
        try { Secure.unseal(Secure.Keys(unhex(v.getString("team_key"))), sec); fail("kid 0 opened a kid 5 frame") }
        catch (e: Secure.Reject) { assertEquals(Secure.UNKNOWN, e.reason) }
    }

    @Test fun oldKidHeardDuringGraceThenDropped() {
        val straggler = SecureLink(A, 0x0A0A0A0A, kid = 0)                     // hasn't joined the new key yet
        val moved = SecureLink(B, 0x0B0B0B0B, kid = 1)
        val me = SecureLink(B, 0x0C0C0C0C, kid = 1, previous = A to 0, previousUntil = 5_000L, now = { t })
        assertNotNull(me.admit(straggler.seal(ack)))
        assertNotNull(me.admit(moved.seal(ack)))
        assertEquals(1, kidOf(me.seal(ack)))                                    // never sends with the old key
        assertNull(straggler.admit(me.seal(ack)))                               // and the straggler can't hear us
        assertEquals(mapOf(Secure.UNKNOWN to 1), straggler.drops())
        t = 4_999L; assertNotNull(me.admit(straggler.seal(ack)))
        t = 5_000L; assertNull(me.admit(straggler.seal(ack)))                   // window over: unknown kid
        assertEquals(mapOf(Secure.UNKNOWN to 1), me.drops())
        assertNotNull(me.admit(moved.seal(ack)))
    }

    @Test fun kidAndKeyMustMatch() {
        val me = SecureLink(B, 0x0C0C0C0C, kid = 1, previous = A to 0, previousUntil = Long.MAX_VALUE, now = { t })
        assertNull(me.admit(SecureLink(A, 0x0D0D0D0D, kid = 1).seal(ack)))     // old key labelled with the new kid
        assertNull(me.admit(SecureLink(B, 0x0E0E0E0E, kid = 0).seal(ack)))     // new key labelled with the old kid
        assertNull(me.admit(SecureLink(C, 0x0F0F0F0F, kid = 2).seal(ack)))     // a kid we never had
        assertEquals(mapOf(Secure.FORGED to 2, Secure.UNKNOWN to 1), me.drops())
        try { SecureLink(B, 1, kid = 1, previous = A to 1); fail("two keys on one kid") } catch (_: IllegalArgumentException) { }
    }

    @Test fun replayWindowSpansKeys() {
        // counters are per node id across keys: the same (node, counter) under the new kid is still a replay
        val n = 0x0A0A0A0AL
        val before = SecureLink(A, n, SecCounter({ 7L }, {}), kid = 0)
        val after = SecureLink(B, n, SecCounter({ 7L }, {}), kid = 1)
        val me = SecureLink(B, 0x0C0C0C0C, kid = 1, previous = A to 0, previousUntil = Long.MAX_VALUE, now = { t })
        assertNotNull(me.admit(before.seal(ack)))
        assertNull(me.admit(after.seal(ack)))
        assertEquals(mapOf(Secure.REPLAY to 1), me.drops())
    }

    @Test fun storeKeepsPreviousForGraceAcrossRestart() {
        val f = tmp(); val w = KeyStorageTest.FakeWrap()
        fun store() = TeamKeys(f, w, now = { t }, grace = 10_000L)
        store().set(TeamKeys.Key(0, A))                                         // passphrase key
        assertEquals(1, store().nextKid())
        store().set(TeamKeys.Key(store().nextKid(), B))                         // "new key"
        val st = store().load()
        assertTrue(st.current!!.same(TeamKeys.Key(1, B))); assertTrue(st.previous!!.same(TeamKeys.Key(0, A)))
        assertEquals(11_000L, st.previousUntil)
        t = 5_000L; store().set(TeamKeys.Key(1, B))                             // same key again: window unchanged
        assertEquals(11_000L, store().load().previousUntil)
        store().set(TeamKeys.Key(1, C))                                         // same kid, new bytes: replaced, old key kept
        store().load().let { assertTrue(it.current!!.same(TeamKeys.Key(1, C))); assertTrue(it.previous!!.same(TeamKeys.Key(0, A))) }
        assertEquals(2, store().nextKid())
        t = 10_999L; assertNotNull(store().load().previous)
        t = 11_000L; assertNull(store().load().previous)
        assertFalse("expired key deleted from the file", f.readText().contains("prev.key"))
        assertTrue(store().load().current!!.same(TeamKeys.Key(1, C)))
    }

    @Test fun nextKidWrapsAndSkipsTheKidInGrace() {
        val f = tmp(); val w = KeyStorageTest.FakeWrap()
        val s = TeamKeys(f, w, now = { t })
        assertEquals(1, s.nextKid())                                            // first random key
        s.set(TeamKeys.Key(0, A)); s.set(TeamKeys.Key(15, B))
        assertEquals(0, s.load().previous!!.kid)
        assertEquals(1, s.nextKid())                                            // 15 + 1 = 0 is still in its window
        s.set(TeamKeys.Key(1, C))
        assertEquals(15, s.load().previous!!.kid); assertEquals(2, s.nextKid())
        s.dropPrevious(); assertNull(s.load().previous); assertTrue(s.load().current!!.same(TeamKeys.Key(1, C)))
        s.set(TeamKeys.Key(2, A)); s.clear()
        s.load().let { assertNull(it.current); assertNull(it.previous); assertFalse(it.unreadable) }
    }

    @Test fun unreadableOldKeyIsJustDropped() {
        val f = tmp(); val w = KeyStorageTest.FakeWrap()
        TeamKeys(f, w, now = { t }).run { set(TeamKeys.Key(0, A)); set(TeamKeys.Key(1, B)) }
        f.writeText(f.readText().replace("prev.kid=0", "prev.kid=4"))           // AAD no longer matches
        val st = TeamKeys(f, w, now = { t }).load()
        assertFalse(st.unreadable); assertTrue(st.current!!.same(TeamKeys.Key(1, B))); assertNull(st.previous)
        assertFalse(f.readText().contains("prev.key"))
    }
}
