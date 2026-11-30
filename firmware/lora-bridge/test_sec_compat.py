#!/usr/bin/env python3
"""Parity test for SEC frames (#13): itantra_frame.h is unchanged and still carries them.

The bridge holds no key: it only checks framing + CRC-16 and relays verbatim. So the C
verdict must equal the framing verdict for every SEC frame (and SEC inside a relay
envelope), the bridge must never drop a frame a phone would accept, and a forged frame
with a recomputed CRC must reach the phone, where secure.unseal rejects it.
Needs `cryptography` (p0/requirements.txt). Run: python3 test_sec_compat.py
"""
import os
import struct
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, '..', '..', 'p0'))
import frame  # noqa: E402
import phrasebook as pb  # noqa: E402
import relay  # noqa: E402
import reliable  # noqa: E402
import secure  # noqa: E402
from test_frame_compat import HOST_MAIN  # noqa: E402  same host harness, same header

MAX = 255  # ITANTRA_MAX_FRAME


def framing_ok(b):
    if len(b) < 6 or len(b) > MAX:
        return False
    plen = struct.unpack('>H', b[2:4])[0]
    return len(b) == 4 + plen + 2 and frame.crc16(b[:-2]) == struct.unpack('>H', b[-2:])[0]


def phone_accepts(b, keys):
    try:
        if relay.is_envelope(b):
            b = relay.unwrap(b)[0]
        secure.unseal(keys, b)
        return True
    except ValueError:
        return False


def main():
    keys = secure.Keys(b'iTantra-PSK-demo')
    inners = [frame.pack('चेतावनी: नदी का जलस्तर बढ़ रहा है', 'hi', prio, seq=prio) for prio in (0, 1)]
    inners += [frame.pack('flood warning at the river bank', 'en', frame.ALERT, 3, prosody=0x26, location=(19.07, 72.88)),
               pb.pack(2, frame.NORMAL, 4), pb.pack(4, frame.ALERT, 5, n=12),
               reliable.make_ctrl(6, reliable.ACK_BYTE), reliable.make_ctrl(7, reliable.NACK_BYTE, 'ta'),
               frame.pack('a' * 400, 'en', frame.NORMAL, 8)]          # sealed: > 255 B, the bridge refuses it
    cases = []
    for i, inner in enumerate(inners):
        sec = secure.seal(keys, 0x0A0B0C0D, 100 + i, inner)
        bad = bytearray(sec); bad[-3] ^= 0x01                    # tag flip + recomputed CRC: a forgery
        forgery = secure._fix_crc(bad)
        for good, forged in ((sec, forgery), (relay.wrap(sec, 0x0C0D, 3, 0), relay.wrap(forgery, 0x0C0D, 3, 0))):
            cases.append(good)                                   # valid
            cases.append(good[:-1])                              # truncated
            bad = bytearray(good); bad[-1] ^= 0xFF               # CRC flip
            cases.append(bytes(bad))
            bad = bytearray(good); bad[6] ^= 0x40                # header/node bit flip, CRC now wrong
            cases.append(bytes(bad))
            cases.append(forged)

    with tempfile.TemporaryDirectory() as td:
        src, exe = os.path.join(td, 'host.c'), os.path.join(td, 'host')
        with open(src, 'w') as f:
            f.write(HOST_MAIN)
        subprocess.run(['cc', '-I', os.path.join(HERE, 'src'), '-o', exe, src], check=True)
        out = subprocess.run([exe], input='\n'.join(c.hex() for c in cases) + '\n',
                             capture_output=True, text=True, check=True)
    verdicts = out.stdout.split()
    assert len(verdicts) == len(cases), (len(verdicts), len(cases))
    forged = 0
    for c, v in zip(cases, verdicts):
        expect = 'ACCEPT' if framing_ok(c) else 'REJECT'
        assert v == expect, f'parity break on {c.hex()}: C={v} framing={expect}'
        if phone_accepts(c, keys):
            assert len(c) > MAX or v == 'ACCEPT', f'bridge dropped a frame a phone accepts: {c.hex()}'
        elif v == 'ACCEPT':
            forged += 1   # carried by the bridge, dropped by the phone: the tag does the work, not the CRC
    assert forged == 2 * (len(inners) - 1), forged
    print(f'SEC parity OK: {len(cases)} cases, C parser == framing, {forged} forgeries carried and rejected end-to-end')


if __name__ == '__main__':
    main()
