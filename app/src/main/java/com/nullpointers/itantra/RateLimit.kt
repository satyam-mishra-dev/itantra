package com.nullpointers.itantra

/**
 * Token bucket: holds up to [burst] tokens, refilled at [perSec]. [now] is a monotonic clock in ms (injected in tests).
 * A clock that goes backwards refills nothing.
 */
class TokenBucket(private val perSec: Double, private val burst: Double, private val now: () -> Long) {
    private var tokens = burst
    private var last = now()

    init { require(perSec > 0 && burst >= 1) { "bad bucket" } }

    @Synchronized
    fun take(): Boolean {
        val t = now()
        if (t > last) { tokens = minOf(burst, tokens + (t - last) * perSec / 1000.0); last = t }
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}

/**
 * Per peer + global rate limit for one kind of inbound event (#13). [allow] lets an event in only if the peer's bucket
 * and the global bucket both have a token. The global bucket is only charged once the peer bucket said yes, so one
 * flooding peer runs dry on its own bucket and can't starve the others. Peer buckets are LRU-bounded ([maxPeers]);
 * a peer evicted and seen again starts with a full burst, which the global bucket still caps. Drops are counted in
 * [drops] as "<name>/peer" and "<name>/all".
 */
class RateGate(
    private val name: String,
    private val perPeer: Limit,
    private val global: Limit,
    private val drops: DropCount,
    private val now: () -> Long = ::monoMs,
    private val maxPeers: Int = 64,
) {
    data class Limit(val perSec: Double, val burst: Int)

    private val all = TokenBucket(global.perSec, global.burst.toDouble(), now)
    private val peers = object : LinkedHashMap<Any, TokenBucket>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Any, TokenBucket>?) = size > maxPeers
    }

    fun allow(peer: Any): Boolean {
        val b = synchronized(peers) { peers.getOrPut(peer) { TokenBucket(perPeer.perSec, perPeer.burst.toDouble(), now) } }
        if (!b.take()) { drops.add("$name/peer"); return false }
        if (!all.take()) { drops.add("$name/all"); return false }
        return true
    }
}

fun monoMs(): Long = System.nanoTime() / 1_000_000

/**
 * Inbound limits both bearers share (one instance in MainActivity, so "global" means every Wi-Fi and BT peer together).
 *
 * Frames: the reliable sender may flush up to 256 queued frames at once after a reconnect, and a neighbour relays the
 * whole mesh, so the burst is sized for that. Speech traffic is a few frames a second; a dropped frame is retransmitted.
 * Connections: NSD resolve and the UDP beacon may each dial once per host, and a peer that restarts dials again, so 6 at
 * once and one every 2 s per host (32 at once, 4/s for everyone) is above anything the app itself does.
 * [MAX_SOCKETS] caps open sockets per bearer.
 * Dials: a UDP beacon makes NsdTransport dial its sender, and the source address of a UDP packet is easy to fake on a
 * LAN, so a beacon flood could start one connecting thread per fake address. Only beacons that would really dial are
 * charged; a reachable peer dials once, an unreachable one about every 5 s (connect timeout).
 */
class Inbound(val drops: DropCount = DropCount(), now: () -> Long = ::monoMs) {
    val frames = RateGate("frames", FRAMES_PEER, FRAMES_ALL, drops, now)
    val conns = RateGate("conns", CONNS_PEER, CONNS_ALL, drops, now)
    val dials = RateGate("dials", DIALS_PEER, DIALS_ALL, drops, now)

    /** [pumpFrames] with the size cap and the frame gate: what each bearer runs per socket. Throws on disconnect. */
    fun pump(din: java.io.DataInputStream, peer: Any, onFrame: (ByteArray) -> Unit): Nothing =
        pumpFrames(din, onOversize = { drops.add(DropCount.OVERSIZE) }) { f -> if (frames.allow(peer)) onFrame(f) }

    /** Gate for an accepted socket; false = close it now. [open] = sockets this bearer already has. */
    fun admitConnection(peer: Any, open: Int): Boolean {
        if (open >= MAX_SOCKETS) { drops.add(SOCKETS); return false }
        return conns.allow(peer)
    }

    companion object {
        val FRAMES_PEER = RateGate.Limit(perSec = 50.0, burst = 300)
        val FRAMES_ALL = RateGate.Limit(perSec = 200.0, burst = 600)
        val CONNS_PEER = RateGate.Limit(perSec = 0.5, burst = 6)
        val CONNS_ALL = RateGate.Limit(perSec = 4.0, burst = 32)
        val DIALS_PEER = RateGate.Limit(perSec = 0.5, burst = 3)
        val DIALS_ALL = RateGate.Limit(perSec = 2.0, burst = 16)
        const val MAX_SOCKETS = 32
        const val SOCKETS = "conns/max"
    }
}
