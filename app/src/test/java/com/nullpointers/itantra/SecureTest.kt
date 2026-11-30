package com.nullpointers.itantra

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * Secure.kt vs the Python reference (testvectors_sec.json) + the #13 negative matrix. Every forged / replayed /
 * downgraded frame goes through RelayTransport with a SecureLink into a Phone harness that does what
 * MainActivity.onFrameBytes does (sender.onCtrl, phrase → ACK + speak, data → receiver ACK + speak), and the
 * test checks that nothing was ACKed, relayed, shown or spoken.
 */
class SecureTest {
    private val vc = VarnaCode(javaClass.getResourceAsStream("/codebooks.json")!!.readBytes().decodeToString())
    private val pb = Phrasebook(javaClass.getResourceAsStream("/phrasebook.json")!!.readBytes().decodeToString())
    private val v = JSONObject(javaClass.getResourceAsStream("/testvectors_sec.json")!!.readBytes().decodeToString())
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun fixCrc(b: ByteArray) = b.copyOf(b.size - 2).let { body -> Frame.crc16(body).let { body + byteArrayOf((it ushr 8).toByte(), it.toByte()) } }
    private fun flip(b: ByteArray, i: Int, mask: Int) = b.copyOf().also { it[i] = (it[i].toInt() xor mask).toByte() }

    private val KEY = ByteArray(16) { it.toByte() }

    // ---------------------------------------------------------------- format + vectors

    @Test fun hkdfRfc5869Case1() {
        val okm = Secure.hkdf(ByteArray(22) { 0x0b }, ByteArray(13) { it.toByte() }, ByteArray(10) { (0xf0 + it).toByte() }, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", hex(okm))
    }

    @Test fun sendKeysAndSealByteIdenticalToPython() {
        assertEquals(Secure.TAG, v.getInt("tag")); assertEquals(Secure.SV, v.getInt("sv"))
        val keys = Secure.Keys(unhex(v.getString("team_key")))
        val ks = v.getJSONArray("keys")
        for (i in 0 until ks.length()) ks.getJSONObject(i).let { assertEquals(it.getString("send_key"), hex(keys.sendKey(it.getLong("node")))) }
        val arr = v.getJSONArray("seal")
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val inner = unhex(o.getString("inner")); val name = o.getString("name")
            val sec = Secure.seal(keys, o.getLong("node"), o.getLong("ctr"), inner)
            assertEquals(name, o.getString("sec"), hex(sec))
            val op = Secure.unseal(keys, unhex(o.getString("sec")))
            assertArrayEquals(name, inner, op.inner); assertEquals(o.getLong("node"), op.node); assertEquals(o.getLong("ctr"), op.ctr)
            assertEquals(name, inner.size + 21, sec.size); assertEquals(Secure.OVERHEAD, 21)
            assertEquals(inner[0].toInt() and 3, sec[0].toInt() and 3); assertEquals(inner[1], sec[1])   // prio + seq readable keyless
            assertEquals(o.getString("env"), hex(RelayEnvelope.wrap(sec, (o.getLong("node") and 0xFFFF).toInt(), 3, 0)))
            assertTrue(Secure.isSec(sec)); assertFalse(Phrasebook.isPhraseFrame(sec)); assertNull(ReliableCtrl.parse(sec))
        }
    }

