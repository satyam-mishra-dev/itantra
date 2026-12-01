package com.nullpointers.itantra

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException

/** Inbound limits (#13): what NsdTransport / BtTransport run before a frame or a socket reaches the app. */
class RateLimitTest {
    private var clock = 0L
    private val now = { clock }

    @Test fun bucketBurstThenRateAndNoRefillBackwards() {
        val b = TokenBucket(perSec = 5.0, burst = 10.0, now = now)
        assertEquals(10, (1..50).count { b.take() })
        clock += 1000; assertEquals(5, (1..50).count { b.take() })
        clock += 200; assertEquals(1, (1..50).count { b.take() })
        clock -= 100_000; assertEquals(0, (1..50).count { b.take() })           // clock went back: nothing minted
        clock += 3_600_000; assertEquals(10, (1..50).count { b.take() })        // a long idle refills to burst, not beyond
    }

    @Test fun normalTrafficNeverDropped() {
        val inb = Inbound(now = now)
        // start-up: 12 phones, each dialled us by NSD and by the beacon in the same second
        for (h in 1..12) repeat(2) { assertTrue(inb.admitConnection("10.0.0.$h", h)) }
        // reconnect after an outage: one neighbour flushes a full 256-frame backlog, plus its ACKs for ours
        repeat(256 + 40) { assertTrue(inb.frames.allow("10.0.0.1")) }
        // then ten minutes of a busy mesh: 3 neighbours relaying 6 frames/s each (speech + ACKs + relayed copies)
        repeat(600 * 10) {
            clock += 100
            if (it % 10 < 6) for (h in 1..3) assertTrue(inb.frames.allow("10.0.0.$h"))
        }
        // one phone's app restarts every 10 s (worst case seen in the resilience runs)
        repeat(30) { clock += 10_000; assertTrue(inb.admitConnection("10.0.0.7", 12)) }
        assertEquals(emptyMap<String, Int>(), inb.drops.snapshot())
    }

    @Test fun floodingPeerCappedOthersUnaffected() {
        val inb = Inbound(now = now)
        var let = 0
        repeat(10) { clock += 100; repeat(1000) { if (inb.frames.allow("evil")) let++ } }   // 10 000 frames in 1 s
        assertTrue("let $let", let <= Inbound.FRAMES_PEER.burst + Inbound.FRAMES_PEER.perSec.toInt())
        assertEquals(10_000 - let, inb.drops.snapshot()["frames/peer"])
        repeat(20) { assertTrue(inb.frames.allow("friend")) }                  // the flood used its own bucket only
        assertNull(inb.drops.snapshot()["frames/all"])
    }

    @Test fun globalCapAcrossManyPeers() {
        val inb = Inbound(now = now)
        var let = 0
        for (p in 1..2000) repeat(5) { if (inb.frames.allow("peer$p")) let++ }   // LRU evicts peers, the global bucket holds
        assertEquals(Inbound.FRAMES_ALL.burst, let)
        clock += 1000
        assertEquals(Inbound.FRAMES_ALL.perSec.toInt(), (1..1000).count { inb.frames.allow("peer${it % 37}") })
        assertTrue(inb.drops.snapshot().getValue("frames/all") > 0)
    }

    @Test fun connectFloodAndSocketCap() {
        val inb = Inbound(now = now)
        assertEquals(Inbound.CONNS_PEER.burst, (1..100).count { inb.admitConnection("10.0.0.66", 0) })
        assertEquals(100 - Inbound.CONNS_PEER.burst, inb.drops.snapshot()["conns/peer"])
        clock += 2000; assertTrue(inb.admitConnection("10.0.0.66", 0))           // one more every 2 s
        assertFalse(inb.admitConnection("10.0.0.5", Inbound.MAX_SOCKETS))       // bearer full: closed, counted
        assertEquals(1, inb.drops.snapshot()[Inbound.SOCKETS])
        var let = 0
        for (h in 1..200) if (inb.admitConnection("10.1.0.$h", 0)) let++
        assertTrue("let $let", let <= Inbound.CONNS_ALL.burst)
    }

    @Test fun spoofedBeaconFloodCannotStartADialPerAddress() {
        val inb = Inbound(now = now)
        for (h in 1..12) assertTrue(inb.dials.allow("10.0.0.$h"))               // start-up: a dozen new peers at once
        repeat(12) { clock += 5_000; assertTrue(inb.dials.allow("10.0.0.99")) } // one unreachable peer, a minute of retries
        assertEquals(emptyMap<String, Int>(), inb.drops.snapshot())
        clock += 10_000
        val started = (1..10_000).count { inb.dials.allow("192.168.${it / 256}.${it % 256}") }   // fake source addresses
        assertEquals(Inbound.DIALS_ALL.burst, started)
        assertEquals(10_000 - started, inb.drops.snapshot()["dials/all"])
    }

    @Test fun pumpAppliesSizeCapAndFrameGateWithOneCounter() {
        val inb = Inbound(now = now)
        val f = ReliableCtrl.make(1, ReliableCtrl.ACK_BYTE)
        val huge = byteArrayOf(0, 1, 0x40, 0) + ByteArray(0x4000 + 2)
        var stream = ByteArray(0)
        repeat(Inbound.FRAMES_PEER.burst + 50) { stream += f }
        stream += huge + f
        val got = ArrayList<ByteArray>()
        try { inb.pump(DataInputStream(ByteArrayInputStream(stream)), "bt:AA") { got += it } } catch (_: EOFException) { }
        assertEquals(Inbound.FRAMES_PEER.burst, got.size); assertArrayEquals(f, got[0])
        assertEquals(mapOf("frames/peer" to 51, DropCount.OVERSIZE to 1), inb.drops.snapshot())
        assertEquals(52, inb.drops.total())
    }
}
