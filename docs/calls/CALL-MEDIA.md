# Calls: media suites, keys and the frame format

Status: **the app's implementation note; §2–§7 were lifted into VAULT-MESSAGING 0.28.0 §10.10, which is the
normative text** (0.29.x on vettid.org's master; where the two differ, the specification is right and this file
is out of date). Written as a proposal in CALLS-PLAN 0.1.1 phase C1 (decisions D2 and D11). It is what this app
implements (`:core:crypto` `call/CallMedia.kt`, `call/CallFrames.kt`, `:core:vault` `CallApi.kt`) and what an iOS or
desktop client has to match frame for frame. It replaces the C0 spike's `C0-FRAME-FORMAT.md` (draft PR #123), whose
findings about the media stack are kept in §5–§8.

Marks: **[S]** read from the media stack's source, **[I]** inferred, **[D]** confirmed on two phones in the C0 test
(2026-10-12, Pixel 7 and Pixel 10 Pro) and, for both suites on 150.7871.04, by `FrameFormatDeviceTest` (:core:calls
androidTest; 2026-10-23, the same two phones: real engines' frames read off the wire and opened in Kotlin, Kotlin's
frames played by the native receiver), **[P]** proposed here.

## 1. Summary

| | |
|---|---|
| Call key | `k_call`, 32 bytes, agreed between the two devices (VAULT-MESSAGING §10.10; unchanged) |
| Media suite | a number from one closed registry (§2). **1 = AES-128-GCM frames**, the suite of every call today; **2 = AES-256-GCM frames**, which the engine can do (media stack 150.7871.04) but form 1 neither offers nor chooses: it is not offered while any `call.start` carries form 1, i.e. until form 1 is retired (VAULT-MESSAGING "Mixed releases"; form 2's key confirmation is necessary but not sufficient) |
| Negotiation | in the SDP: the caller lists its suites in order of preference, the answerer names one (§2.1) |
| Downgrade protection | the choice and the caller's whole list are in the key derivation: after a changed attribute nothing is heard, on any suite; audio may be sent under the weaker suite's keys until the failure is seen (§2.2) |
| SDP shape | exactly one media section: audio, Opus alone; anything else is refused before the media stack sees it (§2.1, §7) |
| Keys | two direction keys of 32 bytes from `k_call` (§3) |
| Frame key | the suite's first 16 or 32 bytes of `HKDF-SHA-256(direction key, "vettid/vms/2/call-frame", 128 zero bytes)` (§4) |
| Frame | `clear header ‖ ciphertext ‖ tag(16) ‖ IV(12) ‖ 0x0C ‖ 0x00` (§5) |

## 2. Media suites [P]

A media suite fixes everything two devices must agree on to encrypt a call's media frames. The registry is closed
and versioned: a number is never reused or redefined, and a device uses only suites it finds in its own copy
(`MediaSuite` in `:core:crypto`).

| id | Frame cipher | Frame key | KDF | Label of the direction keys | Label of the frame key | Transport | State |
|---|---|---|---|---|---|---|---|
| 1 | AES-GCM, the media stack's frame-cryptor format (§5) | 128 bits | HKDF-SHA-256 | `vettid/vms/2/call-media` | `vettid/vms/2/call-frame` | DTLS-SRTP as the stack negotiates it; no post-quantum DTLS required | **in use** |
| 2 | the same format | 256 bits | HKDF-SHA-256 | `vettid/vms/2/call-media` | `vettid/vms/2/call-frame` | the same | **the engine can do it; not offered in form 1**: the stack's key provider takes the key size since `io.github.webrtc-sdk:android` 150.7871.04 (webrtc-sdk/webrtc PR #302); the frame-key derivation (§4 with L = 32) and the frame format are confirmed against that release **[D]**. Not offered while any `call.start` carries form 1, i.e. until form 1 is retired (§2.2; VAULT-MESSAGING "Call forms", rules 1 and 3, and "Mixed releases"): form 2's key confirmation is necessary but not sufficient |

(C4, VAULT-MESSAGING 0.98.0 "Video frames") Each suite also has a **video direction-key label**,
`vettid/vms/2/call-media-video` (`MediaSuite.videoLabel`), for the video keys of §3; the frame-key label, the key
lengths and the frame format are the same for video.

What a device **offers** is the registry cut down to what its media engine can do, in the registry's order of
preference (2 before 1), and further by the call's form: in form 1 (the SDP attribute of §2.1, which nothing
signs) a device offers and chooses suite 1 only (`MediaSuite.formOne`), and that holds for every `call.start` that
carries a form 1 signature, a C2 start that also carries form 2 included. This app's engine can do 2 and 1; every
call it makes is on suite 1 until form 1 is retired. A device makes its frame cryptors for the call's suite
before any SDP (the caller: the first suite it offers; the callee: the one it chose) and never remakes them: keys
for another suite end the call. Adding a suite is a registry entry and the
engine's capability (for suite 2: the key provider's key-size parameter); the negotiation, the derivation and the
signalling do not change. "Transport" is part of the suite so that a later suite can require, for example, a
post-quantum DTLS key exchange: an engine whose transport cannot meet a suite's expectation does not offer it. No
suite requires it today, and the post-quantum DTLS field trial of the stack is off in every build (a debug-only
switch exists for measurement).