    @Test fun rejectVectorsDroppedForTheSameReason() {
        val key = unhex(v.getString("team_key"))
        val arr = v.getJSONArray("reject")
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val link = SecureLink(key, 1)
            val env = if (o.has("env")) unhex(o.getString("env")) else null
            assertNull(o.getString("name"), link.admit(unhex(o.getString("hex")), env))
            assertEquals(o.getString("name"), mapOf(o.getString("reason") to 1), link.drops())
        }
        val good = v.getJSONObject("reject_ok")
        val link = SecureLink(key, 1)
        val rx = link.admit(unhex(good.getString("hex")), unhex(good.getString("env")))!!
        assertEquals(good.getLong("node"), rx.node); assertFalse(rx.unverified)
        assertNull(link.admit(unhex(good.getString("hex")))); assertEquals(mapOf(Secure.REPLAY to 1), link.drops())
    }

    @Test fun replayTraceMatchesPython() {
        val w = ReplayWindow()
        val arr = v.getJSONArray("replay")
        for (i in 0 until arr.length()) {
            val step = arr.getJSONArray(i)
            assertEquals("step $i ctr ${step.getLong(0)}", step.getBoolean(1), w.accept(1, step.getLong(0)))
        }
        assertTrue(w.accept(2, 5)); assertTrue(w.accept(2, 4))   // node ids are independent
    }

    @Test fun everyByteTamperRejected() {
        val keys = Secure.Keys(KEY)
        for (inner in listOf(Frame.pack(vc, "नाव भेजो", "hi", Frame.ALERT, 9, prosody = 0x26), pb.pack(4, Frame.ALERT, 3, 5),
                             ReliableCtrl.make(9, ReliableCtrl.ACK_BYTE))) {
            val sec = Secure.seal(keys, 0x01020304, 42, inner)
            for (i in sec.indices) for (mask in listOf(0x01, 0x80)) {
                val bad = flip(sec, i, mask)
                try { Secure.unseal(keys, bad); fail("byte $i ^ $mask accepted") } catch (_: Secure.Reject) { }
                if (i < sec.size - 2) try { Secure.unseal(keys, fixCrc(bad)); fail("byte $i ^ $mask with fixed CRC accepted") } catch (_: Secure.Reject) { }
            }
        }
        try { Secure.seal(keys, 1, 1, RelayEnvelope.wrap(pb.pack(2), 1, 3, 0)); fail("sealed an envelope") } catch (_: IllegalArgumentException) { }
        try { Secure.Keys(ByteArray(0)); fail("empty key") } catch (_: IllegalArgumentException) { }
    }

    // ---------------------------------------------------------------- persisted counter + replay marks

    private fun tmp(): File = Files.createTempDirectory("sec").toFile().resolve("sec.properties")

    @Test fun counterReservesBlocksAndNeverReusesAfterRestart() {
        val f = tmp()
        val store = SecStore(f)
        val c = SecCounter({ store.get("ctr") }, { store.put("ctr" to it) }, block = 4)
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L), (1..5).map { c.take() })
        assertEquals(8L, SecStore(f).get("ctr"))                        // on disk before counter 4 went out
        val again = SecStore(f)                                          // crash + restart
        val c2 = SecCounter({ again.get("ctr") }, { again.put("ctr" to it) }, block = 4)
        assertEquals(8L, c2.take()); assertEquals(12L, SecStore(f).get("ctr"))
        val last = SecCounter({ Secure.MAX_CTR }, {})
        assertEquals(Secure.MAX_CTR, last.take())
        try { last.take(); fail("counter wrapped") } catch (_: IllegalStateException) { }
        var saved = false
        val failing = SecCounter({ null }, { throw java.io.IOException("disk full") })
        repeat(2) { try { failing.take(); fail("handed out a counter it could not reserve") } catch (_: java.io.IOException) { } }
        val ok = SecCounter({ null }, { saved = true }); ok.take(); assertTrue(saved)
        f.writeText("\\u12")                                             // unreadable file reads as empty → new node id upstream
        assertNull(SecStore(f).get("ctr"))
    }

    @Test fun replayMarkPersistsAcrossRestart() {
        val f = tmp()
        val store = SecStore(f)
        val w = ReplayWindow({ store.get("hwm.$it") }, { n, h -> store.put("hwm.$n" to h) })
        assertTrue(w.accept(7, 10)); assertTrue(w.accept(7, 12)); assertTrue(w.accept(7, 11))
        val s2 = SecStore(f)
        assertEquals(12L, s2.get("hwm.7"))
        val w2 = ReplayWindow({ s2.get("hwm.$it") }, { n, h -> s2.put("hwm.$n" to h) })
        assertFalse(w2.accept(7, 12)); assertFalse(w2.accept(7, 9)); assertTrue(w2.accept(7, 13))
        val w3 = ReplayWindow({ s2.get("hwm.$it") }, { n, h -> s2.put("hwm.$n" to h) }, nodes = 2)
        w3.accept(7, 20); w3.accept(8, 1); w3.accept(9, 1)              // 7 evicted from memory
        assertFalse(w3.accept(7, 19))                                    // reloads conservatively
    }

    // ---------------------------------------------------------------- policy + side effects

    /** MainActivity's receive path without Android. Everything it transmits is sealed, like MainActivity.tx. */
    private inner class Phone(val node: Long, key: ByteArray = KEY, allowLegacy: Boolean = false,
                              replay: ReplayWindow = ReplayWindow(), clock: () -> Long = { 0L }) {
        val link = SecureLink(key, node, replay = replay, allowLegacy = allowLegacy)
        val wire = ArrayList<ByteArray>()                // every byte put on a bearer: ACKs, NACKs, rebroadcasts
        val spoken = ArrayList<Pair<String, Int>>()      // bubble + audio: speak() is the only place either happens
        val legacy = ArrayList<ByteArray>()
        val tx = ReliableSender(now = clock)
        val rx = ReliableReceiver("hi")
        val relay = RelayTransport((node and 0xFFFF).toInt(), onFrame = ::onFrame, rng = Random(node), scheduler = null,
            onUnverified = { legacy += it })

        init {
            relay.attach(listOf(object : Transport {
                override fun start() {}; override fun stop() {}
                override fun send(frame: ByteArray): Int { wire += frame; return 1 }
            }))
            relay.rebroadcastNow = { wire += it }
            relay.link = link
        }

        fun send(f: ByteArray) { relay.send(link.seal(f)) }

        private fun onFrame(b: ByteArray) {
            if (tx.onCtrl(b)) return
            if (Phrasebook.isPhraseFrame(b)) {
                send(ReliableCtrl.make(b[1].toInt() and 0xFF, ReliableCtrl.ACK_BYTE))
                val d = pb.unpack(b); spoken += pb.render(d.idx, "hi", d.n) to d.prio
                return
            }
            val r = rx.ingest(b, vc)
            r.ctrl.forEach { send(it) }
            r.msg?.takeIf { it.prio != Frame.ACK }?.let { spoken += it.text to it.prio }
        }

        fun quiet() = wire.isEmpty() && spoken.isEmpty() && legacy.isEmpty() && relay.relayed == 0
        fun clear() { wire.clear(); spoken.clear() }
    }

    private fun other(node: Long = 0x00B0B0B0, key: ByteArray = KEY) = SecureLink(key, node)

    @Test fun verifiedPhraseSpokenAckedAndRelayed() {
        val a = other(0x0A0A0A0A); val b = Phone(0x0B0B0B0B)
        b.relay.onReceive(RelayEnvelope.wrap(a.seal(pb.pack(2, Frame.ALERT, 7)), 0x0A0A, 3, 0))
        assertEquals(listOf(pb.render(2, "hi") to Frame.ALERT), b.spoken)
        val mine = b.wire.map { RelayEnvelope.unwrap(it) }.filter { it.origin == 0x0B0B }
        assertEquals(1, mine.size); assertEquals(Pair(7, 0), ReliableCtrl.parse(a.admit(mine[0].inner)!!.frame))   // ACK went out sealed
        assertEquals(1, b.relay.relayed)
    }

    @Test fun forgedPhraseDropped() {
        for ((name, f, reason) in listOf(
            Triple("plain phrase", pb.pack(4, Frame.ALERT, 3, 50), Secure.DOWNGRADE),
            Triple("wrong key", other(key = "attacker-guess-1".toByteArray()).seal(pb.pack(4, Frame.ALERT, 3, 50)), Secure.FORGED),
            Triple("plain phrase in an envelope", RelayEnvelope.wrap(pb.pack(4, Frame.ALERT, 3, 50), 0x1234, 3, 0), Secure.DOWNGRADE),
        )) {
            val p = Phone(0x0C0C0C0C)
            p.relay.onReceive(f)
            assertTrue(name, p.quiet()); assertEquals(name, mapOf(reason to 1), p.link.drops())
        }
    }

    @Test fun forgedAckAndNackDropped() {
        for ((name, f, reason) in listOf(
            Triple("plain ACK", ReliableCtrl.make(5, ReliableCtrl.ACK_BYTE), Secure.DOWNGRADE),
            Triple("plain NACK", ReliableCtrl.make(5, ReliableCtrl.NACK_BYTE), Secure.DOWNGRADE),
            Triple("ACK, wrong key", other(key = "wrong".toByteArray()).seal(ReliableCtrl.make(5, ReliableCtrl.ACK_BYTE)), Secure.FORGED),
            Triple("NACK, wrong key", other(key = "wrong".toByteArray()).seal(ReliableCtrl.make(5, ReliableCtrl.NACK_BYTE)), Secure.FORGED),
        )) {
            val p = Phone(0x0D0D0D0D)
            p.tx.send(Frame.pack(vc, "मदद", "hi", Frame.NORMAL, 5)); p.tx.tick()
            p.relay.onReceive(f)
            assertEquals(name, "sent", p.tx.status(5)); assertTrue(name, p.tx.tick().isEmpty())   // no ACK, no NACK resend
            assertTrue(name, p.quiet()); assertEquals(name, mapOf(reason to 1), p.link.drops())
        }
        val p = Phone(0x0D0D0D0D)
        p.tx.send(Frame.pack(vc, "मदद", "hi", Frame.NORMAL, 5)); p.tx.tick()
        p.relay.onReceive(p.link.seal(ReliableCtrl.make(5, ReliableCtrl.ACK_BYTE)))   // our own sealed ACK reflected back
        assertEquals("sent", p.tx.status(5)); assertTrue(p.quiet()); assertEquals(mapOf(Secure.SELF to 1), p.link.drops())
    }

    @Test fun forgedRelayEnvelopeDropped() {
        val sealed = other(0x0A0A0A0A).seal(Frame.pack(vc, "पानी बढ़ रहा है", "hi", Frame.ALERT, 2))
        for ((name, env, reason) in listOf(
            Triple("origin != sealed node id", RelayEnvelope.wrap(sealed, 0x0B0B, 3, 0), Secure.ORIGIN),
            Triple("envelope prio flipped", fixCrc(flip(RelayEnvelope.wrap(sealed, 0x0A0A, 3, 0), 0, 0x01)), Secure.ENVELOPE),
            Triple("plain inner", RelayEnvelope.wrap(Frame.pack(vc, "x", "hi", Frame.ALERT, 2), 0x0A0A, 3, 0), Secure.DOWNGRADE),
            Triple("sealed inner, wrong key", RelayEnvelope.wrap(other(0x0A0A0A0A, "wrong".toByteArray()).seal(pb.pack(2)), 0x0A0A, 3, 0), Secure.FORGED),
        )) {
            val p = Phone(0x0E0E0E0E)
            p.relay.onReceive(env)
            assertTrue(name, p.quiet()); assertEquals(name, 0, p.relay.dropped); assertEquals(name, mapOf(reason to 1), p.link.drops())
        }
    }

    @Test fun replayDropped() {
        val a = other(0x0A0A0A0A)
        val f = a.seal(pb.pack(2, Frame.ALERT, 9))
        val p = Phone(0x0E0E0E0E)
        p.relay.onReceive(f)
        assertEquals(1, p.spoken.size); assertEquals(1, p.wire.size)              // first copy: spoken + ACKed
        p.clear()
        p.relay.onReceive(f); p.relay.onReceive(RelayEnvelope.wrap(f, 0x0A0A, 3, 0))
        assertTrue(p.quiet()); assertEquals(mapOf(Secure.REPLAY to 2), p.link.drops())
        val f2 = tmp(); val st = SecStore(f2)
        fun window(s: SecStore) = ReplayWindow({ s.get("hwm.$it") }, { n, h -> s.put("hwm.$n" to h) })
        val p1 = Phone(0x0F0F0F0F, replay = window(st)); p1.relay.onReceive(f)
        assertEquals(1, p1.spoken.size)
        val p2 = Phone(0x0F0F0F0F, allowLegacy = true, replay = window(SecStore(f2)))   // the same phone after a restart
        p2.relay.onReceive(f)
        assertTrue(p2.quiet()); assertEquals(mapOf(Secure.REPLAY to 1), p2.link.drops())
        val old = a.seal(pb.pack(3, Frame.NORMAL, 10))
        repeat(Secure.WINDOW) { p.relay.onReceive(a.seal(ReliableCtrl.make(1, ReliableCtrl.ACK_BYTE))) }
        p.clear(); p.relay.onReceive(old)
        assertTrue(p.quiet()); assertEquals(3, p.link.drops()[Secure.REPLAY])     // never heard, but older than the window
    }

    @Test fun tamperedHeaderPrioTagDropped() {
        val f = other(0x0A0A0A0A).seal(Frame.pack(vc, "ठीक है", "hi", Frame.NORMAL, 4))
        for ((i, mask, reason) in listOf(Triple(0, 0x01, Secure.FORGED), Triple(1, 0x01, Secure.FORGED), Triple(2, 0x01, Secure.MALFORMED),
                                         Triple(4, 0x10, Secure.UNKNOWN), Triple(0, 0x80, Secure.UNKNOWN), Triple(f.size - 3, 0x01, Secure.FORGED))) {
            val p = Phone(0x0E0E0E0E)
            p.relay.onReceive(fixCrc(flip(f, i, mask)))
            assertTrue("byte $i", p.quiet()); assertEquals("byte $i", mapOf(reason to 1), p.link.drops())
        }
    }

    @Test fun downgradeDroppedUnlessLegacyOptIn() {
        val oldEnc = Frame.pack(vc, "गुप्त", "hi", Frame.ALERT, 8, key = KEY)   // VER_ENC with the very same team key
        val plain = Frame.pack(vc, "भागो", "hi", Frame.ALERT, 8)
        for (f in listOf(oldEnc, plain, RelayEnvelope.wrap(plain, 0x1111, 3, 0))) {
            val p = Phone(0x0E0E0E0E)
            p.relay.onReceive(f)
            assertTrue(p.quiet()); assertEquals(mapOf(Secure.DOWNGRADE to 1), p.link.drops())
        }
        val p = Phone(0x0E0E0E0E, allowLegacy = true)
        p.relay.onReceive(RelayEnvelope.wrap(plain, 0x1111, 3, 0)); p.relay.onReceive(oldEnc)
        assertEquals(listOf(hex(plain), hex(oldEnc)), p.legacy.map { hex(it) }); assertEquals(2, p.link.unverified)
        assertTrue(p.spoken.isEmpty() && p.wire.isEmpty()); assertEquals(0, p.relay.relayed)   // never ACKed or relayed
        p.relay.onReceive(other(key = "wrong".toByteArray()).seal(plain))
        assertEquals(2, p.legacy.size); assertEquals(mapOf(Secure.FORGED to 1), p.link.drops())   // opt-in never rescues a bad SEC frame
    }

    @Test fun twoHopEndToEndRetransmitIsResealedNotReplayed() {
        var clock = 0L
        val names = listOf("A", "B", "C")
        val ph = names.mapIndexed { i, n -> n to Phone(0x0A000000L + 0x101L * (i + 1), clock = { clock }) }.toMap()
        val links = mapOf("A" to listOf("B"), "B" to listOf("A", "C"), "C" to listOf("B"))
        val a = ph.getValue("A")
        a.tx.send(Frame.pack(vc, "एक", "hi", Frame.NORMAL, 1)); a.tx.send(Frame.pack(vc, "दो", "hi", Frame.ALERT, 2), Frame.ALERT)
        var dropFirst = true
        val counters = ArrayList<Long>()
        repeat(12) {
            for (f in a.tx.tick()) {
                val sec = a.link.seal(f)
                counters += ((sec[9].toLong() and 0xFF) shl 24) or ((sec[10].toLong() and 0xFF) shl 16) or ((sec[11].toLong() and 0xFF) shl 8) or (sec[12].toLong() and 0xFF)
                val before = a.wire.size
                a.relay.send(sec)
                if (dropFirst && (f[1].toInt() and 0xFF) == 1) { dropFirst = false; while (a.wire.size > before) a.wire.removeAt(a.wire.size - 1) }
            }
            repeat(10) {
                for (n in names) {
                    val out = ArrayList(ph.getValue(n).wire); ph.getValue(n).wire.clear()
                    for (env in out) for (d in links.getValue(n)) ph.getValue(d).relay.onReceive(env)
                }
            }
            clock += 500
        }
        assertEquals(listOf("एक", "दो"), ph.getValue("C").spoken.map { it.first }.sorted())
        assertEquals("acked", a.tx.status(1)); assertEquals("acked", a.tx.status(2))
        assertTrue("fresh counter per transmission: $counters", counters.size >= 3 && counters.toSet().size == counters.size)
        for (p in ph.values) { assertNull(p.link.drops()[Secure.FORGED]); assertNull(p.link.drops()[Secure.DOWNGRADE]) }
    }
}
