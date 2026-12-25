# VettID for Android

The Android client for the VettID vault: a fresh rewrite (2026) of the v1 app,
following the [Android plan](https://github.com/vettid/vettid.org/blob/master/docs/ANDROID-PLAN.md)
and the vault contract in
[VAULT-MESSAGING](https://github.com/vettid/vettid.org/blob/master/docs/VAULT-MESSAGING.md).

**Status: A0–A4 done; A5 (items) and A6 (hardening) to come.** Project skeleton,
design system, component gallery and CI (A0); the protocol crypto (suite 2 with post-quantum
HPKE MLKEM768X25519, passing the vettid-vault test vectors byte for byte),
Android Keystore keys and attestation checks (A1); the relay client, the member
API's alternate channel and the typed vault client (A2,
[devstack/README.md](devstack/README.md)); onboarding, unlock, the Protean
Credential, settings and the biometric app lock (A3); connections, messages and
approvals (A4). Since then: VAULT-MESSAGING 0.10.1–0.10.5 (commit-then-reveal
SAS, connection requests, invitation URLs, a peer's decline), recovery on a new
phone (the account site's recovery QR code scanned, or the 48 characters under it
typed: VAULT-MESSAGING 0.25.0 §11.11.10, see *Recovery: typing the code*) and direct transfer, a replaced phone erasing itself, the pinned
production manifest keys A and B, the daily owner check (VAULT-MESSAGING 0.13.0 §3.6), and
the `staging` build type, which enrolls
against the staging vault service (see *Staging build*). The Items screen is a
placeholder until A5. The v1 app is preserved at the tag `legacy-v1-final` and
the branch `legacy/v1`.

## v1 scope

Enrollment, unlock, the Protean Credential and settings; connections and
messaging; items (secrets and critical secrets, per VAULT-ITEMS); a biometric
app lock. Calls, desktop/agent pairing, wallet, location and presence come later.
Minimum Android 12 (API 31).

## Building

Requirements: JDK 17 or 21 (not 25) and the Android SDK (API 37).

```bash
export JAVA_HOME=/path/to/jdk-21          # e.g. Android Studio's bundled JBR
./gradlew :app:assembleDebug              # debug APK, application id com.vettid.app.dev
./gradlew testDebugUnitTest :core:crypto:test :core:relay:test   # unit tests (incl. the §16 and relay §9 vectors)
./gradlew detekt :app:lintDebug           # static analysis
./gradlew :app:assembleFossRelease        # R8-minified, unsigned production release APK, no Google code (see "F-Droid build")
./gradlew :app:assembleDevStack           # debug app pointed at the local dev stack
./gradlew :app:assembleStaging            # R8-minified app for the STAGING vault service
./gradlew :app:checkStagingApk            # the staging APK carries only its own environment
./gradlew :app:checkFossReleaseApk        # the production APK: only its own environment, nothing of Google
```

Production ships one APK, the `foss` release (owner decision 2026-12-12): signed by VettID, published on
F-Droid and at https://vettid.org/download/, the same bytes from both. The `full` distribution (Google push) is
built for debug, devStack and staging; it has no release variant, so no `full` release APK can be built.

The local dev stack (vettid-vault's integration stack plus a vaultctl peer)
and the instrumented tests against it are described in
[devstack/README.md](devstack/README.md).

Debug builds install next to a release build (`.dev` suffix) and include a
component gallery (drawer → Component gallery). Release builds are signed
outside this repository; no signing material is ever committed.

### Staging build

The `staging` build type is release-like (R8, not debuggable, no debug tools or
`:core:testing`) and talks to the staging vault service: the member API at
`https://account.staging.vettid.org`, the manifest at
`https://staging.vettid.org/.well-known/vettid/pcr-manifest.json` pinned to the
staging manifest key (`ManifestKeys.STAGING`, key_id `e9b3a403423120ac`), the
real AWS Nitro root and the production relay. It shows "VettID Staging" as its
name, `-staging` in the drawer's version line and `staging` under Settings →
attestation → Environment. Its launcher icon, like the debug and dev-stack
builds', carries a white band across the bottom (`app/src/nonProduction`; the
production icon is the brand kit's, unmarked).

The staging build's application id is **`com.vettid.app.staging`**
(`applicationIdSuffix ".staging"`; ANDROID-PLAN 0.1.35 §5, VAULT-MESSAGING
0.26.0 §11.10.8), from the build that goes with staging release S10: staging
images accept device attestation from exactly that package, signed with a
staging key, and production images from `com.vettid.app`. The staging and the
production app therefore install side by side on one phone: nothing is shared
between them (every provider authority and declared permission is under the
application id, the notifications' intents are explicit, `push.register` sends
the application id as `app_id`). What follows the id:

| | release | staging |
|---|---|---|
| Application id | `com.vettid.app` | `com.vettid.app.staging` |
| Same-device setup link (App Link) | `account.vettid.org/vault/enroll/` | `account.staging.vettid.org/vault/enroll/` only (`vettidAccountHost`); verified by `https://account.staging.vettid.org/.well-known/assetlinks.json`, which names `com.vettid.app.staging` |
| Invitation links (`relay.vettid.org/connect`, `vettid://connect`) | verified App Link | claimed, not verified (the relay's statement names production's package): the relay's page opens, and Android asks which app when both are installed |
| Firebase app (`vettidFcm<Type>ApplicationId`) | none: the release is `foss`, which has no Firebase | the staging project's Android app registered for `com.vettid.app.staging` |

`checkStagingApk` fails unless the staging build's merged manifest has that
id, authorities and permissions under it, and the staging account site as its
only account App Link host; `checkFossReleaseApk` holds the release build to
`com.vettid.app` and `account.vettid.org` the same way
(`:app:check<Variant>ApplicationId`). Debug builds keep `com.vettid.app.dev`
and the dev-stack build `com.vettid.app.devstack` (the dev stack's device
policy names those two). The staging id is never published to a store.

A staging build with the old id (`com.vettid.app`) is, to Android, another
app: no update carries its vault to the new build. It keeps unlocking its
vault and can approve the move to S10, but on S10 it can no longer enroll,
receive a transfer or register a recovery. Per vault: move it to S10 with the
old build, install the new build beside it (do not uninstall the old one
first), attach the vault to the new build by a direct transfer (another
phone), a recovery (the code typed or scanned) or a new enrollment, then
uninstall the old build (VAULT-MESSAGING §11.10.8, "Moving the existing
staging vaults").

It is signed from a properties file outside the repository, by default
`~/.vettid/staging-signing.properties` (another path: `-PvettidStagingSigning=<path>`):

```properties
# Absolute, or relative to this file's directory.
storeFile=<keystore path>
# The passwords may be left out and set in the environment instead:
# VETTID_STAGING_STORE_PASSWORD, VETTID_STAGING_KEY_PASSWORD.
storePassword=<...>
keyAlias=<...>
keyPassword=<...>
```

```bash
adb -s <serial> uninstall com.vettid.app.staging   # only if another signature is installed
ANDROID_SERIAL=<serial> ./gradlew --max-workers=2 :app:installStaging
```

Without the file the staging APK is built unsigned (as in CI) and there is no
`installStaging` task.

### Signer binding

From VAULT-MESSAGING 0.27.0 (§11.7.1; ANDROID-PLAN 0.1.36 §7) each vault is
bound to the signing certificate of its app, which the enclave reads from the
key attestation. Production ships only VettID-signed APKs (F-Droid and direct
installs, the same `foss` APK); the vault names the class (`vettid`,
`google_play` for a Google-signed install, `development`) and the app supplies
the words, the Google Play ones kept for any such install a vault knows.

- **The chain at unlock.** A vault enrolled before 0.27.0 has no recorded
  signer. The app sends the device key's certificate chain in the unlock's
  `device_assertion.chain` (the same certificates as at attestation, read from
  Android Keystore: `Attester.chain()`, `DeviceAttestationKey.chain()`) at
  every unlock until its own `device.list` entry shows a `signer`
  (`VaultDevice.signerSeen`, kept with the device state, false again after
  every new attestation, and false again after an unlock answered
  `signer_refused`: a host can serve a header from before the binding, so the
  next unlock carries the chain whatever `device.list` showed earlier). Never
  on a release approval; not part of any signing string; a chain that would
  not fit the request is left out.
- **`signer_refused`** is an unlock result of its own (`UnlockAttempt.SignerRefused`):
  not a wrong PIN, no count and no wait. The unlock screen says "This vault no
  longer accepts this installation of VettID. Update the app, or recover your
  vault with a current version." and offers "How to recover your vault".
- **Settings → Vault status** shows "Installed from: Google Play (signed by
  Google)", "Installed from: F-Droid or direct (signed by VettID)" or
  "Development build"; tapping it explains the two versions and shows the
  certificate's digest. No line when the vault reports no signer.
- **A transfer to an app with another signer** (`device.transfer.pending`
  with `signer_changed`): the old phone names the change before the PIN, with
  Continue and Cancel, and the approval carries `signer`. `signer_unconfirmed`
  (nothing spent or counted, the transfer still open) shows the confirmation
  and retries with the same UTK.
- History and the notifications name `device.signer_bound`,
  `device.signer_changed` and `device.signer_refused` in words.

The vault relies on Android Keystore returning later the chain it returned at
attestation (same leaf key, same serial numbers). On a phone,
`ANDROID_SERIAL=<serial> ./gradlew :core:keystore:connectedDebugAndroidTest`
(`theKeystoreReturnsTheSameChainLaterThatItReturnedAtAttestation`: byte for
byte after signing, through a new `KeyStore` instance and a new key object)
and `:core:altchan:connectedDebugAndroidTest` (`KeystoreAttester.chain()`
against the attestation) check it within one run; they are compiled in CI and
run by hand.

**Capturing a real attestation chain** (debug only, by hand, one phone; no
vault is touched). `AttestationChainDumpTest` makes a throwaway key with the
app's own key generation (`DeviceAttestationKey.generate`: the same
`KeyGenParameterSpec`, StrongBox where the phone has it, a 32-byte challenge,
no attest-key alias), asserts that only the leaf carries the KeyDescription
extension (OID 1.3.6.1.4.1.11129.2.1.17) and that a second read of the chain
is byte-identical, writes the chain as PEM (leaf first) and deletes the key:

```bash
adb -s <serial> logcat -c
ANDROID_SERIAL=<serial> ./gradlew --no-daemon --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2g \
  :core:keystore:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.vettid.core.keystore.AttestationChainDumpTest
adb -s <serial> logcat -d -s VettIDChainDump:I    # the PEM, between the BEGIN/END VETTID ATTESTATION CHAIN lines
```

The PEM is also collected from the phone into
`core/keystore/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/<device>/vettid-attestation-chain.pem`.
A certificate chain is public data; the test logs and writes nothing else of
the phone. The test installs and removes only the module's own test package
(`com.vettid.core.keystore.test`), never the app.

Binding an existing vault by its chain cannot be observed on the staging
phones: the vaults enrolled before S10 belong to the build with the old
application id, whose chain names the old package (the enclave would answer
`attestation`, so that build must not send one, and it does not: it predates
this code), and every vault the `com.vettid.app.staging` build holds was
attested on S10 or later and is bound from the start. What a phone shows
instead: after enrolling, transferring or recovering to the new build, the
first unlocks carry the chain (the vault ignores it for a bound key) and
succeed, and Settings → Vault status then shows the "Installed from" line. An
unlock answered "This phone could not be verified" there would mean a chain
was judged and failed.

### Google push

Settings → App → Notifications offers three modes: the on-phone service (the
default), **Google push** and Off (`docs/ANDROID-PLAN.md` §4 "Notification
modes" in the vettid.org repository). Google push uses Firebase Cloud Messaging
for wakes that carry no content: the app sends its push token to the member's own
vault (`push.register`), the vault asks the VettID push gateway for a wake, and
on a wake the app collects from its relay and decrypts on the phone as the
on-phone service does. The app never talks to the gateway.

Registration has two steps (PUSH-GATEWAY 0.5.0, VAULT-MESSAGING 0.30.0 §14.1):
`push.register` may answer `pending`, the gateway then pushes a data message
`{"c": "<code>"}` to the token, and the app returns the code to its vault with
`push.confirm` within 10 minutes. That message is not a wake (nothing is
collected or shown), and the code is never logged or stored on disk. Until the
registration is confirmed, the on-phone service keeps running. The `foss` build
receives no push, so it never registers and never sees a challenge.

There is no `google-services.json` and no Google Services Gradle plugin. A build
gets Google push from four **Gradle properties per build type** (the values of
the Firebase console's app settings; they identify the app and are not secrets,
but they are not committed):

| Gradle property (`<Type>` = `Debug`, `DevStack`, `Staging`, `Release`) | Firebase option |
|---|---|
| `vettidFcm<Type>ApplicationId` | the app's Firebase application id (`1:…:android:…`) |
| `vettidFcm<Type>ProjectId` | the project id (`vettid-staging`, `vettid-prod`) |
| `vettidFcm<Type>ApiKey` | the Android API key |
| `vettidFcm<Type>SenderId` | the sender id (project number) |

Set them in `~/.gradle/gradle.properties`, with `-P` on the command line, or in
CI as secrets exported as `ORG_GRADLE_PROJECT_<property>` environment variables
(for example `ORG_GRADLE_PROJECT_vettidFcmStagingProjectId`). All four of a build
type or none: a partial set fails the build. Staging and production use separate
Firebase projects (PUSH-GATEWAY §10.4); `checkStagingApk` fails if the staging
APK carries the `Release` properties' application id. No build uses the
`Release` properties for Firebase (the release is `foss`, which has none):
`checkStagingApk` reads `vettidFcmReleaseApplicationId` only to forbid it, and
a partial `Release` set still fails the build.

**Without the properties** (the default, and CI today) the build is as before:
Google push is shown as "Not available yet", Firebase is never initialised, its
push receiver and services are disabled in the manifest, and nothing contacts
Google. With them, Google is first contacted when the member chooses Google push.
On a phone without Google Play services (GrapheneOS without sandboxed Play) the
choice reads "Needs Google Play services, which this phone does not have".
If Google push was chosen and stops being usable (Google Play services disabled,
removed or outdated, or an update to a build without it), the on-phone service
runs instead, the status line reads "Google push is not available on this phone,
using the on-phone service", and the vault is told to drop the registration when
it next opens. The choice stays Google push and registers again by itself once
the push service is back.

Google push exists in the `full` distribution only, which production does not
ship (staging and test builds have it); the `foss` distribution (see
*F-Droid build*), the production release, has no Firebase at all. In `full`, only `firebase-messaging` is linked (`:core:push-fcm`): no Analytics, no
Crashlytics, no `FirebaseInitProvider`, automatic token creation and delivery
metrics export off. `./gradlew :app:check<Variant>PushManifest` (run by
`checkStagingApk`; `checkFossReleaseApk` runs the `foss` one, which allows
nothing of Firebase) fails if a merged manifest carries
anything of Firebase or Google beyond that.

### Calls and the call-test build

Voice calls between connections are in every build, release included (owner decision 2026-11-14): the call code,
the media stack (each native library as pinned) and the call permissions (`:app:check<Variant>Calls`, run by
`:app:checkFossReleaseApk` and `:app:checkStagingApk`). Every vault the app opens has calls
(the app requires the vault's current release), so calls show while the vault is open on this phone and no release
update is required; a locked vault shows no call button, Call or calls row. The keys and the frame format are in
[docs/calls/CALL-MEDIA.md](docs/calls/CALL-MEDIA.md).

**The call-test build** is a staging build that can break the rules of calls on purpose, so that two phones can
show that the other side refuses it (`MediaFaults`: leave the other side's SSRC lines in, announce other SSRCs than
the ones sent on, send unencrypted, a wrong send key; and the experimental post-quantum DTLS trial). It is never the
staging app members get:

```
./gradlew :app:assembleStaging :app:checkStagingApk \
    -PvettidCallsTest=true -PvettidCallsTestChecked=true \
    -PvettidStagingSigning=$HOME/.vettid/staging-automation-signing.properties
```

writes `app/build/outputs/apk/full/staging/app-full-staging.apk` (application id `com.vettid.app.staging`, version
name ending `-staging-callstest`), and the check prints

```
app-full-staging.apk: CALL-TEST build, signers [2fed27b72746797a931fd414ff3dac4cd969fa0c2ff36209ae05365f580014f2]
```

- Without `-PvettidCallsTestChecked=true` the same command fails ("… is a CALL-TEST build …"): an ordinary
  `checkStagingApk` never passes one. Without `-PvettidCallsTest=true` it prints `not a call-test build`.
- Signed with any other key than the automation key (the staging channel's `development` signer) it fails; unsigned
  (no properties file) it passes.
- **The switches stay as they were set**: across calls, and across a lock and unlock (they are reset only by
  "All off" and by the end of the process). Tap "All off" between tests, on both phones.
- In the app: a red banner on every screen ("VettID call tests (test build)…") opens the test screen. Its switches
  work only after an unlock at which the vault reported this app's signer class as `development`; until then, and
  with any other signer, they are refused. The manifest's `com.vettid.app.CALLS_TEST` meta-data is `true`.

### Recovery: typing the code

A new phone that cannot scan the account site's recovery QR code takes the code
typed (VAULT-MESSAGING 0.25.0 §11.11.10, ANDROID-PLAN 0.1.33): **Type the code
instead** on the recover screens. The site shows 48 characters in 12 groups of
four: a 12-character locator from the member API, the 32-character code and 4
check characters.

- `RecoveryCodes` (`:core:altchan`) normalizes the input (case, spaces, hyphens,
  I and L as 1, O as 0; a U or any other character is refused in the field, never
  guessed) and computes the check characters; `TypedRecoveryCode.parse` verifies
  them with the app's own built-in member API origin. A string that fails is
  never sent and is not a wrong code; it also catches another environment's code
  (a staging code in the production app). The §16 vector is in `RecoveryTypedTest`.
- `MemberApiClient.recoveryClaimByLocator` posts `{locator, app_key}` to
  `/api/vault/recovery/claim`, signed with an empty `vault`; the answer names the
  vault and the recovery, and with the typed code that is the `RecoveryCode` a
  scan gives. From there on (`VaultManager.registerTypedRecovery`) it is the
  scanned path: register, PIN, credential password, the same texts and the same
  count of wrong codes.
- The entry lives in the view model only (never saved state, disk, logs or the
  clipboard: the field offers no copy or cut) and its screen sets `FLAG_SECURE`
  while it is shown (`SecureWindow`, `:core:ui`); no other screen does.

### F-Droid build

The app is built in two **distributions** (a product flavour dimension,
`distribution`), with the same application id, version and source:

| | `full` | `foss` |
|---|---|---|
| For | staging and test builds (Google push); no release | production: F-Droid and direct download (owner decision 2026-12-12) |
| Google push | linked (`:core:push-fcm`: Firebase Cloud Messaging, Google Play services' availability check, WorkManager), off unless the build has the Firebase options | not in the build |
| Build types | debug, devStack, staging | release only |
| Release APK | none (no release variant) | `app/build/outputs/apk/foss/release/app-foss-release-unsigned.apk` |

```bash
./gradlew :app:assembleFossRelease :app:checkFossReleaseApk
```

The `foss` APK contains **no Google proprietary code**: no Firebase, no Google
Play services, no datatransport, no Play library, no WorkManager, no
`c2dm` permission and no Google component in its manifest. Notifications reach
the phone through the **on-phone service**, which is complete in this build;
under Settings → App → Notifications, *Google push* is shown disabled with
"Not available in this build of VettID, which contains no Google software."
Everything else is the same code.

`checkFossReleaseApk` fails the build if that stops being true. It reads the
variant's resolved dependency graph (any module of `com.google.firebase`,
`com.google.android.gms`, datatransport, Play, ML Kit, install referrer,
billing, or `androidx.work`), the APK's dex (classes of those packages, the
push permission's name), the APK's file list (the `firebase-*.properties` and
`play-services-*.properties` those libraries ship) and the merged manifest (any
`com.google.*` permission, component, registrar, package query or intent
action). One Google name is allowed in the dex: the string
`com.google.android.gms.org.conscrypt`, which OkHttp (Apache-2.0) carries to
look for a TLS provider by reflection; it is no Google code.

How the two are kept apart:

- `app/src/full` and `app/src/foss` each hold a `DistributionApplication` (the
  application's base class; WorkManager's configuration in `full`) and a
  `DistributionModule` (Hilt: the `PushProvider` and what runs for it at
  start). `foss` binds `NoGooglePushProvider` (`:core:notify`), whose
  availability is `NOT_IN_THIS_BUILD`. Firebase's manifest entries are in
  `app/src/full/AndroidManifest.xml`.
- `:core:push-fcm` is the only place that names the Google libraries (their
  coordinates and versions are in its `build.gradle.kts`, not in the version
  catalogue), and only `fullImplementation` depends on it. `settings.gradle.kts`
  includes the module only if its directory exists, so an F-Droid build can
  delete `core/push-fcm` before building and has no proprietary coordinate left
  in the tree.
- Only `fossRelease` exists of `foss` (`androidComponents.beforeVariants`):
  debug, devStack and staging are `full` only, so nothing is built or tested
  twice. The `full` tasks keep their earlier names through aliases
  (`:app:testDebugUnitTest`, `:app:lintDebug`, `:app:installStaging`,
  `:app:connectedDevStackAndroidTest`, …), and `checkStagingApk` is the `full`
  check as before. There is no `full` release (owner decision 2026-12-12):
  production ships `foss` alone, and CI checks that no task of the `full`
  release exists (`:app:assembleFullRelease` is not found).

**Reproducible builds.** F-Droid is to publish the APK that VettID signs,
after building the same commit itself and finding its own APK identical apart
from the signature (owner decision 2026-10-11). The vault accepts an app only
if its signing certificate is one the vault release pins (`android_signers`),
so an APK signed with F-Droid's own key could not open a vault; with this route
the F-Droid APK has VettID's signature, from a key that only VettID holds.
The direct download is that same signed APK, so F-Droid and direct installs
update each other; production ships no other APK (owner decision 2026-12-12).
For that:

- The unsigned `fossRelease` APK must be the same bytes wherever it is built.
  It is, for a given JDK and commit: no build time, path, user, locale or time
  zone goes into it, the release build types carry no
  `META-INF/version-control-info.textproto` (`vcsInfo.include = false`: its
  content depends on how the source was checked out), and there is no
  dependency metadata block (`dependenciesInfo`, off for the APK and the
  bundle). Check it with two clean builds:
  `./gradlew --no-build-cache :app:assembleFossRelease` in two fresh clones,
  then `sha256sum` the two APKs. Build releases with **JDK 21**, as the recipe
  does.
- Each release is a tag `v<versionName>` on the commit that sets `versionCode`
  and `versionName` in `app/build.gradle.kts` (literals: F-Droid's update check
  reads them from the tag).
- The **signed** `foss` APK of each release is published at a stable URL (a
  GitHub release asset, `vettid-<versionName>-foss.apk`). It is signed outside
  this repository, like every release, with a certificate the production vault
  release pins.
- **Before signing, the release log gate:** `./gradlew :app:checkReleaseLogPinned`
  must pass on the release's commit (see "Release log pins" below). While it
  fails, the release is not signed.
- **Sign it so that only a signature is added.** F-Droid checks the APK by
  copying the signature from VettID's APK onto its own unsigned build
  (`apksigcopier`) and verifying the result. That works only if signing added
  nothing but the signature. By default `apksigner` re-pads the entries' local
  headers to its own alignment, which moves every offset, so F-Droid's copy no
  longer verifies. The unsigned APK is already aligned (4 bytes, and 16 KB for
  the uncompressed native libraries: `zipalign -c -P 16 4` passes), so sign with
  the alignment kept, and without the v1 scheme (minSdk 31 doesn't need it):

  ```bash
  apksigner sign --alignment-preserved --v1-signing-enabled false \
    --ks <the release keystore> --out vettid-<versionName>-foss.apk \
    app/build/outputs/apk/foss/release/app-foss-release-unsigned.apk
  ```
- **Check before publishing,** as F-Droid will. Build the tag again in a fresh
  clone (`rm -rf core/push-fcm` first, as the recipe does), then compare the
  signed APK with that unsigned build:
  `apksigcopier compare vettid-<versionName>-foss.apk --unsigned <fresh>/app-foss-release-unsigned.apk`.
  Run it where Python links classic zlib (for example a `debian:trixie`
  container with the `apksigcopier` and `apksigner` packages). A Python built
  with zlib-ng (Fedora) cannot tell the deflate level of the signature's files
  and fails with "Unsupported compresslevel" whatever the APK.
- **Checked on 2026-11-05 at `fae8270a`:** two clean builds in different paths,
  one with its own Gradle home and without `core/push-fcm`, gave the same
  unsigned APK (sha256 `7e2cc3f313e3ce32f66dbc86d5d39d7bfd6eff0f94dd0a7fd8095caae505d52b`). A copy signed with a throwaway key
  using the command above passed `apksigcopier compare` against the other build;
  signed with `apksigner`'s defaults it did not.
- **Checked in F-Droid's build environment on 2026-12-12 at `4f413db3`:** the
  draft recipe, run as fdroiddata's CI runs `fdroid build` (its
  `buildserver-trixie` image, fdroidserver at the commit that CI pins,
  `fdroid build --test --refresh-scanner --on-server`), built the foss release
  and passed the scanner. Its unsigned APK and a local build of the same
  commit (`rm -rf core/push-fcm`, Temurin 21.0.12; the image has Debian's
  21.0.13) were the same bytes (sha256
  `5d9829eb9b4f677167cd426928e1628b7e2a45f34c7827d91c131ce1af4a3669`), and the
  local build signed with a throwaway key as above passed `apksigcopier compare`
  against F-Droid's. Production's release log is not pinned yet, so for this
  test only the commit had the release builds' dependency on
  `checkReleaseLogPinned` removed; nothing else changed. Once production is
  pinned, the recipe builds the release commit as it is.
- **Checked on 2026-12-25 at `184c9767`, `staging` only:** two clean builds of
  `:app:assembleStaging` gave the same unsigned APK, byte for byte (sha256
  `542737db169e0666fe5990676dfb59ccab8a414462a8c671b199dd350ce0732d`, 109,875,864
  bytes, no `version-control-info.textproto`). **What this shows:** that the
  release-like build (R8, the calls and map native libraries, the pinned
  libwebrtc AAR that `:core:calls` checks by its sha256) does not depend on the
  path, user, umask, time zone, locale or Gradle home it is built with.
  **What it does not show:** that the `fossRelease` APK of a signed release tag
  is reproducible. The release log gate refuses a `fossRelease` build outside
  CI while production is unpinned, and this check left the gate as it is; the
  first production release's tag is to be checked as above, then recorded here.
  How it was built:
  - each build in a fresh clone of the commit, with nothing changed, in its own
    container of F-Droid's `registry.gitlab.com/fdroid/fdroidserver:buildserver-trixie`
    image (digest `sha256:dee12d536b891127ee984a699ce6542486f652b740f9f8ed56a9fa5b9c8a2bf2`),
    Debian's OpenJDK 21.0.13 (`JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`),
    the Android SDK mounted read-only (platform `android-37.0`, AGP's default
    build tools), Gradle 9.8.0 from the wrapper and AGP 9.4.1;
  - `./gradlew --no-daemon --no-build-cache --max-workers=2 :app:assembleStaging`
    with an empty `GRADLE_USER_HOME` each time, then `sha256sum` of
    `app/build/outputs/apk/full/staging/app-full-staging-unsigned.apk`;
  - build one as root in `/build/vettid`, `TZ=UTC`, `LANG=C.UTF-8`; build two as
    an unprivileged user in `/home/someone/work/deeper/path/vettid-android`,
    `TZ=Pacific/Chatham`, `LANG=de_DE.UTF-8`, umask `0002`;
  - the staging APK is unsigned when the staging signing file is not there, as
    in these containers.
- The draft F-Droid metadata is [docs/fdroid/com.vettid.app.yml](docs/fdroid/com.vettid.app.yml)
  (`Binaries`, `AllowedAPKSigningKeys`); it has not been submitted.

### Release log pins

The app checks each signed release manifest against the public release log
(VAULT-MESSAGING §11.10.1, ANDROID-PLAN §4 "The release log check") with the
values each channel pins in `ReleaseLogPinned` (`:core:attestation`): the
channel's Rekor host, its TrustedRoot and its cutover serial. Production is not
pinned yet, so no build runs the check, and:

- `./gradlew :app:checkReleaseLogPinned` fails, naming what is missing, unless
  all of these hold: `ReleaseLogPinned.PRODUCTION` is set,
  `PRODUCTION_FROM_SERIAL` is 1, `PRODUCTION_PINNED` is true, and production's
  TrustedRoot is packaged (`core/attestation/src/main/resources/release-log/production/trusted_root.json`)
  and lists `https://rekor.sigstore.dev` (so another channel's root fails).
  Its self-test, `:app:checkReleaseLogGateSelfTest`, runs first: the gate's
  rules must pass a pinned fixture and refuse unpinned ones
  (`tools/release-log/fixtures/`).
- **Each packaged root is vettid.org's, byte for byte.** CI runs
  `tools/release-log/check-roots.sh` against vettid.org `master`: every
  tracked `release-log/<channel>/trusted_root.json`, whatever it holds, and
  every other tracked file that holds a TrustedRoot (whatever its name or
  extension; a `"tlogs"` member found in its text, UTF-8 or UTF-16, with `\u`
  escapes, HTML character references and backslashes before a quote read, so
  also in a Kotlin or Java string or an XML resource), outside test source sets
  and the check's own fixtures (`tools/release-log/fixtures/`), must be a
  `release-log/<channel>/trusted_root.json` and a file of vettid.org
  `vault/release-log/<channel>/` (another channel's root, one byte off, a
  damaged root, a root anywhere else, a tracked symbolic link or missing file,
  or a repository git cannot list fails; `check-roots-selftest.sh` shows each).
  Archives (jar, aar, zip, gzip) are not opened: the APK check below covers
  what an APK carries.
- **The pinning change** also adds, as required:
  - a unit test that `ReleaseLogPinned.PRODUCTION`'s root is the packaged
    file, byte for byte (the gate checks the source and the file, not the value
    built from them);
  - an APK check, run on every release APK the way `checkFossReleaseApk` is: the
    APK's Java resource `release-log/<channel>/trusted_root.json` for the
    channel it is built for must be, byte for byte, that channel's file of
    vettid.org `vault/release-log/<channel>/`, and the APK must carry no other
    TrustedRoot (another channel's, or one anywhere else, also inside an
    archive). It is tested with APK fixtures: one with the right root passes;
    one with the other channel's root, one with no root and one with an extra
    root elsewhere fail. The source check above does not show what an APK
    carries.
- **Every release build depends on it** (`fossRelease`, the only one:
  `:app:assembleRelease`, its bundle and the release unit tests), so a
  release build of an unpinned
  production fails, here, on a release machine and on F-Droid's build server
  alike.
- Run it again before signing the `foss` APK, the one production ships (F-Droid
  publishes it and it is the direct download; VettID signs it: see the F-Droid
  steps above). While it fails, no production build is signed or shipped.
- CI builds the production release (`fossRelease`) without it and runs it alone, requiring that
  it fails with that message; once production is pinned, the same change
  makes CI require it to pass.
- `checkFossReleaseApk` and `checkStagingApk` fail an APK
  that carries any of the check's TEST-ONLY values (the synthetic TrustedRoot
  and public keys of `core/attestation/src/test/resources/release-log/synthetic`,
  in raw, base64, base64url and hex forms, and as PEM text).
- `-PvettidAllowUnpinnedProduction=true` is for CI's own command line only: the
  build fails if a `gradle.properties` (the Gradle user home's, the
  project's or the app's), the environment or a system property also sets it.
- **"Get the update"** (ANDROID-PLAN 0.1.153), the button under "Update the
  app", opens an address built into the build (`Endpoints.updateDirect`,
  `updateFdroid`; `UpdateSource` in `:core:data`): every staging build
  `https://vettid.org/download/staging/`; a production build installed by
  `org.fdroid.fdroid` or `org.fdroid.basic` `https://vettid.org/fdroid/`
  (0.1.156), vettid.org's page listing its two F-Droid sources, F-Droid proper
  and VettID's own repository, since the installer is the same for both; any
  other production build `https://vettid.org/download/`. No Play branch. The
  pull request that pins a channel checks that each of its addresses serves, or
  is set up to serve, that channel's application id under VettID's signer; the
  release procedure checks the first pinned release at each address before it
  is announced; and before a change to the release list or the log's pins
  leaves installed builds unable to check it, every address they open already
  serves a newer build (same application id and signer, higher `versionCode`)
  that can. For `https://vettid.org/fdroid/`, serving means VettID's own
  F-Droid repository's signed index lists the build under VettID's signer and
  its APK downloads, and the page carries that repository's add link with its
  fingerprint, the step that makes it the app's preferred repository, and the
  direct APK at `https://vettid.org/download/`; F-Droid proper listing the
  build is not a condition.

The listing texts and five phone screenshots are in `fastlane/metadata/android/en-US/`, drafted and
awaiting owner approval. The screenshots are the debug app's screen catalog (`--es vettid.start
screen:<name>`, sample data only, light theme, the status bar in demo mode): `messages.conversation`,
`connections.detail`, `items`, `approvals.critical`, `calls.in_call`.
F-Droid reads the listing from that directory (`title.txt`, `short_description.txt` of at
most 80 characters, `full_description.txt`, `images/icon.png`,
`images/phoneScreenshots/`, `changelogs/<versionCode>.txt`).

## Layout

| Module | Contents |
|---|---|
| `:app` | Activity, navigation shell (drawer + type-safe routes), DI root; debug-only gallery in `src/debugTools`; the `devStack` and `staging` build types; the `full` and `foss` distributions (`src/full`, `src/foss`) |
| `:core:ui` | Theme (navy + gold, light/dark), typography, shapes, spacing, components |
| `:core:crypto` | Suite 2 crypto, envelopes, sessions (A1) |
| `:core:keystore` | Android Keystore keys, biometric-gated app-data key (A1) |
| `:core:attestation` | Nitro + Android key attestation (A1) |
| `:core:relay` | Relay client, RELAY-PROTOCOL 0.5.0 (A2; pure JVM) |
| `:core:altchan` | Member API (session, vault routes, recovery) and the alternate channel (A2) |
| `:core:vault` | Typed vault client: sessions, envelopes, outbox, credential, one function per §10 type (A2) |
| `:core:data` | Encrypted local storage, the vault session; repositories and caches (A2–A5) |
| `:core:notify` | The notification modes: the on-phone service, channels, the `PushProvider` interface, the registration with the vault |
| `:core:push-fcm` | Google push (Firebase Cloud Messaging): the `full` distribution only (staging and test builds; production does not ship it), the only module with Google code |
| `:core:calls` | Calls (CALLS-PLAN phase C1, in progress): the media stack (`io.github.webrtc-sdk:android`, pinned by SHA-256) behind `MediaEngine`, the call state machine, the signalling on the vault (`VaultCallSignalling`), audio routing, the call service and `CallsController`. In every build, release included; `:app:check<Variant>Calls`. The keys and the frame format: [docs/calls/CALL-MEDIA.md](docs/calls/CALL-MEDIA.md) |
| `:core:chain` | Wallet W1 (ANDROID-PLAN §4 "Wallet"): the Bitcoin side on ACINQ bitcoin-kmp (pinned by SHA-256, `checkChainArtifacts`): watch-only accounts from the vault's descriptors, the vault's PSBT signing policy on the phone (`PsbtInspector`), the PSBT builder, with no bitcoin-kmp type in its public surface. Conformance with the vault: `VaultConformanceTest` on vectors generated from vettid-vault. The chain source (W1b, "The chain source"): `EsploraClient` (tip, block hashes, an address's or script hash's totals, transactions with Esplora's paging, unspent outputs, raw transactions, `/fee-estimates`, `POST /tx` with typed refusals; the fixed User-Agent, no cookies, cache or credentials, redirects refused, a time and size limit per call, no logging), `ChainServerUrl` ("Use my own server": `https` only, no credentials), the genesis check before a server is saved (`Genesis`: mainnet, testnet3, testnet4, signet), `ChainServers` (one server per network in the encrypted file `chain-servers.bin`, wired by `app/src/wallet` `WalletModule`; defaults mempool.space for signet and testnet4; mainnet and testnet3 not offered; regtest only in devStack from `WALLET_REGTEST_ESPLORA`, `-PdevStackEsplora`; read from the file each time, nothing kept in memory; block 0 checked again once per session before the first lookup, `ChainServers.access`). **Not in production builds**: linked into debug, devStack and staging only; `:app:check<Variant>Wallet`; `-PvettidWalletInRelease=true` for the F-Droid check |
| `:core:wallet` | Wallet W1c (ANDROID-PLAN §4 "Wallet"; VAULT-MESSAGING §10.18): the vault's wallets in memory only (`WalletsManager`: `wallet.list` once per unlock, cleared when the vault is locked or held and at a wipe, `sync.event wallet.*`), create (`wallet.create`, then `item.reveal` of the new item with the same password; `RevealedPhrase` in a `CharArray`), delete (`item.delete`), receive (the newest issued unused address, else `wallet.address.new`), and the look-up: the app's own derivation checked against `wallet.address.list` first (`AddressCheck`; any difference stops it), both accounts' receive and change chains to the vault's next index or the last used one plus a gap of 20, totals from the chain server (`ChainSource` over `ChainServers.access`), funded addresses reported with `wallet.address.used` (256 per request). The backed-up flags and the legacy `testnet` labels in the encrypted `wallet-flags.bin` (`WalletFlags`). Its vault requests are `WalletApi.kt` in `:core:vault`; `:core:data` knows only `WalletAccess` (`NoWalletAccess` in production, `app/src/noWallet`); wired by `app/src/wallet` `WalletModule`, including the `WipeHook`s (`WalletWipe`: a wipe moves the generation, so a write in flight writes nothing). **Not in production builds**: linked like `:core:chain`; `checkFossReleaseApk` fails on `walletMarkers` (absent in release, required with `-PvettidWalletInRelease=true`) |
| `:core:testing` | TEST ONLY: dev-stack helpers and the A2 exit scenario (test configurations and `devStack` only) |
| `:feature:*` | onboarding, messages, connections, approvals, items, credential, settings; `:feature:calls` (the call screens and the test screen; like `:core:calls`, in every build) |

Features depend only on `:core:*` modules. Shared build configuration lives in
convention plugins under `build-logic/`; versions in `gradle/libs.versions.toml`.

## Licence

AGPL-3.0 — see [LICENSE](LICENSE).