### 2.1 Negotiation

- The **offer**'s SDP carries one session-level attribute (before the first `m=` line):
  `a=vettid-media-suites:<n> <n> …` — the caller's suites as decimal numbers without leading zeros, 1 to 8 of them,
  each 1–65535, no repeats, separated by exactly one space, the preferred one first.
- The **answer**'s SDP carries one session-level attribute `a=vettid-media-suite:<n>`: the first suite of the
  caller's list, **in the caller's order**, that the answerer can do. Numbers the answerer does not know are
  skipped (a newer caller may list suites an older answerer has never heard of).
- **One audio section.** An offer or an answer has exactly one `m=` line; it is `m=audio`, and every payload type
  on it has an `a=rtpmap` whose codec is `opus`. A device MUST refuse any other SDP before it reaches its media
  stack: a second audio section, video or a data channel would be media that the frame encryption prepared for the
  one audio section does not cover (§7 rule 2).
- The attribute names are case-sensitive and lower-case as written; lines end in CRLF or LF. `offered` in the key
  derivation (§3) is the **parsed list written again** (decimal numbers joined by one space), which for a
  well-formed attribute is its value byte for byte; a value that is not in that form is malformed.
- **What a callee's device does with an offer it cannot use** (attribute missing, repeated, not at session level
  or malformed; more or other than one Opus audio section; no suite in common): it does not ring and **sends
  nothing**, as for a share that does not verify (§10.10). Another of the member's devices may be able to take the
  call; if none does, the caller's ring time runs out and it sends `call.end{timeout}`.
- **What a caller's device does with an answer it cannot use** (the same faults; a suite that is not in the list
  **it sent**, its own copy, never a list read back from anywhere; a suite not in its registry): it uses nothing
  of the answer, sends `call.end{failed}` and tells the member that the call could not be encrypted.
- A call never continues on another suite or without one.
- A device hands the SDP to its media stack without these attributes (they are VettID's, not the stack's).
- Why the SDP: at S10 the vault builds `call.offer` and `call.answer` from named members and passes `sdp` through as
  an opaque string, so this is the only place that reaches the other device without a vault change. Unknown SDP
  attributes are ignored by SDP parsers (RFC 8866 §5.13).

### 2.2 What protects the negotiation

**At S10 the attribute is not signed by anyone.** The relay and the hosts cannot change it (the SDP travels inside
the end-to-end sessions), but either vault can: the member's own, which is trusted for the member's calls anyway
(§10.10 "Residual"), and the connection's. So the protection must not depend on the attribute arriving intact. It is
this: the chosen suite **and the caller's whole list** are inputs of the direction keys (§3). The caller derives
from the list it sent and the choice it read; the answerer from the list it read and the choice it made.

| Someone on the path… | Result |
|---|---|
| cuts the offer's list down (`2 1` → `1`) or reorders it | the answerer picks from the changed list; the caller derives with the list it sent. Different keys on the two devices: no frame decrypts, the receivers report it and the call ends `failed` (§7). **Nothing is heard on suite 1** |
| rewrites the answer's choice (`2` → `1`) | the answerer encrypts for 2, the caller derives for 1: different keys, the same ending |
| rewrites the choice to a suite that was not offered, or to an unknown number, or removes an attribute | refused when it is read; no ringing, or no media |

