"""Tests for secure.py (#13). Run: python test_secure.py

Every negative test runs the frame through relay.Relay with a secure.Link (the same
order RelayTransport.kt uses) into a Phone harness that does what MainActivity does
with a delivered frame: sender.on_ctrl, phrase -> ACK + speak, data -> receiver ACK +
speak. Then it checks nothing was ACKed, relayed, shown or spoken.
"""
import json
import random
import struct

import frame
import phrasebook as pb
import relay as rl
import reliable as r
import secure as s
from frame import NORMAL, ALERT

N = 0
KEY = bytes(range(16))


def ok(cond, msg):
    global N
    N += 1
    assert cond, msg


def raises(fn, reason=None):
    try:
        fn()
    except s.Reject as e:
        return reason is None or e.reason == reason
    except ValueError:
        return reason is None
    return False


class Phone:
    """MainActivity's receive path without Android. Everything it transmits is sealed."""

    def __init__(self, node, key=KEY, allow_legacy=False, replay=None):
        self.link = s.Link(key, node, replay=replay, allow_legacy=allow_legacy)
        self.legacy = []
        self.relay = rl.Relay(node & 0xFFFF, ['bt'], rng=random.Random(node), link=self.link,
                              on_unverified=self.legacy.append)
        self.tx = r.ReliableSender(now=0.0)
        self.rx = r.ReliableReceiver('hi')
        self.spoken = []   # UI bubble + audio: speak() is the only place either happens
        self.wire = []     # every byte this phone put on a bearer: ACKs, NACKs, rebroadcasts

    def send(self, f):
        self.wire += [env for _, env in self.relay.send(self.link.seal(f))]

    def hear(self, b, now=0.0):
        inner = self.relay.on_receive(b, 'bt', now)
        self.wire += [env for _, env in self.relay.tick(now + 1.0)]
        if inner is None:
            return
        if self.tx.on_ctrl(inner):
            return
        if pb.is_phrase_frame(inner):
            self.send(r.make_ctrl(inner[1], r.ACK_BYTE))
            d = pb.unpack(inner)
            self.spoken.append((pb.render(d['idx'], 'hi', d['n']), d['prio']))
            return
        msg, ctrl = self.rx.ingest(inner)
        for c in ctrl:
            self.send(c)
        if msg and msg['prio'] != frame.ACK:
            self.spoken.append((msg['text'], msg['prio']))

    def quiet(self):
        return self.spoken == [] and self.wire == [] and self.relay.pending == [] and self.legacy == []


def other(node=0x00B0B0B0, key=KEY):
    return s.Link(key, node)


# ---------------------------------------------------------------- format + vectors

def test_vectors_in_sync():
    with open(s.VEC_PATH, encoding='utf-8') as f:
        committed = json.load(f)
    ok(committed == json.loads(json.dumps(s.vectors())), 'testvectors_sec.json is stale: run python secure.py')


