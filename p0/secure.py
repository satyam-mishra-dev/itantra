"""Authenticated frames (#13): one SEC wrapper around every inner frame class.

With a team key set, every frame a phone sends (text, phrase, delivery ACK/NACK, and
therefore everything inside a relay envelope) is sealed the same way, and a receiver
drops anything it cannot verify BEFORE dedup, relay, ACK, UI or audio. frame.py,
phrasebook.py, reliable.py and relay.py keep their formats; SEC wraps them.

Wire format (lang=13 marks it, like 14 = relay envelope and 15 = phrase):
    byte 0     : ver=0 | lang=13 | prio   (prio and seq copied from the inner frame, so
                                           ReliableSender and the relay can read them keyless)
    byte 1     : inner seq
    bytes 2-3  : payload length
    byte 4     : sv:4 | kid:4             format version 1, team key id (0 for a passphrase key; a
                                          new random key takes the next one, see Secure.kt)
    bytes 5-8  : node id (u32)            the sender; a relay envelope's origin must equal
                                          its low 16 bits
    bytes 9-12 : counter (u32)            per sender, never reused (persisted in blocks)
    ...        : AES-128-GCM(inner frame minus its CRC)
                 nonce = 8 zero bytes + counter, AAD = bytes 0-12
    TAG bytes  : GCM tag cut to TAG bytes (NIST SP 800-38D truncation)
    last 2     : CRC-16 as usual, so firmware/lora-bridge carries it unchanged
21 B on top of the inner frame: a 7 B ACK is 28 B, a 45 B sentence 66 B.

Keys: HKDF-SHA256, salt 'itantra/sec/v1', ikm = team key. Node N sends with
HKDF(info='itantra/sec/v1/send' + N, 16 B). Every team member can derive every send key,
so a valid tag proves "someone with the team key sent this", not which phone. Per-node
keys and counters only keep nonces unique without any coordination.

Replay: the receiver keeps a high-water mark + 64-counter window per node id (mark
persisted). Retransmits are re-sealed with a fresh counter, so a repeated counter is
always a replay (or a flood copy), never a legit resend.
"""
import json
import os
import struct
from collections import OrderedDict, namedtuple

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from frame import crc16

SEC_LANG = 13
RELAY_LANG, PHRASE_LANG = 14, 15
SV = 1
TAG = 8          # GCM tag bytes on the wire. 8 vs 16 is still an open question on #13: change it here and in Secure.kt
HDR = 13         # b0 seq plen(2) sv|kid node(4) ctr(4)
OVERHEAD = HDR + TAG       # vs the inner frame: its header rides encrypted, its CRC is replaced by ours
MIN_LEN = HDR + 4 + TAG + 2
MAX_CTR = 0xFFFFFFFF
WINDOW = 64
SALT = b'itantra/sec/v1'
INFO_SEND = b'itantra/sec/v1/send'

# drop reasons (Link.drops keys)
DOWNGRADE, MALFORMED, UNKNOWN, FORGED, ORIGIN, ENVELOPE, SELF, REPLAY = (
    'downgrade', 'malformed', 'unknown', 'forged', 'origin', 'envelope', 'self', 'replay')
REASONS = (DOWNGRADE, MALFORMED, UNKNOWN, FORGED, ORIGIN, ENVELOPE, SELF, REPLAY)


class Reject(ValueError):
    def __init__(self, reason, msg=None):
        super().__init__(msg or reason)
        self.reason = reason


def is_sec(b):
    return len(b) >= 6 and ((b[0] >> 2) & 0xF) == SEC_LANG


class Keys:
    """Send keys derived from one team key, cached per node id."""

    CACHE = 64   # bounded: forged frames carry made-up node ids

    def __init__(self, team_key, kid=0):
        if not team_key:
            raise ValueError('empty team key')
        if not 0 <= kid <= 15:
            raise ValueError('bad key id')
        self.team_key, self.kid = bytes(team_key), kid
        self._send = OrderedDict()

    def send_key(self, node):
        k = self._send.pop(node, None)
        if k is None:
            k = HKDF(hashes.SHA256(), 16, SALT, INFO_SEND + struct.pack('>I', node)).derive(self.team_key)
        self._send[node] = k
        while len(self._send) > self.CACHE:
            self._send.popitem(last=False)
        return k