**Can an attacker who can alter the SDP make two devices that both support suite 2 talk on suite 1?** Not so that
anything is **heard**: a call in which audio plays has, on both devices, the same suite and the same view of what
was offered. But the claim is about audio played, not audio **sent**. After a cut list both devices hold suite 1
keys (different ones) and each starts sending microphone audio encrypted under its own; the tampering is noticed
only when a receiver fails to decrypt the other's frames. An attacker who also **drops the media packets** keeps
both receivers from ever seeing a frame, so neither reports a failure, and both devices go on sending audio under
suite 1 keys until someone hangs up. The attacker does not hold those keys (they come from `k_call`), so this
gains them ciphertext under the weaker suite, not the audio; it is still more than "no call". At S10 this cannot
matter: only suite 1 is offered. What else it costs at S10: a tampered negotiation is discovered when media fails
to decrypt, not at signalling time, and the devices cannot tell tampering from a fault.

**Required before any device offers a second suite** (not built in C1): no microphone audio under keys the other
device has not confirmed. The two ways below were written as alternatives; **that choice is superseded: phase C2
does both** (the signed members and the key confirmation; VAULT-MESSAGING 0.28.0 §10.10, CALLING-SERVICE 0.2.0).
As proposed here:

1. *Key confirmation in the answer.* The SDP answer carries `a=vettid-media-confirm:<base64>` =
   HMAC-SHA-256 under a key derived from `k_call` (its own HKDF label) over `chosen || 0x00 || offered-as-seen ||
   0x00 || call_id`. The caller checks it when it takes the answer and refuses a mismatch before it sets a key;
   the callee keeps its microphone track disabled until its receiving cryptor first reports OK (which it does only
   for frames under the keys it derived).
2. *C2's signed members*, below, which make the list and the choice unalterable in the first place.

**What C2's signed field changes.** Carried as signed members (in the share's signed bytes: the caller's list in
the offer share, the choice in the answer share), the negotiation is authenticated by the two devices' identity
keys and vouched for by their vaults, like the key-exchange shares: a changed list or choice is then rejected by
the signature check before the callee rings or the caller uses the answer, with a reason, and no longer costs a
failed call. It also removes VettID's attributes from the SDP. It does not change the derivation of §3, which
keeps binding the keys to what was negotiated.

## 3. The direction keys [P]

```
k_dir = HKDF-SHA-256(ikm  = k_call,
                     salt = the chosen suite's direction-key label     ("vettid/vms/2/call-media"),
                     info = chosen || 0x00 || offered || 0x00 || direction || 0x00 || call_id,
                     L    = 32)

chosen    the suite of the answer, decimal ASCII                          e.g. "1"
offered   the caller's list as sent: decimal numbers joined by one space  e.g. "2 1"
          (numbers the answerer does not know included)
direction "caller" for frames the calling device sends,
          "callee" for frames the answering device sends
call_id   the call's id (a ULID), as in the signalling
```

- The calling device encrypts with `k_dir("caller")` and decrypts with `k_dir("callee")`; the answering device the
  reverse. Each device wipes `k_call` once it has the two keys, and both keys when the call ends.
- A direction key is 32 bytes for every suite: it is key *material* for the suite's frame-key derivation (§4).
- Two keys, because the frame cipher's IV holds no randomness (§6): with one key for both directions its
  uniqueness would rest on the two senders' SSRCs differing.
- (C4, VAULT-MESSAGING 0.98.0 "Video frames") **Video has two direction keys of its own**, `k_dir_video`: the same
  derivation with the suite's video label as the salt (`CallMedia.videoDirectionKey`), so audio and video never
  share a GCM key, whatever their SSRCs. A device derives all four keys before it wipes `k_call`, wipes the video
  keys when the call ends, and sets them in the same key provider under the participant ids `send-video` and
  `receive-video` (audio keeps `send` and `receive`), so a video key never overwrites an audio key. An update
  (`call.update`) changes none of the inputs.

