# Team-key mode: threat model, migration and compatibility (#13)

What a team key protects, what it doesn't, what it costs on the wire, and how a team moves to it.
It describes the code of two PRs for #13: **the SEC wrapper PR** (#16) and **the key storage/pairing
PR**. Until both are merged, `main` still has the older text-only encryption described under
[Migration](#migration).

## The short version

| | Open mode (no key) | Team key |
|---|---|---|
| Someone in radio range reads messages | yes | no |
| ...injects text, phrases, ALERTs, ACKs, relay envelopes | yes | no (dropped before ACK, relay, UI or audio) |
| ...replays a captured frame to a phone that already heard it | yes | no |
| ...replays it to a phone that never heard it | yes | yes, once per frame (see [Known limits](#known-limits)) |
| ...sees who talks, when, how much, and which frames are ALERT | yes | yes |
| ...jams or floods | yes (phones rate-limit what they accept) | yes (same) |
| A team member reads or forges anything, under any node id | n/a | yes (one group key) |
| An ex-member does the same | n/a | reads until the key is rotated, injects until the old key's grace window ends |
| Someone with a stolen, unlocked phone does the same | n/a | yes, until rotation |

## Assets

- Message content: text, phrase ids and slot numbers, location trailers, ALERT flag.
- Message integrity and origin "inside the team": nothing outside the team gets spoken, shown, relayed or ACKed.
- Delivery state: the ✓ on a sent message must mean a team phone got it.
- Availability of the link (best effort only, see below).
- The team key itself, at rest on each phone.

## How it works (one paragraph per PR)

**The SEC wrapper PR (#16).** With a team key set, every frame a phone sends (text, phrase,
ACK/NACK, and so everything inside a relay envelope) goes out in one wrapper, lang 13:
`b0|seq|plen` + `sv:4|kid:4` + node id (4 B) + counter (4 B), then AES-128-GCM over the inner frame
minus its CRC, an 8 B tag and the normal CRC-16. The 13 header bytes are the AAD. Send keys come from
HKDF-SHA256 over the team key, one per node id; nonce = 8 zero bytes + counter. The send counter is
reserved in blocks of 64 and saved before use (a crash skips values, never reuses one); each receiver
keeps a 64-counter window and a saved high-water mark per node id, all in `noBackupFilesDir`.
`RelayTransport.onReceive` runs `SecureLink.admit` on every frame before dedup, relay, ACK, UI or
audio, and drops (and counts) forged, replayed, reflected (own node id), unknown `sv`/`kid`/reserved
bits, envelope `origin` != node id, envelope prio/seq != SEC header, and any non-SEC frame.
Retransmits are re-sealed with a fresh counter, so a repeated counter is always a drop.

**The key storage/pairing PR.** The team key is stored wrapped by an AES-256-GCM key that lives in
AndroidKeyStore, in `noBackupFilesDir`, so backups and device transfer never carry it. A team can use
a random 16 B key shared as a QR code instead of a passphrase. Keys carry a `kid`; after a rotation
the old key is still accepted on receive for a grace window (24 h by default), then dropped. Both
bearers cap the frame size (4 KiB) before allocating, and rate-limit accepted sockets, inbound frames
and beacon-triggered dials, per peer and overall.

## Attacker model

### 1. Radio-range attacker (no key)

Anyone who can hear or reach a bearer: same Wi-Fi or hotspot (TCP 47474, UDP beacon 47475), a
Bluetooth device bonded to a phone, or an SX127x radio on the LoRa channel.

Can:
- Read everything in open mode, and inject anything.
- With a key set: see the cleartext header of every SEC frame: prio (so which frames are ALERT),
  seq, length, `sv`/`kid`, node id and counter, plus relay `origin`, `ttl` and `hops`. Traffic
  analysis works: who talks, how often, how much.
- See discovery metadata in both modes: the NSD service name and the UDP beacon carry
  `iTantra-<phone model>-<4 digits>`, and Bluetooth shows the device name.
- Replay captured frames. Phones that already accepted a frame (or anything newer from that node,
  beyond the window) drop it. See [Known limits](#known-limits) for phones that didn't.
- Change `ttl`/`hops` on a relay envelope (they change per hop, so they can't be in the AAD): stop a
  frame from travelling further, or send a captured frame further than it went.
- Flood and jam. Phones now limit what they accept (sockets per host and overall, at most 32 open
  sockets per bearer, frames per peer and overall, dials started by UDP beacons), and frames over
  4 KiB are skipped without being allocated. That keeps a phone working; it doesn't keep the link up.
- Guess a weak passphrase offline. A passphrase key is SHA-256 of the passphrase, unsalted and not
  stretched, and any captured SEC frame lets an attacker test guesses against the tag. A random key
  from QR pairing doesn't have this problem.

Cannot (with a key set):
- Read content.
- Get anything spoken, shown, relayed or ACKed: no forged phrase, ALERT, ACK/NACK or envelope, no
  flipped header, prio or tag bit, no frame under the wrong key. A random forgery passes an 8 B tag
  with probability about 2^-64 per try; the rate limits bound how many tries a phone even looks at.
- Downgrade: plain frames, plain phrases/ACKs and old `VER_ENC` frames are dropped while a key is set
  (unless the legacy opt-in is on, see [Downgrade and legacy opt-in](#downgrade-and-legacy-opt-in)).
- Mark one of our messages delivered: ACKs are sealed, and our own sealed ACK reflected back is
  dropped (`self`).

### 2. Malicious relay

A phone, or the LoRa bridge, that forwards frames.

Without the key (an outsider's phone in the mesh, the bridge, a phone on a pre-#13 build) it has the
radio attacker's powers plus a good position: it can drop, delay, reorder and duplicate frames and
rewrite `ttl`/`hops`. It can't change what it carries: prio, seq, length, node id and counter are in
the AAD, the envelope `origin` must match the sealed node id, and the envelope prio/seq must match the
SEC header. Dropped ACKs only cost retransmits (the sender keeps trying). Delays aren't detected:
there are no timestamps, so a frame held back and delivered later is accepted if the receiver hasn't
seen it.

With the key it is an insider (see 4).

### 3. Stolen phone

- **Before #13** (and on `main` today): the passphrase sits in plain SharedPreferences, which Auto
  Backup copies.
- **With the key storage/pairing PR:** the key is only on disk wrapped by an AndroidKeyStore key
  (TEE-backed on most phones), in `noBackupFilesDir`. A copy of the app's files, a backup or a device
  transfer doesn't give the key. A file copied to another phone, a tampered file or a reset keystore
  reads as "unreadable", and the app then fails closed: it sends nothing and drops everything until a
  key is set again. It never falls back to open mode.
- **Not covered:** the keystore key isn't bound to the screen lock (the app has to send with the
  screen off). Someone holding the phone unlocked, or a phone without a screen lock, can use the app
  as a team member, see the pairing QR, and send. On a rooted or otherwise compromised phone, code
  running as the app can unwrap the key. The QR dialog blocks screenshots and the recents thumbnail
  (`FLAG_SECURE`), which doesn't stop a photo of the screen.
- **What to do:** rotate (see [Key rotation and revocation](#key-rotation-and-revocation)) and end the
  grace window right away.

### 4. Ex-member (and any member)

There is one group key. Anyone with it can derive every node's send key, so a valid tag means "someone
with the team key sent this", not which phone. A member, or an ex-member until rotation, can:
- read everything;
- send anything under any node id, including impersonating another member, ALERTs at full volume, and
  ACKs that mark other people's messages delivered;
- replay or delay as a relay.

The only remedy is a new key that the ex-member doesn't get. During the grace window phones that moved
still accept frames under the old kid, so an ex-member can still inject (but not read) until the window
ends. Per-phone keys or signatures would fix impersonation; an Ed25519 signature is 64 B per frame,
which is a lot on LoRa, and nothing like that is planned in #13.

## Known limits

These are in the SEC wrapper PR's description; here they are spelled out.

1. **Group key.** See attacker 4. Node ids are claims, not identities.
2. **Stale frames to a phone that never heard the sender.** There's no clock or handshake, so
   freshness is only "newer than what I've seen from this node id". A phone with no saved mark for
   node N accepts each captured frame from N once: any number of them in counter order, plus older
   ones within 64 of the newest it has taken. The SEC wrapper PR's description puts it as "accepts
   one old captured frame from N once"; the exact rule is once per frame. The same holds for a phone
   that has a mark for N but missed frames above it (it was out of range): a captured copy of those
   is accepted later, the same way a legitimately late relay copy is. So an old ALERT can be played to
   a phone that joined later or was away. Fixing it needs a time field in the AAD (phones' clocks) or
   a join-time exchange of marks.
3. **ACKs aren't addressed.** A delivery ACK carries only seq (and lang), as before #13. Any team
   phone's ACK for seq s marks our pending frame s delivered, even if it was meant for another
   sender's seq s. With a key it is team-only and our own reflected ACK is dropped, but two phones
   with the same seq in flight can still get a false ✓.
4. **Metadata and availability** are not protected (attacker 1).
5. **The relay `ttl`/`hops` byte is not authenticated** (attacker 1).
6. **Legacy opt-in frames** have no replay protection, and plain ones no authentication (next section).
7. **The 8 B tag** is the design default; 8 vs 16 B is still open on #13. 16 B costs +8 B per frame.

## Byte cost

Fixed +21 B per frame: 4 B header (the inner header rides encrypted) + `sv|kid` 1 + node id 4 +
counter 4 + tag 8 + CRC 2, minus the inner CRC. The relay envelope adds 9 B on top, as before.

| frame | plain | team key on `main` (`VER_ENC`) | SEC | SEC + relay |
|---|---|---|---|---|
| text, 38 chars en | 34 | 62 | 55 | 64 |
| phrase (with slot) | 9 (10) | 9 (10), not encrypted | 30 (31) | 39 (40) |
| ACK / NACK | 7 | 7, not encrypted | 28 | 37 |

Phones always send through the relay, so the LoRa bridge sees the "+ relay" size. LoRa airtime at
the bridge's settings (SF9, 125 kHz, CR 4/5, explicit header, CRC on), computed with the formula in
`firmware/lora-bridge/README.md`, not measured:

| relayed frame | plain | SEC | per 36 s/hour duty budget |
|---|---|---|---|
| 45 B sentence | 54 B, 349 ms | 75 B, 431 ms | ~103 → ~84 |
| phrase | 18 B, 185 ms | 39 B, 267 ms | ~194 → ~135 |
| ACK / NACK | 16 B, 165 ms | 37 B, 267 ms | ~218 → ~135 |

The bridge refuses frames over 255 B, so with a key the longest inner frame that crosses LoRa is
225 B (255 - 21 - 9), 21 B less than before.

The key storage/pairing PR adds no bytes on the wire. The pairing string is 42 characters
(`ITANTRA:1:` + base32 of kid, key and a 3 B typo check), a version 3 QR code (29x29) at level M.

## Downgrade and legacy opt-in

With a key set, any non-SEC frame is dropped and counted as `downgrade`: plain text, plain phrases and
ACKs, old `VER_ENC` frames (even under the same team key), and plain frames inside a relay envelope.
An attacker can't make two keyed phones talk in the clear.

For a mixed team during an update there's a settings switch, off by default: "Also show phones without
the key". With it on, non-SEC frames are shown marked "unverified", at normal volume with the prosody
gain stripped, never ACKed, never relayed, with their own dedup state so they can't hide a verified
frame. Plain frames are unauthenticated and old `VER_ENC` text is checked against the team key but
has no replay protection, so anyone in range can make such a bubble appear; leave the switch off once
the team has updated. A bad SEC frame is never rescued by the switch.

No key at all is open mode, exactly as before #13.

## Key rotation and revocation

- A passphrase key is always kid 0, like every older build, so phones that type the same passphrase
  agree. Going from one passphrase to another replaces the key with no grace window (both are kid 0).
- "New key" makes a random key with the next kid (skipping the kid still in a grace window; kids wrap
  at 16) and shows its QR. Other phones "Join" by pasting the pairing string. A phone that moved still
  accepts the old kid on receive for 24 h, so phones that haven't joined yet are heard; it never sends
  with the old key. After the window the old key is no longer accepted, and it is deleted from the file
  the next time the app loads its keys. "Stop accepting the old key now" ends the window early.
- Counters and replay marks are per node id and survive key changes, so a (node, counter) pair is
  never reused across keys and a frame accepted under the old kid can't be replayed under the new one.
- Phones that haven't joined can't read the new key's frames (they drop them as unknown kid), so a
  rotation splits the team until everyone has joined.
- **Revocation = rotation.** There is no way to revoke one phone: give the new key to everyone else,
  in person, and end the old key's window. For a lost or stolen phone, end it at once.
- Keys are never sent over the air. The QR is the only distribution path, plus typing a passphrase.

## Migration

### From open mode

One phone makes a key ("New key") and everyone joins it, or everyone types the same passphrase.
Phones that have a key and phones that don't can't hear each other (the keyed ones drop plain frames,
the others can't open SEC frames). Phones in open mode on a build with the SEC wrapper PR show
"corrupt frame dropped · encrypted (no key)" for SEC frames. Open-mode phones still relay enveloped SEC
frames, so they keep forwarding the keyed phones' traffic; keyed phones don't forward plain frames
(those are dropped before the relay).

### From `VER_ENC` (team key on `main`)

On `main` a team key encrypts text frames only (`VER_ENC`, AES-GCM, random nonce, 16 B tag, +28 B);
phrases and ACKs stay plain, relay envelopes aren't authenticated, plain frames are accepted while a
key is set, and there is no replay protection.

- The key is derived the same way (SHA-256 of the passphrase, first 16 B), so an updated phone keeps
  the team's key with kid 0.
- On first start the key storage/pairing PR moves the passphrase out of plain prefs: it wraps the
  derived key, reads it back, and only then deletes the passphrase. If the keystore fails, the
  passphrase stays and is used as before; the next start tries again.
- Updated phones send SEC; phones on `main` can't decode lang 13 and show "corrupt frame dropped ·
  CRC/decode failed" per frame, don't ACK it, and still relay enveloped ones.
- Phones on `main` send `VER_ENC`/plain frames; updated phones drop them as `downgrade`, or show them
  as unverified with the legacy opt-in on. Those phones never get ACKs from updated phones, so they
  keep retransmitting (with backoff) until they update.
- Order that works: update every phone (legacy opt-in on if you need to hear stragglers), turn the
  opt-in off, then optionally rotate to a random key by QR.
- A phone that already migrated and is then downgraded to an older build loses the key (the prefs
  passphrase is gone), so it is in open mode until the passphrase is typed again.

## Firmware bridge (`firmware/lora-bridge`)

- Holds no key. `itantra_frame.h` is unchanged: it checks framing, CRC-16 and the 255 B cap and relays
  verbatim. `test_sec_compat.py` checks that its verdict on SEC frames equals the framing verdict,
  that it never drops a frame a phone accepts, and that forgeries with a recomputed CRC are carried
  and then rejected by the phone.
- So it is a keyless relay (attacker 2): it can't tell sealed from forged. A forged or replayed frame
  sent to the bridge still costs LoRa airtime and duty-cycle budget; the phones drop it.
- Its Bluetooth SPP side pairs with no PIN, so a stranger in Bluetooth range can connect while no
  phone holds the link and have it transmit frames; anyone with a radio on the LoRa channel can send
  it frames for the phone. Its only limit is the 1% duty-cycle guard on transmit (36 s per hour),
  which junk frames can use up, and then the team's own frames don't go out over LoRa. The
  phone-side rate limits don't apply to the bridge.
- Its duty-cycle warning (a 6 B plain frame, prio ACK, seq `0xDC`) is a non-SEC frame, so a keyed
  phone drops it as `downgrade`. The app doesn't show it in open mode either.

## Where it lives

| What | Python reference | Android |
|---|---|---|
| SEC wrapper, replay window, admit policy | `p0/secure.py`, `p0/relay.py` | `Secure.kt`, `RelayTransport.kt` |
| Shared test vectors | `python p0/secure.py` writes `app/src/test/resources/testvectors_sec.json` | `SecureTest.kt` |
| Key storage, migration, rotation | | `KeyStorage.kt` |
| Pairing string and QR | | `Pairing.kt` |
| Size cap, rate limits | | `Transport.kt`, `RateLimit.kt` |
| Bridge parity | `firmware/lora-bridge/test_sec_compat.py` | |