def test_seal_roundtrip_and_cost():
    v = s.vectors()
    keys = s.Keys(bytes.fromhex(v['team_key']))
    for x in v['seal']:
        inner, sec = bytes.fromhex(x['inner']), bytes.fromhex(x['sec'])
        ok(s.seal(keys, x['node'], x['ctr'], inner) == sec, f"{x['name']}: deterministic")
        ok(s.unseal(keys, sec) == (inner, x['node'], x['ctr']), f"{x['name']}: roundtrip")
        ok(len(sec) == len(inner) + s.OVERHEAD == len(inner) + 21, f"{x['name']}: +21 B")
        ok(sec[0] & 3 == inner[0] & 3 and sec[1] == inner[1], f"{x['name']}: prio + seq readable without the key")
        ok(s.is_sec(sec) and not pb.is_phrase_frame(sec) and r.parse_ctrl(sec) is None, f"{x['name']}: no collision")
        ok(rl.unwrap(bytes.fromhex(x['env']))[0] == sec, f"{x['name']}: envelope carries the sealed bytes")
    sizes = {x['name']: (len(x['inner']) // 2, len(x['sec']) // 2, len(x['env']) // 2) for x in v['seal']}
    ok(sizes['text'] == (34, 55, 64) and sizes['phrase'] == (9, 30, 39) and sizes['phrase_slot'] == (10, 31, 40)
       and sizes['ack'] == (7, 28, 37), f'byte cost as posted on #13, got {sizes}')
    enc = frame.pack('Cyclone alert: move to shelter 12 now!', 'en', ALERT, 5, key=KEY)
    ok(len(enc) == 62, 'old team-key text frame was 62 B, SEC is 55 B')


def test_every_byte_tamper_rejected():
    keys = s.Keys(KEY)
    for inner in (frame.pack('नाव भेजो', 'hi', ALERT, 9, prosody=0x26), pb.pack(4, ALERT, 3, n=5),
                  r.make_ctrl(9, r.ACK_BYTE)):
        sec = s.seal(keys, 0x01020304, 42, inner)
        for i in range(len(sec)):
            for mask in (0x01, 0x80):
                bad = bytearray(sec)
                bad[i] ^= mask
                ok(raises(lambda: s.unseal(keys, bytes(bad))), f'byte {i} ^ {mask:#x}: CRC or tag catches')
                if i < len(sec) - 2:   # attacker recomputes the CRC: only AAD / tag / format checks are left
                    fixed = s._fix_crc(bad)
                    ok(raises(lambda: s.unseal(keys, fixed)), f'byte {i} ^ {mask:#x} with fixed CRC still rejected')


def test_reject_vectors():
    v = s.vectors()
    for x in v['reject']:
        link = s.Link(bytes.fromhex(v['team_key']), node=1)
        env = bytes.fromhex(x['env']) if 'env' in x else None
        got = link.admit(bytes.fromhex(x['hex']), env=env)
        ok(got is None and {k for k, n in link.drops.items() if n} == {x['reason']},
           f"{x['name']}: dropped as {x['reason']}, got {link.drops}")
    good = v['reject_ok']
    link = s.Link(bytes.fromhex(v['team_key']), node=1)
    rx = link.admit(bytes.fromhex(good['hex']), env=bytes.fromhex(good['env']))
    ok(rx is not None and rx.node == good['node'] and not rx.unverified, 'the untouched frame is accepted')
    ok(link.admit(bytes.fromhex(good['hex'])) is None and link.drops[s.REPLAY] == 1, 'and only once')


def test_keys():
    keys = s.Keys(KEY)
    ok(len({keys.send_key(n) for n in (0, 1, 2, 0xFFFFFFFF)}) == 4, 'one key per node id')
    ok(s.Keys(b'other').send_key(1) != keys.send_key(1), 'per team key')
    for n in range(500):
        keys.send_key(n)
    ok(len(keys._send) <= s.Keys.CACHE, 'key cache bounded (forged node ids)')
    ok(raises(lambda: s.Keys(b'')) and raises(lambda: s.Keys(KEY, kid=16)), 'empty key / bad kid refused')
    ok(raises(lambda: s.seal(keys, 1, 1, rl.wrap(pb.pack(2), 1))), 'an envelope is never sealed (seal, then wrap)')
    ok(raises(lambda: s.seal(keys, 1, 1, pb.pack(2)[:-1] + b'\x00')), 'inner with a bad CRC is refused')


def test_kid_vector():
    v = s.vectors()
    key, x = bytes.fromhex(v['team_key']), v['seal_kid']
    inner, sec = bytes.fromhex(x['inner']), bytes.fromhex(x['sec'])
    k = s.Keys(key, kid=x['kid'])
    ok(s.seal(k, x['node'], x['ctr'], inner) == sec, 'kid 5: deterministic')
    ok(sec[4] == (s.SV << 4) | 5, 'kid rides in the low nibble of byte 4')
    ok(s.unseal(k, sec) == (inner, x['node'], x['ctr']), 'kid 5 keys open a kid 5 frame')
    ok(raises(lambda: s.unseal(s.Keys(key), sec), s.UNKNOWN), 'kid 0 keys refuse it before any crypto')
    b = bytearray(sec)
    b[4] = (s.SV << 4) | 0
    ok(raises(lambda: s.unseal(s.Keys(key), s._fix_crc(b)), s.FORGED), 'relabelled to kid 0: the tag catches it')
    ok(s.Link(key, 1, kid=5).admit(sec) is not None, 'a link on kid 5 admits it')


# ---------------------------------------------------------------- counter + replay window

def test_counter_block_reservation():
    store = {}
    c = s.Counter(lambda: store.get('ctr'), lambda v: store.__setitem__('ctr', v), block=4)
    taken = [c.take() for _ in range(5)]
    ok(taken == [0, 1, 2, 3, 4] and store['ctr'] == 8, f'reserves ahead, got {taken} {store}')
    c2 = s.Counter(lambda: store.get('ctr'), lambda v: store.__setitem__('ctr', v), block=4)   # crash + restart
    ok(c2.take() == 8 and store['ctr'] == 12, 'restart skips the unused rest of the block, never reuses')
    last = s.Counter(lambda: s.MAX_CTR)
    ok(last.take() == s.MAX_CTR and raises(last.take), 'counter exhaustion is an error, not a wrap')


def test_replay_window():
    trace = s.vectors()['replay']
    w = s.ReplayWindow()
    ok([[c, w.accept(1, c)] for c, _ in trace] == trace, 'trace')
    ok(w.accept(2, 5) and w.accept(2, 4), 'node ids are independent')
    store = {}
    w = s.ReplayWindow(store.get, store.__setitem__)
    for c in (10, 12, 11):
        w.accept(7, c)
    ok(store == {7: 12}, 'high-water mark persisted')
    w2 = s.ReplayWindow(store.get, store.__setitem__)   # restart
    ok(not w2.accept(7, 12) and not w2.accept(7, 9) and not w2.accept(7, 1), 'after restart: at or below the mark is a drop')
    ok(w2.accept(7, 13), 'above it is fine')
    w3 = s.ReplayWindow(store.get, store.__setitem__, nodes=2)
    w3.accept(7, 20)
    w3.accept(8, 1)
    w3.accept(9, 1)                                      # evicts 7 from memory
    ok(7 not in w3.state and not w3.accept(7, 19), 'evicted node reloads conservatively')


# ---------------------------------------------------------------- policy + side effects

def test_open_mode_is_unchanged():
    node = rl.Relay(9, ['bt'])
    plain = frame.pack('legacy', 'hi', NORMAL, 4)
    ok(node.on_receive(plain, 'bt', 0) == plain, 'no team key: plain frames still delivered')
    env = rl.wrap(pb.pack(2), 3)
    ok(node.on_receive(env, 'bt', 0) == pb.pack(2) and len(node.tick(1.0)) == 1, 'and relayed')


def test_verified_frames_flow_and_ack():
    a, b = other(0x0A0A0A0A), Phone(0x0B0B0B0B)
    b.hear(rl.wrap(a.seal(pb.pack(2, ALERT, 7)), 0x0A0A, 3, 0))
    ok(b.spoken == [(pb.render(2, 'hi'), ALERT)], 'sealed phrase spoken at ALERT')
    acks = [rl.unwrap(e)[0] for e in b.wire if s.is_sec(rl.unwrap(e)[0]) and rl.unwrap(e)[1] == 0x0B0B]
    ok(len(acks) == 1 and r.parse_ctrl(a.admit(acks[0]).frame) == (7, r.ACK_BYTE), 'ACK goes out sealed')
    ok(any(rl.unwrap(e)[1] == 0x0A0A for e in b.wire), 'and the sealed phrase is relayed on')


def test_forged_phrase_dropped():
    for name, f, reason in [
        ('plain phrase', pb.pack(4, ALERT, 3, n=50), s.DOWNGRADE),
        ('wrong key', other(key=b'attacker-guess-1').seal(pb.pack(4, ALERT, 3, n=50)), s.FORGED),
        ('plain phrase in an envelope', rl.wrap(pb.pack(4, ALERT, 3, n=50), 0x1234), s.DOWNGRADE),
    ]:
        p = Phone(0x0C0C0C0C)
        p.hear(f)
        ok(p.quiet() and p.link.drops[reason] == 1, f'{name}: no ACK, relay, bubble or audio ({p.link.drops})')


def test_forged_ack_and_nack_dropped():
    for name, mk, reason in [
        ('plain ACK', lambda: r.make_ctrl(5, r.ACK_BYTE), s.DOWNGRADE),
        ('plain NACK', lambda: r.make_ctrl(5, r.NACK_BYTE), s.DOWNGRADE),
        ('ACK, wrong key', lambda: other(key=b'wrong').seal(r.make_ctrl(5, r.ACK_BYTE)), s.FORGED),
        ('NACK, wrong key', lambda: other(key=b'wrong').seal(r.make_ctrl(5, r.NACK_BYTE)), s.FORGED),
    ]:
        p = Phone(0x0D0D0D0D)
        p.tx.send(frame.pack('मदद', 'hi', NORMAL, 5))
        p.tx.tick(0.0)
        p.hear(mk())
        ok(p.tx.status(5) == 'sent' and p.tx.tick(0.1) == [], f'{name}: delivery state untouched, no resend')
        ok(p.quiet() and p.link.drops[reason] == 1, f'{name}: nothing on the wire ({p.link.drops})')
    p = Phone(0x0D0D0D0D)
    p.tx.send(frame.pack('मदद', 'hi', NORMAL, 5))
    p.tx.tick(0.0)
    own = p.link.seal(r.make_ctrl(5, r.ACK_BYTE))       # an attacker reflects a sealed ACK of ours back at us
    p.hear(own)
    ok(p.tx.status(5) == 'sent' and p.link.drops[s.SELF] == 1 and p.quiet(), 'reflected own ACK dropped')


def test_forged_relay_envelope_dropped():
    a = other(0x0A0A0A0A)
    sealed = a.seal(frame.pack('पानी बढ़ रहा है', 'hi', ALERT, 2))
    env_bad = bytearray(rl.wrap(sealed, 0x0A0A, 3, 0))
    env_bad[0] ^= 0x01
    for name, env, reason in [
        ('origin != sealed node id', rl.wrap(sealed, 0x0B0B, 3, 0), s.ORIGIN),
        ('envelope prio flipped', s._fix_crc(env_bad), s.ENVELOPE),
        ('plain inner', rl.wrap(frame.pack('x', 'hi', ALERT, 2), 0x0A0A), s.DOWNGRADE),
        ('sealed inner, wrong key', rl.wrap(other(0x0A0A0A0A, b'wrong').seal(pb.pack(2)), 0x0A0A), s.FORGED),
    ]:
        p = Phone(0x0E0E0E0E)
        p.hear(env)
        ok(p.quiet() and p.relay.relayed == 0 and p.link.drops[reason] == 1, f'{name}: not relayed or delivered')


def test_replay_dropped():
    a = other(0x0A0A0A0A)
    p = Phone(0x0E0E0E0E)
    f = a.seal(pb.pack(2, ALERT, 9))
    p.hear(f)
    ok(len(p.spoken) == 1 and len(p.wire) == 1, 'first copy: spoken + ACKed')
    p.spoken, p.wire = [], []
    p.hear(f)
    p.hear(rl.wrap(f, 0x0A0A, 3, 0))
    ok(p.quiet() and p.link.drops[s.REPLAY] == 2, 'replayed raw or re-enveloped: nothing')
    store = {}
    p1 = Phone(0x0F0F0F0F, replay=s.ReplayWindow(store.get, store.__setitem__))
    p1.hear(f)
    ok(len(p1.spoken) == 1, 'another phone hears it once')
    p2 = Phone(0x0F0F0F0F, allow_legacy=True, replay=s.ReplayWindow(store.get, store.__setitem__))   # same phone, restarted
    p2.hear(f)
    ok(p2.quiet() and p2.link.drops[s.REPLAY] == 1, 'replayed after a restart: dropped (mark persisted, opt-in or not)')
    old = a.seal(pb.pack(3, NORMAL, 10))
    for _ in range(s.WINDOW):
        p.hear(a.seal(r.make_ctrl(1, r.ACK_BYTE)))
    p.spoken, p.wire = [], []
    p.hear(old)
    ok(p.quiet() and p.link.drops[s.REPLAY] == 3, 'never heard but older than the window: dropped')


def test_tampered_header_dropped():
    a = other(0x0A0A0A0A)
    f = a.seal(frame.pack('ठीक है', 'hi', NORMAL, 4))
    for i, mask, reason in [(0, 0x01, s.FORGED), (1, 0x01, s.FORGED), (2, 0x01, s.MALFORMED), (4, 0x10, s.UNKNOWN),
                            (0, 0x80, s.UNKNOWN), (len(f) - 3, 0x01, s.FORGED)]:
        bad = bytearray(f)
        bad[i] ^= mask
        p = Phone(0x0E0E0E0E)
        p.hear(s._fix_crc(bad))
        ok(p.quiet() and p.link.drops[reason] == 1, f'byte {i} ^ {mask:#x}: {reason}, got {p.link.drops}')


def test_downgrade_dropped_unless_legacy_opt_in():
    old_enc = frame.pack('गुप्त', 'hi', ALERT, 8, key=KEY)   # VER_ENC with the very same team key
    plain = frame.pack('भागो', 'hi', ALERT, 8)
    for f in (old_enc, plain, rl.wrap(plain, 0x1111)):
        p = Phone(0x0E0E0E0E)
        p.hear(f)
        ok(p.quiet() and p.link.drops[s.DOWNGRADE] == 1, 'secure mode: non-SEC dropped and counted')
    p = Phone(0x0E0E0E0E, allow_legacy=True)
    p.hear(rl.wrap(plain, 0x1111))
    p.hear(old_enc)
    ok(p.legacy == [plain, old_enc] and p.link.unverified == 2, 'opt-in: handed over as unverified')
    ok(p.spoken == [] and p.wire == [] and p.relay.pending == [] and p.relay.relayed == 0,
       'unverified: never ACKed or relayed, and not on the verified (ALERT-capable) path')
    p.hear(other(key=b'wrong').seal(plain))
    ok(len(p.legacy) == 2 and p.link.drops[s.FORGED] == 1, 'opt-in never rescues a SEC frame that fails')


def test_end_to_end_two_hops_with_reseal():
    """A's sender re-seals every transmission: the retransmit is fresh, not a replay."""
    names = ['A', 'B', 'C']
    ph = {n: Phone(0x100 * (i + 1) + 0x0A000000 + i) for i, n in enumerate(names)}
    links = {'A': ['B'], 'B': ['A', 'C'], 'C': ['B']}
    drop_first = {1}
    sealed_ctrs = []
    t = 0.0
    a = ph['A']
    for f in [frame.pack('एक', 'hi', NORMAL, 1), frame.pack('दो', 'hi', ALERT, 2)]:
        a.tx.send(f, prio=f[0] & 3)
    for _ in range(40):
        for f in a.tx.tick(t):
            sec = a.link.seal(f)
            sealed_ctrs.append(struct.unpack('>I', sec[9:13])[0])
            envs = [env for _, env in a.relay.send(sec)]
            if f[1] in drop_first:
                drop_first.discard(f[1])
                continue
            a.wire += envs
        for _ in range(10):
            for n in names:
                out, ph[n].wire = ph[n].wire, []
                for env in out:
                    for d in links[n]:
                        ph[d].hear(env, t)
        t += 0.5
    got = sorted(x[0] for x in ph['C'].spoken)
    ok(got == ['एक', 'दो'], f'C speaks each once, got {ph["C"].spoken}')
    ok(a.tx.status(1) == 'acked' and a.tx.status(2) == 'acked', 'A sees both ACKs across two hops')
    ok(len(sealed_ctrs) == len(set(sealed_ctrs)) >= 3, f'every transmission got its own counter: {sealed_ctrs}')
    ok(all(p.link.drops[s.FORGED] == 0 and p.link.drops[s.DOWNGRADE] == 0 for p in ph.values()), 'no false drops')


if __name__ == '__main__':
    for name, fn in sorted(globals().items()):
        if name.startswith('test_'):
            fn()
    print(f'secure: {N} assertions passed')