## 4. The frame cryptor's configuration and the frame key

The media stack is `io.github.webrtc-sdk:android:150.7871.04` (AAR SHA-256 `1872dda4…c84c`); its frame cryptor is
`api/crypto/frame_crypto_transformer.{h,cc}` of `webrtc-sdk/webrtc` at `a545de45` (`m150_release`; webrtc-build's
`WEBRTC_COMMIT` for 150.7871.04) **[S]**. The same C++ is wrapped by the family's iOS/macOS, desktop and Rust
builds. (Until this version: 150.7871.01, `0a1627b1…79b0`, from `73cb8180`.)

Key provider options, fixed for every platform **[P]**:

| Option | Value | Why |
|---|---|---|
| `sharedKey` | false (per-participant keys) | one key per direction |
| `keyDerivationAlgorithm` | HKDF | not PBKDF2 (100,000 rounds for nothing: the input is a key, not a password) |
| `ratchetSalt` | the ASCII bytes of `vettid/vms/2/call-frame` | the frame-key derivation's salt |
| `ratchetWindowSize` | 0 | no ratchet: one fresh key a call |
| `uncryptedMagicBytes` | empty | otherwise a frame ending in them is played without decryption **[S]** |
| `failureTolerance` | 10 | decryption failures after which the receiver reports `DECRYPTIONFAILED` (§7) |
| `keyRingSize` | 1 | key index 0 only |
| `discardFrameWhenCryptorNotReady` | true | belt only: it concerns empty frames (§5), and upstream's `KeyProviderOptions` copy constructor does not copy it, so its value inside the provider is not determined **[S]**. Nothing here relies on it: "a sender without a key sends nothing" (§7 rule 3) rests on the missing-key path, which drops every non-empty frame whatever this option is |

One sender cryptor (on the audio sender, participant id `send`) and one receiver cryptor (on the audio receiver,
participant id `receive`); `setKey("send", 0, k_dir(mine))`, `setKey("receive", 0, k_dir(theirs))`. The participant
id only selects a key in the provider: it is not in the frame and not in any derivation **[S]**.

```
frame_key = HKDF-SHA-256(ikm = k_dir, salt = the suite's frame-key label, info = 128 bytes of 0x00, L = 16 (suite 1) | 32 (suite 2))
```

L is the key provider's `keySize` (`createFrameCryptorKeyProvider(…, keySize)`, upstream PR #302, in the library
since 150.7871.04) divided by 8: 128 for suite 1, 256 for suite 2 **[S]**, **[D]**. The library takes **any value
other than 256 as 128, without an error** (`KeyProviderOptions::frame_key_bits`) **[S]**, so the engine passes only
128 or 256 and refuses anything else (`WebRtcMediaEngine.frameKeyBits`). The AES-GCM key length picks the cipher:
16 bytes AES-128-GCM, 32 bytes AES-256-GCM **[S]**. Two consequences of the shared salt and info: for one `k_dir`,
the suite-1 frame key is the first 16 bytes of the suite-2 one; but `k_dir` itself differs between suites (the
chosen suite is in its derivation, §3), so no two calls' frame keys are related this way.

The library's ratchet (not used: `ratchetWindowSize` 0, and nothing calls `ratchetKey`) derives new material as
`HKDF-SHA-256(material, frame-key label, 128 zero bytes, L = 32)` whatever the suite, then the frame key from it with
the suite's L **[S]**, **[D]**.

## 5. The encrypted frame [S] [D]

```
header   = frame[0 .. u)                    u = clear bytes (audio: 1, for Opus the TOC byte)
iv       = BE32(ssrc) || BE32(rtp_timestamp) || BE32(rtp_timestamp - (n mod 65535))      n = per-SSRC frame counter, from 0
sealed   = AES-GCM(frame_key, iv, aad = header, plaintext = frame[u ..))                 ciphertext || 16-byte tag
out      = header || sealed || iv || 0x0C || key_index                                   key_index = 0x00
```

- It runs on encoded frames, after the encoder and before RTP packetization, so RTP headers, RTCP and DTLS-SRTP
  underneath are untouched. A frame grows by 30 bytes (12 kbit/s at 50 Opus frames a second).