def _nonce(ctr):
    return bytes(8) + struct.pack('>I', ctr)


def seal(keys, node, ctr, inner):
    """inner frame (with its CRC) -> SEC frame. Caller guarantees (node, ctr) is never reused."""
    if not 0 <= node <= MAX_CTR or not 0 <= ctr <= MAX_CTR:
        raise ValueError('bad node id / counter')
    if len(inner) < 6 or crc16(inner[:-2]) != struct.unpack('>H', inner[-2:])[0]:
        raise ValueError('inner frame is not a valid frame')
    if (inner[0] >> 2) & 0xF in (SEC_LANG, RELAY_LANG):
        raise ValueError('seal the inner frame, then envelope it')
    pt = bytes(inner[:-2])
    plen = 1 + 4 + 4 + len(pt) + TAG
    hdr = struct.pack('>BBHBII', (SEC_LANG << 2) | (inner[0] & 3), inner[1], plen,
                      (SV << 4) | keys.kid, node, ctr)
    ct = AESGCM(keys.send_key(node)).encrypt(_nonce(ctr), pt, hdr)
    body = hdr + ct[:-16] + ct[-16:][:TAG]
    return body + struct.pack('>H', crc16(body))


def unseal(keys, b):
    """SEC frame -> (inner frame with CRC, node, ctr). Raises Reject(reason). No replay check."""
    if not is_sec(b) or len(b) < MIN_LEN:
        raise Reject(MALFORMED, 'short or not SEC')
    b = bytes(b)
    if crc16(b[:-2]) != struct.unpack('>H', b[-2:])[0]:
        raise Reject(MALFORMED, 'CRC mismatch')
    b0, seq, plen, svkid, node, ctr = struct.unpack('>BBHBII', b[:HDR])
    if plen != len(b) - 6:
        raise Reject(MALFORMED, 'length mismatch')
    if b0 >> 6:
        raise Reject(UNKNOWN, 'reserved ver bits set')
    if svkid >> 4 != SV:
        raise Reject(UNKNOWN, 'unknown sv')
    if svkid & 0xF != keys.kid:
        raise Reject(UNKNOWN, 'unknown key id')
    ct, tag = b[HDR:-2 - TAG], b[-2 - TAG:-2]
    try:
        d = Cipher(algorithms.AES(keys.send_key(node)), modes.GCM(_nonce(ctr), tag, min_tag_length=TAG)).decryptor()
        d.authenticate_additional_data(b[:HDR])
        pt = d.update(ct) + d.finalize()
    except InvalidTag:
        raise Reject(FORGED, 'auth failed')
    # authentic from here on; these only catch a sender bug, never a forgery
    if (pt[0] & 3) != (b0 & 3) or pt[1] != seq:
        raise Reject(MALFORMED, 'inner prio/seq differ from the header')
    if (pt[0] >> 2) & 0xF in (SEC_LANG, RELAY_LANG) or struct.unpack('>H', pt[2:4])[0] != len(pt) - 4:
        raise Reject(MALFORMED, 'bad inner frame')
    return pt + struct.pack('>H', crc16(pt)), node, ctr


class Counter:
    """Send counter. The store holds the first counter NOT yet reserved; save(limit) must be
    durable before any counter below limit goes on the wire, so a crash skips values but
    never reuses one (a reused counter under the same key breaks GCM)."""

    def __init__(self, load=None, save=None, block=64):
        self.save = save or (lambda limit: None)
        self.block = block
        self.next = self.limit = (load() if load else None) or 0

    def take(self):
        if self.next > MAX_CTR:
            raise ValueError('send counter exhausted: needs a new team key')
        if self.next >= self.limit:
            limit = min(self.next + self.block, MAX_CTR + 1)
            self.save(limit)           # first: a failed save hands out nothing
            self.limit = limit
        c = self.next
        self.next += 1
        return c


