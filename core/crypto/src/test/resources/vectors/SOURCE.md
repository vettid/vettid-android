# Test vectors (copied, do not edit)

These files are copied verbatim from vettid-vault `testdata/vectors/`
(VAULT-MESSAGING 0.10.4 §16). They are the authoritative cross-implementation
vectors: the Kotlin code must reproduce every value byte for byte
(`VectorsTest` in `:core:crypto`, `ReleaseVectorsTest` in
`:core:attestation`). All keys and seeds in them are fixed, public and
TEST-ONLY.

- Source repository: github.com/vettid/vettid-vault
- Source commit (HEAD when copied): 19c03153e2ecda009f449cb26d13929f34085783
- Last commit touching testdata/vectors: 19c03153e2ecda009f449cb26d13929f34085783 (handshake.json for the 0.10.3 SAS commitment)
- Copied: 2026-10-05 (handshake.json; the other files are unchanged since 2026-10-04)

`calls.json` (VAULT-MESSAGING §10.10, CALLS-PLAN phase C1) was added later and has its own source:

- Source commit: 079cde77a4792f15812c5908d0fa51d68ee2313f (vettid-vault `main`, the merge of PR #67 "Call test
  vectors"; the file is byte for byte the one copied from the PR's commit daac0d32)
- The code it was generated through (`vms/callwire`, `vms/suite`) is identical at that commit and at the tag
  `release/staging/10` (8678752): the vectors describe what staging release 10 does.
- Copied: 2026-10-12. Checked by `CallVectorsTest` in `:core:crypto`.
- (C2, 2026-11-11) Copied again from vettid-vault PR #226 (form 2 of the shares, key confirmation, both
  members named: VAULT-MESSAGING 0.88.16, vettid.org #575), commit abb299c784ebb87d021fec87c2f8fd0958d04f83;
  byte for byte the file on `main` at its merge, 74bb8c4: the form 1 values are unchanged; it adds
  `offer_share2`, `answer_share2`, `k_call2_hex`, `label_confirm`, `k_confirm_hex`, `confirm_b64` and a relayed
  call (`relay_vault_ik_b64`, `k_call2_relayed_callee_hex`, `confirm_relayed_b64`). Checked by
  `CallForm2VectorsTest`, which also holds the §16 values.

`identity_rotate.json` (VAULT-MESSAGING §3.4 and §3.4.1, the vault's identity links):

- Source commit: d2a7c02f45f0c652d3564aceb8a0a5fed7321fb9 (vettid-vault `main`)
- Copied: 2026-12-30. Checked by `IdentityRotateVectorsTest` in `:core:crypto`, each case against the rule a device
  follows its vault's links by.

`rekey_rotations.json` (VAULT-MESSAGING §6.5 and §3.4.1, the vault's rekey after its identity key changed):

- Source commit: 4eeb1894ff6c9c4eb05577d64bcab2d32d164701 (vettid-vault `main`, the merge of PR #452)
- Copied: 2026-12-31. Checked by `RekeyRotationsVectorsTest` in `:core:crypto`, byte for byte, and its `init_*` cases by
  `VaultDeviceTest` in `:core:vault`, their links and keys in the app's own session.

`unlock.json`, `recovery.json` and `verdicts.json` (VAULT-MESSAGING 0.33.0 §11.14, release R; `verdicts.json` is
vettid-vault's `testdata/passwords/verdicts.json`) come from the **draft** vettid-vault PR #101 (release R 3/3), not
yet merged; copy them again from `main` once it is:

- Source commit: f80e968d5429c9d8165cdecdd2878460be5dc01b (branch `rel-r/3-unlock`)
- Copied: 2026-10-15. Checked by `ReleaseRVectorsTest` (the phone's unlock secret per epoch, the recovery `secrets`
  string, the recovery open's signing string) and `PasswordRulesTest` (every verdict, at the vault's floor and at the
  app's) in `:core:crypto`. The estimator's word lists in `src/main/resources/passwords/` are vettid-vault's
  `vms/recovery/common-passwords.txt` and `estimator-words.txt` at the same commit (last changed in 49525df).

`blob.json` and `attachment.json` (VAULT-MESSAGING 0.32.0 §5.5 and §10.5.1, photo attachments) have their own source:

- Source commit: 28efb96bbc6ebf16d6808be30358b207af10b4e3 (vettid-vault `main`)
- Last commit touching them: d95fb2fe65c81638b8f0bff6d05e5002549cf92d ("Attachments 1/3", vettid-vault #92)
- Copied: 2026-10-15. Checked by `BlobVectorsTest` in `:core:crypto`.

`connauth_document.json` (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents", §16 `vms/peerwire`) has its own source:

- Source commit (HEAD when copied): e135c1bcfaa74bcadcbd4cf9fed21d0a235e1e96 (vettid-vault `main`)
- Last commit touching it: 9f23d2c0cb23eb6fae04263213544e578186ff57 (vettid-vault #262, the receiver's checks and the
  document form); byte for byte the file vettid-ios copied from that commit
- Copied: 2026-11-17. Checked by `ApprovalDocumentVectorTest` in `:core:crypto` (the canonical form, `d`, the reference
  and the document-form signature) and read by `ApprovalDocumentTest` in `:core:data` (the app's checks).

To refresh: copy the files again from a newer vettid-vault commit, update the
commits above, and run `./gradlew :core:crypto:test :core:attestation:testDebugUnitTest`.
A vector that no longer matches is a stop-and-report item, never a skip.

`sha256sum` of the copied files:

```
ba4776070f7babc465d4db23f860fe998f6d7f3accab5cac8a153ff0090d3914  altchan.json
3ab4f20eebb3ec621e97d3b03705c8b3851312e99e227d423e8f0e6066887360  envelope_sealed.json
8cbf6324c294e6c99011bd3bd5f875fcd329cbe7be1e354b7be06f3c03044827  envelope_session.json
9b69503b507fd117ab3d6a66368cb60bb24e09286867921a6f473fb476fb0577  handshake.json
08fa20d793577a27196f37e9fe5f5222bbcd90e5adabc015679be3d98b47b226  hpke.json
6d7be9ba65f8426070ee54f0ea6ed84fed1e49c54eb31e09a1e177d3d5286d2f  invite.json
6025085eb23f7ce100de09389d2a087ce8384b638461bc9891cfd5ad6db44570  keys.json
29060418b258c813a8304047b826f70ec87e66ae10ea1c4e4ffc10d213eebb96  release.json
fe97dbdfcf870e1200f9292972aa5b5f78c3059c0167d883be9296f383e21c40  calls.json
0073c578252ba87960b74f6a1825b6dbb06f8762c77b7f8003d380b48c373905  unlock.json
157f89fb392ffb74f5cc76671f19b011cf8edd048faecc2ebf3a3d4b948d5eb4  recovery.json
09540a0c78b03fb03cfdee762066a9f1171419d2958798b5b4cf054f7dda66a5  verdicts.json
a890582a80e24cea9e10523f01f2f0040924aa47cd66cd8c442c0a1577e284b3  blob.json
a8d86c76b9469f26526f8238d41bd07a6b74fcce3da6035879fc5910c5f36427  attachment.json
eb5cda1bae3eadc90116f0eb615290701482fff8b03483cd5c288324cef5b496  connauth_document.json
```

`vote.json` (VAULT-MESSAGING 0.81.0 §10.19, BALLOT-PROTOCOL §8.2: the Merkle trees, the rows and the results of a vote) is
`testdata/vote/vectors.json` of vettid-vault, byte for byte; `VoteRowsTest` in `:core:crypto` reproduces the trees and the
member's row from it:

- Source repository: github.com/vettid/vettid-vault
- Source commit (HEAD when copied): 5deefac (the merge of PR #208, BALLOT-PROTOCOL 0.13.10's 24 Ed25519 cases, itself a byte-for-byte copy of
  vettid/service-vault `vote/testdata/vectors.json` at 61aca6e); sha256 9bbc4feed0f9752c7592a47f365665867e746384be950dd5ad66e76baea66a81
- Copied: 2026-11-06 (since the 2026-10-31 copy at a8a968e: `credential.cast_body` and its sha256 from vettid-vault #189,
  VAULT-MESSAGING 0.83.6, and 12 more Ed25519 cases; nothing earlier changed)