- Video (C4): VP8 keeps 10 bytes of a key frame and 3 of a delta frame clear; H.264 keeps everything up to the
  first two bytes of the first slice NAL unit clear and RBSP-escapes the rest; AV1 and VP9 keep nothing clear.
- The receiver reads the IV and the key index from the frame. A frame that fails authentication is **dropped**: the
  decoder gets nothing, so the listener hears silence, never noise or clear audio.
- The two trailer bytes are not authenticated (changing them only makes the frame undecryptable) **[I]**.
- An empty frame (length 0) passes through unchanged in both directions, with or without a key: it carries
  nothing.

## 6. Properties and limits

- **Suite 1 has 128-bit frame keys.** `k_call` comes from MLKEM768X25519 (NIST category 3); AES-128 is category 1,
  so the frame cipher is the weakest part of a call's confidentiality. The owner accepted it for a first
  production release of calls (2026-10-12). The engine can do suite 2 (§2); calls use it once form 1 is retired
  (form 2's key confirmation alone is not enough: every `call.start` carries form 1 while S10-era vaults and apps
  exist).
- **The IV is deterministic.** It is unique under a key while (SSRC, RTP timestamp) does not repeat with the same
  counter value: within one RTP stream until the timestamp wraps (about 24.8 hours of Opus at 48 kHz). One key per
  direction removes the cross-sender case. **A device SHOULD end a call 12 hours after it was answered**
  (`call.end{hangup}`): the vault stops counting the call as live then, and it keeps every call well inside the
  wrap. (`CallsController`.)
- **No replay protection** at this layer (SRTP's replay window underneath covers the network; a TURN server holds
  no SRTP key) **[S]**.