class ReplayWindow:
    """Per node id: high-water mark + bitmap of the WINDOW counters at or below it.
    load(node) -> stored mark or None; save(node, mark) on every advance. After a restart
    everything at or below the stored mark counts as seen."""

    def __init__(self, load=None, save=None, nodes=256):
        self.load = load or (lambda node: None)
        self.save = save or (lambda node, hwm: None)
        self.nodes = nodes
        self.state = OrderedDict()   # node -> [hwm, bits], LRU

    def accept(self, node, ctr):
        s = self.state.pop(node, None)
        if s is None:
            hwm = self.load(node)
            s = [-1, 0] if hwm is None else [hwm, (1 << WINDOW) - 1]
        self.state[node] = s
        while len(self.state) > self.nodes:
            self.state.popitem(last=False)
        hwm, bits = s
        if ctr > hwm:
            shift = ctr - hwm
            s[0] = ctr
            s[1] = (((bits << shift) | 1) & ((1 << WINDOW) - 1)) if shift < WINDOW else 1
            self.save(node, ctr)
            return True
        d = hwm - ctr
        if d >= WINDOW or (bits >> d) & 1:
            return False
        s[1] = bits | (1 << d)
        return True


Rx = namedtuple('Rx', 'frame node unverified')


class Link:
    """One phone with a team key: seal() everything it sends, admit() everything it receives.

    admit(frame, env=None) -> Rx | None. env = the relay envelope the frame arrived in.
    None means dropped (counted in drops). Rx.unverified is only ever True for a non-SEC
    frame let through by allow_legacy: show it marked, never ACK, relay or ALERT it.
    """

    def __init__(self, team_key, node, counter=None, replay=None, allow_legacy=False, kid=0):
        self.keys = Keys(team_key, kid)
        self.node = node
        self.counter = counter or Counter()
        self.replay = replay or ReplayWindow()
        self.allow_legacy = allow_legacy
        self.drops = dict.fromkeys(REASONS, 0)
        self.unverified = 0

    def seal(self, inner):
        return seal(self.keys, self.node, self.counter.take(), inner)

    def _drop(self, reason):
        self.drops[reason] += 1
        return None

    def admit(self, b, env=None):
        if not is_sec(b):
            if not self.allow_legacy:
                return self._drop(DOWNGRADE)   # plain, old VER_ENC, phrase, ctrl: all the same here
            self.unverified += 1
            return Rx(bytes(b), None, True)
        try:
            inner, node, ctr = unseal(self.keys, b)
        except Reject as e:
            return self._drop(e.reason)
        if node == self.node:
            return self._drop(SELF)            # our own frame reflected back at us
        if env is not None:
            if struct.unpack('>H', env[4:6])[0] != node & 0xFFFF:
                return self._drop(ORIGIN)
            if (env[0] & 3) != (b[0] & 3) or env[1] != b[1]:
                return self._drop(ENVELOPE)
        if not self.replay.accept(node, ctr):
            return self._drop(REPLAY)
        return Rx(inner, node, False)


# ---------------------------------------------------------------- shared test vectors

VEC_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app', 'src', 'test',
                        'resources', 'testvectors_sec.json')


def _fix_crc(b):
    b = bytes(b)
    return b[:-2] + struct.pack('>H', crc16(b[:-2]))


