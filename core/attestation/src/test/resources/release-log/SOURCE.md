# release-log vectors: source

Copied from vettid.org `testdata/release-log/` at commit `a5ef0b81f586becba1eccf3c206b6bb64c1d4a0c` (VAULT-MESSAGING §11.10.1, 0.99.0; VAULT-RELEASES §7.1). Do not edit: copy the directory again from a newer commit, with this file's list and sums.

Everything is copied except the TEST-ONLY private keys (`synthetic/keys/*.key.pem`), which this app never needs. The synthetic root, config and public keys are TEST-ONLY and live in test sources only; the APK checks refuse a shipped build that carries any of them.

`ReleaseLogVectorsTest` reproduces every result of `mutation/expected.json` and checks each file below against its sha256. A vector that stops matching is a stop-and-report item, never a skip.

| File | Kind | What it tests | Expected | sha256 |
|---|---|---|---|---|
| `mutation/checkpoint-extra-lines.json` | mutation-only | a checkpoint with further non-empty note lines after the root hash (signed with the rest): passes | pass | `9018451e885b74270e5b336603bbb9820e20e90d23be06488f34b5ba44be51d5` |
| `mutation/checkpoint-origin-host-prefix.json` | mutation-only | a checkpoint whose origin has the log's host only as a prefix ("rekor.vectors.test.evil - 7"), validly signed by the log key | fail: `checkpoint_origin`, `release_log_failed` | `187e48c4fa1d7eb3ff03c51b561c159d8fa76e4f76928bec8fb79768d7e140f2` |
| `mutation/checkpoint-origin-no-tree-id.json` | mutation-only | a checkpoint whose origin is the bare host ("rekor.vectors.test"), validly signed by the log key | fail: `checkpoint_origin`, `release_log_failed` | `ebb77c362578c9d17b7b5f717e8702ec112efa8d118c48dd4d5338973e45ab77` |
| `mutation/checkpoint-origin-tree-id-not-decimal.json` | mutation-only | a checkpoint whose origin's tree ID is not decimal ("rekor.vectors.test - abc"), validly signed by the log key | fail: `checkpoint_origin`, `release_log_failed` | `f1493d1e13799cabe1ec0c1e6b34ad2d4afa15ac3e38efffc0bffba4459fcaec` |
| `mutation/checkpoint-other-origin.json` | mutation-only | a checkpoint whose origin is another host's ("rekor.other.test - 7"), validly signed by the log key | fail: `checkpoint_origin`, `release_log_failed` | `49256297d883e5d240a9ce03c93f104f8804b47d377c17350122af8e3f0a1509` |
| `mutation/checkpoint-size-not-decimal.json` | mutation-only | a checkpoint whose tree size line is not decimal ("eight"), validly signed by the log key; an app that compares the size line with the proof's size before parsing it gives proof_checkpoint_mismatch | fail: `checkpoint_malformed`, `release_log_failed` | `4bf24ff152caf4ac2dffac4db11d0ebcb508840b776f0788c3180912e0503e93` |
| `mutation/checkpoint-two-signatures.json` | mutation-only | a checkpoint with two signature lines that both match the log's name and key ID (both valid) | fail: `checkpoint_duplicate_signature`, `release_log_failed` | `be0254e2ae609c60b3fdd22b3c087b04840d442aed23420af9b781d66a726e84` |
| `mutation/checkpoint-unpinned-key.json` | mutation-only | a checkpoint signed by a key the root does not list (its signature line names the log's host, with that key's key ID) | fail: `checkpoint_no_signature`, `release_log_failed` | `28ead92265b6287175ef7d5fd75d9b145446e482c5853210ac43fd8012496cba` |
| `mutation/entry-api-version.json` | mutation-only | a valid dsse entry whose body (and kindVersion) has apiVersion 0.0.2 | fail: `entry_api_version`, `release_log_update_app` | `8981cd796b7d18d0209aec3f47581b5553ea53161309f261a346992976689c67` |
| `mutation/entry-other-host.json` | mutation-only | a valid v1 entry from a log the root lists at another host (https://rekor.other.test), not the channel's | fail: `log_not_accepted`, `release_log_update_app` | `45e9f9c3165aa79d62f34b8547dee509e724197b45ddd3a1bbf7704bcf2e9ad6` |
| `mutation/envelope-keyid-and-hint.json` | mutation-only | an envelope signature with a non-empty `keyid` and a bundle `publicKey.hint`, both of which the check ignores: passes | pass | `db6c0614fdfea3a679a29b72b3cef2cf286456e46c0143af472720bd0481fce2` |
| `mutation/envelope-other-payload-type.json` | mutation-only | an envelope (and entry) with payloadType application/vnd.in-toto+json, validly signed over PAE with that type and validly logged | fail: `envelope_payload_type`, `release_log_failed` | `f0a1e2bdee79bcf070d90dd4f9bd8e600b4df55db60c702cbd2316584c3722a0` |
| `mutation/expected.json` | mutation-only | every vector's expected result | - | `fb56f857d903b0f05b6c5b12f21f3f1d07e808a562f7d99ad0ced4ef18edce17` |
| `mutation/log-key-expired.json` | mutation-only | a valid entry from a log the root lists at the channel's host, whose key's validFor.end (2025-06-01T00:00:00Z) is before the entry's integratedTime | fail: `log_key_not_valid`, `release_log_failed` | `8bcab87bcd02a634f7515898bb34788abf7e022c7c6d5ef1cd4391491b3c9ce1` |
| `mutation/log-signatures-high-s.json` | mutation-only | the checkpoint's and the SET's signatures with a high s (valid ECDSA; the spec requires low s only of `sig` and the envelope, and live log signatures can be high s): passes | pass | `f2543ab3a8add6a97ff13c67948b7b244b1265d69716b64ab764351184ea7f04` |
| `mutation/positive.json` | mutation-only | a good served document under the synthetic root and keys: passes | pass | `d522933e4cddaf4a899c08c2cd75a7dc1bb2b25298e91d66714f1b178dac3ad0` |
| `mutation/proof-other-root.json` | mutation-only | an inclusion proof that verifies to its own root at its own size, under a checkpoint of the same size with another root | fail: `proof_checkpoint_mismatch`, `release_log_failed` | `fe0d6498f8ee443e4d8339ca8bd26f1018b3d3fdc7251c1fb218cb2dcd6b294f` |
| `mutation/proof-other-size.json` | mutation-only | an inclusion proof that verifies to its own root at its own size (8), under a checkpoint of size 7 with the same root (the same path also verifies at size 7) | fail: `proof_checkpoint_mismatch`, `release_log_failed` | `623c222d7c4f1f855230bbbb6790bfc1b750fd2c2533f4a237f9e2da2b8115e1` |
| `mutation/set-other-body.json` | mutation-only | a SET, validly signed by the log key, over another body (another leaf of the same tree) | fail: `set_invalid`, `release_log_failed` | `45668a276b372e2647d710a2e5a2f626e7997b80bfa297f6affe008279588416` |
| `mutation/set-other-integrated-time.json` | mutation-only | a SET, validly signed by the log key, over an integratedTime one second after the bundle's | fail: `set_invalid`, `release_log_failed` | `1199f541dda18e4a7513d0bf28d803e8842328da8800828854cbe9c91a2219e7` |
| `mutation/set-other-log-id.json` | mutation-only | a SET, validly signed by the log key, over another logID (the other host's log's) | fail: `set_invalid`, `release_log_failed` | `99b4e8211294f5e65589d460f6d3fe0ea61a6f5c287376f2ccf1706631e20489` |
| `mutation/set-other-log-index.json` | mutation-only | a SET, validly signed by the log key, over a logIndex one above the bundle's | fail: `set_invalid`, `release_log_failed` | `21c33529f9606b3e6401bb26a1854ba9e25d1a654c740f92a2a8d325d9075e7d` |
| `synthetic/config.json` | mutation-only | the synthetic pinned values an app's test loads (TEST-ONLY) | - | `670a9a34f42b33dddb9201f62fa0d638dcc8b5306e59f187a57da2160e4bc6da` |
| `synthetic/keys/expired-log.pub.pem` | mutation-only | its public key, SPKI | - | `ea7d3babb76750c537044824638f98d8cc77e41347a561d3ccd4e3367e18d322` |
| `synthetic/keys/other-host-log.pub.pem` | mutation-only | its public key, SPKI | - | `2d3f03b3d3fac568b05529651506fbf1fd8316e3a0d52791e6b4d28780aaebaf` |
| `synthetic/keys/test-log.pub.pem` | mutation-only | its public key, SPKI | - | `644dddbd1e66a9a6efef7573185141f86848b9254a71ef44925f2e6547665df1` |
| `synthetic/keys/test-manifest.pub.pem` | mutation-only | its public key, SPKI | - | `110fbfd666ad945d269f59fb48854a182a3df7f94451be86e5f651b51a5e93da` |
| `synthetic/keys/unpinned-log.pub.pem` | mutation-only | its public key, SPKI | - | `82fa0618df999eaef9548b2bef30e10565263d694d26c5a11de6eaba8486769a` |
| `synthetic/trusted_root.json` | mutation-only | the synthetic TrustedRoot (TEST-ONLY) | - | `7fa39791539744226eb1207c73fdac75500cf909f7703462b510ad489816385c` |

## `real/`: not vectors

Public data from Sigstore, the same bytes as vettid-ios's `releaselog/` test resources. `ReleaseLogRealEntryTest` checks the log half of the release log check against them (the leaf hash, the inclusion proof, the checkpoint, the signed entry timestamp, the TrustedRoot's parsing) and their sha256s below.

- `real/rekor-entry-4287527259.json`: one entry of Sigstore's public Rekor v1 log (`rekor.sigstore.dev`), a `dsse` 0.0.1 entry by another publisher (its verifier is a certificate), fetched 2026-12-07 with `GET https://rekor.sigstore.dev/api/v1/log/entries?logIndex=4287527259`, unchanged. sha256 `d289d00b1ebda9183dfcdebd7490fc921cb01234fd1ce52a24a2d451ba03258f`.
- `real/sigstore-trusted-root.json`: Sigstore's public TrustedRoot, `targets/trusted_root.json` of `sigstore/root-signing` on `main`, fetched 2026-12-07, unchanged. sha256 `6494e21ea73fa7ee769f85f57d5a3e6a08725eae1e38c755fc3517c9e6bc0b66`.