- **A new offer/answer inside a call** (`call.update`, C4; VAULT-MESSAGING 0.98.0 "Changing a call") changes no
  key, peer or `call_id`. A new video sender's SSRC must differ from every earlier video SSRC of the call, or the
  call ends (`call.end{failed}`), and a call that has carried video MUST end 12 hours after it was answered (the
  video RTP timestamp wraps sooner than audio's). Its signed transcript `mu` is `CallWire.updateMessage`, signed and
  checked as a share.
- **Hostile frames.** The stack's `decryptFrame` reads the trailer and the IV by offsets from the end of a frame
  without checking its length **[I]** (not tested). Only the other device of the call can produce valid SRTP, so it
  is a possible crash by a connection the member took a call from, not a key or content exposure. To be reported
  upstream before production.

## 7. Rules for an implementation

1. **Never enable the media stack's logging.** Up to 150.7871.01 both key derivations logged the input key, the
   salt and the derived key at severity INFO **[S]**; from 150.7871.04 (upstream #311) they log sizes only, at
   VERBOSE, and the key texts are gone from the binary **[S]**. The rule stands for any version: no
   `Logging.enableLogToDebugOutput`, no injectable logger, in any build. (C0, and 2026-10-23 on 150.7871.04: no key
   in `logcat` with logging off **[D]**.)
2. **Both cryptors are created and enabled before any SDP is applied**, and never disabled during a call: a
   disabled cryptor passes clear audio in both directions **[S]**. A sender cryptor needs its track first (it
   dereferences the sender's track) **[S]**. **No media exists outside them:** the SDP is checked to be one Opus
   audio section before it is applied (§2.1), and after the other side's SDP has been applied the device checks
   that its peer connection has exactly one transceiver and that it is the one carrying the cryptors; anything
   else ends the call as not encrypted. (An offer with a second audio section would otherwise get a receiver of
   its own, with no cryptor, whose audio plays under DTLS-SRTP alone while the encrypted section stays silent and
   reports nothing.)
   **And inside the one section, no stream without them:** a device hands the other side's SDP to its stack
   **without the `a=ssrc:` and `a=ssrc-group:` lines**. With an SSRC announced, the stack attaches the receiver's
   frame decryption to that one stream; RTP that arrives on any other SSRC of the section gets a default stream
   created with the section's *default* transformer, which is then none, and is decoded and played **[S]**
   (`pc/audio_rtp_receiver.cc` `Reconfigure`, `media/engine/webrtc_voice_engine.cc`
   `SetDepacketizerToDecoderFrameTransformer`, `MaybeCreateDefaultReceiveStream`, `AddRecvStream`, at the pinned
   commit). A vault able to rewrite the unsigned SDP's fingerprint and candidates could so pass the genuine
   encrypted audio on and add clear audio of its own. With no SSRC announced, the receiver is "unsignalled": its
   decryption is stored as the section's default and is given to the first and to every later stream **[S]**, so
   audio on any SSRC is decrypted under the call's key or dropped. Second lock: a device that ever sees more than
   one received audio stream in its statistics ends the call as not encrypted. **[D]** still to be shown on two
   phones (the test builds can leave the lines in, and can announce other SSRCs than they send on).
3. **A sender without a key sends nothing** (`MISSINGKEY`) **[S]**: the calling device, which has no key before the
   answer, therefore sends no audio until it has set its key.
4. **Media that does not decrypt under the call's keys is never played**, and the call does not continue without
   it: on `DECRYPTIONFAILED` of the receiver, on any cryptor error, or on a `MISSINGKEY` report once the keys
   have been set and media flows (the first one: with keys set it cannot be a transient state), the device ends
   the call with `call.end{failed}` and says that the call could not be encrypted. A `MISSINGKEY` before the keys
   are set is the expected state of rule 3 and ends nothing. It does not set the key again: a receiver that
   reported `DECRYPTIONFAILED` drops every further frame until its key is set **[S]** **[D]**, and with one fresh
   key a call a second attempt with the same key cannot succeed where the first did not.
5. The failure count is not consecutive: only setting a key resets it **[S]**. With a tolerance of 10 a wrong key is
   reported after about a fifth of a second of audio.

6. **A call is bound to the identity the app shows.** Before a device uses an offer or an answer it checks that
   `peer_ik` in the event is the key whose fingerprint the app shows on that connection's details
   (VAULT-MESSAGING §10.8), then the share under it; for an answer, the connection is the one the call was placed
   to, whatever the event says. An event for a connection the app does not know as active is not used.
   **What this adds:** a call cannot be bound to another key than the one on the connection's details; an event
   that names one connection and carries another's key is refused; a call from a connection that is unknown,
   pending, stale or blocked in the app is refused. **What it does not add:** protection against the member's own
   vault. The connection list, with each `ik`, comes from that same vault, as `peer_ik` does: a vault that lied
   would lie in both, consistently. That residual is the one §10.10 already states (a member's own vault is
   trusted for that member's calls). It would become a real check only if the app pinned the key itself, when the
   connection is made or when the member compares the verification code, and refused or warned when the vault
   later showed another. The app does not do that, by the owner's decision of 2026-10-12 (CALLS-PLAN §13.5 D23,
   option (c): never): a member's own vault is trusted, for calls and messages alike (VAULT-MESSAGING §2.1), so
   there is no app-side pin and no changed-key warning.
7. **The suite is fixed before the phone rings**: the callee chooses when it checks the offer, and does not ring
   for an offer with no suite it can do (§2.1).
8. **Ring time is the vault's.** A callee rings for `exp` minus the event's `ts` (both the vault's clock). An offer
   that has already expired by the phone's own clock is dropped by the session layer before any of this (the
   envelope rule of §8.4), silently for the member: a phone whose clock is more than the offer's lifetime ahead
   never rings. The app counts such drops and shows the count in its call diagnostics.
9. **Until the vault ends stale calls itself (V2, V3)** a device ends, after unlock, the calls its vault still
   holds live while the app has none. `call.list` at S10 gives neither the call's device nor its `exp`, so this is
   judged by the phone's clock against `started_at` and is right only while one app is the member's only call
   device: a C3 item (a device id and a vault time in the list, or the vault's own timer).
10. **A hang-up before a lock.** A locked vault collects nothing: the device ends a live call and waits (two
    seconds at most) for its `call.end` to be with the relay before it asks the vault to lock.

## 8. Test vectors

From vettid-vault's `testdata/vectors/calls.json` (`call_id` `01JB2Z6V9K3M4N5P6Q7R8S9T50`,
`k_call` `249a59aa1f48257c5fcf41f064b7ea6e39266b392f7f013e5416ee1a016ab528`). The values below were computed twice,
by this module (`CallVectorsTest`) and independently with Python's `hmac` and `cryptography`.

| | |
|---|---|
| offered `1`, chosen `1`: `k_dir("caller")` | `df07dfb74e30ab8b952a864b0214911649859b9d371d50cc04daa84d5c952c08` |
| … its frame key | `df487affce123283952f691628c1c2de` |
| offered `1`, chosen `1`: `k_dir("callee")` | `8e8b93784e37abb2257c2d42e47a0839e5aee933610f511c218199ebb7da637e` |
| … its frame key | `81e8788d323103611d582bd089af9be4` |
| offered `2 1`, chosen `2`: `k_dir("caller")` | `129e7ea015351c448613b72d821141780fbc2681c9562f2b47894d999c609617` |
| … its frame key (suite 2, 32 bytes; frames of the native library under this `k_dir` open under it **[D]**) | `e2637ed9e4ab88d26b3f34869104e58d355e1eb7b6c5b7d3aea521bda4fd83da` |
| offered `2 1`, chosen `1`: `k_dir("caller")` | `eb7c3d3b7c0d8d3a42b85e908c9f9dbf5b76a56a11e91d0e9138134c7328aec0` |

(C4, VAULT-MESSAGING 0.98.0 §16) The video direction keys, from form 2's `k_call`
(`fc69525bf7681cf0aa0bf2109578a36ba249fef9ea06a7f10bf6f44668d5612e`, `calls.json`'s `k_call2_hex`), and the
`call.update` signatures (`mu`, `update_sig`, `vault_sig` for seq 1, 2 and 12, with §16's negatives) are reproduced
in `CallVectorsTest`; the first two:

| | |
|---|---|
| offered `1`, chosen `1`: `k_dir_video("caller")` | `58ebe47acaf91ab3221a0bb0f8b3a11a93965015d18d061733210dc7c3173ad0` |
| … its frame key | `16a200a892d61f3462150688f4dfc6db` |

One audio frame under the first frame key: frame `78797a7b7c7d7e7f808182838485868788898a8b` (20 bytes, the first
one clear), SSRC `0x11223344`, RTP timestamp 960, counter 0:

```
iv     11223344000003c0000003c0
sealed 780a14a5d44d9ba28ccf9ad78a82e7855c69d9584297c8aef4c5bf19d8a503b6d6aae36a11223344000003c0000003c00c00
```

## 9. Edits this needed in vettid.org's documents

**Done for §2–§7:** they were lifted into VAULT-MESSAGING 0.28.0 §10.10 (normative). The list below is kept as
the record of what was asked for.

- **VAULT-MESSAGING §10.10**: a subsection "Media suites and keys" with §2–§4 (the registry, the two SDP
  attributes, one Opus audio section, the refusal rules and what each side sends, what protects the negotiation at
  S10 and the requirement before a second suite is offered, the derivation); a device ends a call 12 h after the
  answer; a `call.start` that fails after it may have left is followed by `call.end{hangup}`; "the callee gathers no candidates before answering"; "media that does not decrypt is never
  played, and the call ends `failed`"; the calling device sends `call.end{timeout}` at `exp` and the callee's
  devices do not; a device ends its own stale calls after unlock (until V2 and V3 are in the vault).
- **VAULT-MESSAGING §10 (the call key)**: `k_call` is input to the direction keys, not a frame key.
- **VAULT-MESSAGING §11.10.8**: the app learns that a release has no `calls` from `unsupported_type` to `call.list`
  (already "No list in the protocol"; say that this is the intended probe).
- **VAULT-MESSAGING §16**: `calls.json` (vettid-vault PR #67) and the vectors of §8.
- **CALLING-SERVICE §7**: items 2 and 3 replaced by §3–§6 (AES-128-GCM in the stack's format, not ChaCha20-Poly1305
  SFrame; no ratchet); the 128-bit statement of §6.
- **CALLS-PLAN §6.1**: a vault item for C2: the media suites as signed members of the shares (§2.2, last
  paragraph).