def vectors():
    """Deterministic vectors for Secure.kt (SecureTest) and test_secure.py."""
    import frame
    import phrasebook as pb
    import relay
    import reliable
    team_key = bytes(range(16))
    keys = Keys(team_key)
    inners = {
        'text': frame.pack('Cyclone alert: move to shelter 12 now!', 'en', frame.ALERT, 5),
        'text_hi_prosody_loc': frame.pack('बाढ़ का पानी बढ़ रहा है', 'hi', frame.NORMAL, 6,
                                          prosody=0x26, location=(19.07, 72.88)),
        'phrase': pb.pack(2, frame.NORMAL, 7),
        'phrase_slot': pb.pack(4, frame.ALERT, 8, n=12),
        'ack': reliable.make_ctrl(5, reliable.ACK_BYTE),
        'nack': reliable.make_ctrl(4, reliable.NACK_BYTE, 'ta'),
    }
    out = {'team_key': team_key.hex(), 'tag': TAG, 'sv': SV,
           'keys': [{'node': n, 'send_key': keys.send_key(n).hex()} for n in (0, 1, 0x00C0FFEE, MAX_CTR)],
           'seal': [], 'reject': [], 'replay': []}
    node = 0x1234BEEF
    for i, (name, inner) in enumerate(inners.items()):
        s = seal(keys, node, 1000 + i, inner)
        out['seal'].append({'name': name, 'node': node, 'ctr': 1000 + i, 'inner': inner.hex(), 'sec': s.hex(),
                            'env': relay.wrap(s, node & 0xFFFF, 3, 0).hex()})
    # key rotation: a new team key gets the next kid (low nibble of byte 4, inside the AAD); derivation is unchanged
    k5 = Keys(team_key, kid=5)
    out['seal_kid'] = {'kid': 5, 'node': node, 'ctr': 2000, 'inner': inners['phrase'].hex(),
                       'sec': seal(k5, node, 2000, inners['phrase']).hex()}
    good = seal(keys, node, 77, inners['phrase'])

    def rej(name, b, reason, env=None):
        out['reject'].append({'name': name, 'hex': bytes(b).hex(), 'reason': reason,
                              **({'env': bytes(env).hex()} if env is not None else {})})

    def flip(i, mask=0x01):
        b = bytearray(good)
        b[i] ^= mask
        return _fix_crc(b)
    rej('flip prio', flip(0, 0x01), FORGED)
    rej('flip seq', flip(1), FORGED)
    rej('flip node', flip(8), FORGED)
    rej('flip counter', flip(12), FORGED)
    rej('flip ciphertext', flip(HDR), FORGED)
    rej('flip tag', flip(len(good) - 3), FORGED)
    rej('reserved ver bits', flip(0, 0x40), UNKNOWN)
    rej('unknown sv', flip(4, 0x30), UNKNOWN)
    rej('unknown kid', flip(4, 0x01), UNKNOWN)
    rej('bad crc', good[:-1] + bytes([good[-1] ^ 1]), MALFORMED)
    rej('truncated', _fix_crc(good[:-3]), MALFORMED)
    rej('wrong team key', seal(Keys(b'not-the-team-key'), node, 77, inners['phrase']), FORGED)
    rej('plain text (downgrade)', inners['text'], DOWNGRADE)
    rej('plain phrase (downgrade)', inners['phrase'], DOWNGRADE)
    rej('plain ack (downgrade)', inners['ack'], DOWNGRADE)
    rej('old VER_ENC (downgrade)', frame.pack('x', 'hi', frame.NORMAL, 3, key=team_key, nonce=bytes(12)), DOWNGRADE)
    rej('relay origin != node', good, ORIGIN, env=relay.wrap(good, (node + 1) & 0xFFFF, 3, 0))
    env = bytearray(relay.wrap(good, node & 0xFFFF, 3, 0))
    env[0] ^= 0x01
    rej('relay envelope prio flipped', good, ENVELOPE, env=_fix_crc(env))
    out['reject_ok'] = {'hex': good.hex(), 'env': relay.wrap(good, node & 0xFFFF, 3, 0).hex(), 'node': node, 'ctr': 77}
    # replay window trace on one node: counter -> accepted?
    w = ReplayWindow()
    for c in (5, 5, 3, 4, 3, 70, 6, 7, 69, 70, 200, 137, 136, 199, 300, MAX_CTR, 0):
        out['replay'].append([c, w.accept(1, c)])
    return out


def write_vectors(path=VEC_PATH):
    with open(path, 'w', encoding='utf-8') as f:
        json.dump(vectors(), f, ensure_ascii=False, indent=1)
        f.write('\n')


if __name__ == '__main__':
    write_vectors()
    print('wrote', os.path.relpath(VEC_PATH))
