import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.HasHostTestsBuilder
import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("vettid.android.application")
    id("vettid.hilt")
}

// Signing for the `staging` build type: a properties file OUTSIDE the repository
// (Gradle property `vettidStagingSigning`, default ~/.vettid/staging-signing.properties)
// with storeFile, storePassword, keyAlias, keyPassword. The passwords may instead come
// from VETTID_STAGING_STORE_PASSWORD / VETTID_STAGING_KEY_PASSWORD. Without the file
// the staging APK is built unsigned (CI), and there is no installStaging task.
val stagingSigningFile: File = file(
    (providers.gradleProperty("vettidStagingSigning").orNull ?: "~/.vettid/staging-signing.properties")
        .replaceFirst(Regex("^~(?=/)"), Regex.escapeReplacement(System.getProperty("user.home"))),
)
val stagingSigning: Properties? = providers.fileContents(objects.fileProperty().fileValue(stagingSigningFile)).asText.orNull
    ?.let { text -> Properties().apply { load(text.reader()) } }

// Google push (ANDROID-PLAN 0.1.30, Notification modes 4; README "Google push"): the Firebase options of a build type,
// from the Gradle properties vettidFcm<BuildType>{ApplicationId,ProjectId,ApiKey,SenderId} (no google-services.json,
// no Google Services plugin). All four or none: without them the build has no Google push ("Not available yet") and
// Firebase's components stay disabled in its manifest. Each environment has its own Firebase project. The `full`
// distribution only: the `foss` distribution has no Firebase and reads none of these.
val fcmOptionNames = listOf("ApplicationId", "ProjectId", "ApiKey", "SenderId")

fun fcmOptions(buildType: String): Map<String, String>? {
    val prefix = "vettidFcm" + buildType.replaceFirstChar { it.uppercase() }
    val values = fcmOptionNames.associateWith { providers.gradleProperty(prefix + it).orNull?.trim().orEmpty() }
    val missing = values.filterValues { it.isEmpty() }.keys
    if (missing.size == fcmOptionNames.size) return null
    require(missing.isEmpty()) { "Google push for '$buildType': set all four of $prefix{${fcmOptionNames.joinToString(",")}} or none (missing: $missing)" }
    values.forEach { (k, v) -> require(Regex("[A-Za-z0-9:._-]+").matches(v)) { "$prefix$k: unexpected characters" } }
    return values
}

val productionAccountHost = "account.vettid.org"
val stagingAccountHost = "account.staging.vettid.org"

// Application ids (ANDROID-PLAN 0.1.35 §5 "Build types and application ids"): the release id, and each other build
// type's suffix. The checks below hold every release-like APK to its own.
val releaseApplicationId = "com.vettid.app"
val stagingApplicationId = "$releaseApplicationId.staging"

android {
    namespace = "com.vettid.app"

    defaultConfig {
        // Same application id as the v1 app (keeps the Play listing and signing key, D1).
        applicationId = releaseApplicationId
        // v1 ended at versionCode 7 / 1.0.55; the rewrite starts at 100 / 2.0.0. 101 / 2.0.0-a1 is the first build
        // that implements release R (VAULT-MESSAGING 0.33 §11.14); the staging channel requires it. 102 / 2.0.0-a2 adds
        // the way out of a wipe that did not finish (erase VettID's data on this phone).
        versionCode = 102
        versionName = "2.0.0-a2"
        // The wallet's regtest chain server (ANDROID-PLAN §4 "The chain source"): none, except in devStack below.
        buildConfigField("String", "WALLET_REGTEST_ESPLORA", "\"\"")
        // Whether this build has a regtest server at all: a constant, so that the other builds compile the loopback rule away.
        buildConfigField("boolean", "WALLET_REGTEST", "false")
    }

    signingConfigs {
        if (stagingSigning != null) {
            create("staging") {
                fun value(key: String, env: String? = null): String =
                    stagingSigning.getProperty(key)?.takeIf { it.isNotBlank() }
                        ?: env?.let { providers.environmentVariable(it).orNull }
                        ?: error("$stagingSigningFile: '$key' is missing" + (env?.let { " (or set $it)" } ?: ""))
                storeFile = stagingSigningFile.parentFile.resolve(value("storeFile"))
                storePassword = value("storePassword", "VETTID_STAGING_STORE_PASSWORD")
                keyAlias = value("keyAlias")
                keyPassword = value("keyPassword", "VETTID_STAGING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // Never clobbers an installed release build.
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        // DEVELOPMENT ONLY: the debug app pointed at the local dev stack
        // (devstack/README.md) through `adb reverse`. A debug build type of
        // its own, so no release variant can ever carry these settings.
        create("devStack") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".devstack"
            versionNameSuffix = "-devstack"
            matchingFallbacks += listOf("debug")
            buildConfigField("String", "DEV_STACK_API", "\"http://127.0.0.1:18081\"")
            buildConfigField("String", "DEV_STACK_RELAY", "\"http://127.0.0.1:18080\"")
            buildConfigField("String", "DEV_STACK_CTL", "\"http://127.0.0.1:18082\"")
            // The member the dev stack's member API stand-in knows this install as.
            buildConfigField("String", "DEV_STACK_GUID", "\"" + (providers.gradleProperty("devStackGuid").orNull ?: "android-devstack") + "\"")
            // A local Esplora on regtest for the wallet, through `adb reverse` like the stack's ports (loopback only:
            // ChainServerUrl.loopbackOrNull ignores anything else). The dev stack does not start one yet.
            buildConfigField(
                "String",
                "WALLET_REGTEST_ESPLORA",
                "\"" + (providers.gradleProperty("devStackEsplora").orNull ?: "http://127.0.0.1:18083") + "\"",
            )
            buildConfigField("boolean", "WALLET_REGTEST", "true")
        }
        release {
            // A release with the wallet linked in (`-PvettidWalletInRelease=true`, W1; CI's F-Droid-with-the-wallet
            // step) is a check build and nothing else: under this id it cannot replace or pass for the production app,
            // and no vault accepts its key attestation (a release names its Android package, §11.10.8).
            if (providers.gradleProperty("vettidWalletInRelease").orNull == "true") {
                applicationIdSuffix = ".walletcheck"
            }
            // ARM only (owner decision 2026-11-05): the `foss` release and the wallet check build: x86 is for emulators.
            // Debug, devStack and staging keep every ABI (`check<Variant>Calls` pins staging's libraries for all four).
            ndk { abiFilters += AbiRules.RELEASE }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Reproducible builds (README "F-Droid build"): no META-INF/version-control-info.textproto. Its content
            // depends on how the source was checked out (a commit in a clone, an error text in a git worktree or a
            // source archive), so two builds of the same commit would differ.
            vcsInfo.include = false
            // No signing config in the repository: release builds are signed outside it.
        }
        // STAGING: a release-like build (R8, not debuggable, no debug tools, no
        // :core:testing) that talks to the staging vault service (src/staging). Its own
        // application id, com.vettid.app.staging (ANDROID-PLAN 0.1.35 §5, VAULT-MESSAGING
        // 0.26.0 §11.10.8, from staging release S10): staging images accept exactly that
        // package in key attestation, signed with a staging key, and the staging and
        // production apps install side by side. Never published to a store.
        create("staging") {
            initWith(getByName("release"))
            // initWith copies the release's ARM-only filter: staging keeps every ABI.
            ndk.abiFilters.clear()
            applicationIdSuffix = ".staging"
            versionNameSuffix = "-staging"
            matchingFallbacks += listOf("release")
            signingConfig = signingConfigs.findByName("staging")
        }
    }

    buildTypes.configureEach {
        // CALLS_TEST: whether this build may switch on the call faults and the experimental DTLS trial that the
        // two-phone tests need (:core:calls MediaFaults; CallsController refuses them otherwise). Debuggable builds
        // always may. The staging vaults accept only the staging package under a pinned signer, so the phone tests
        // run on a staging build: `-PvettidCallsTest=true` makes one that may (signed with the automation key by
        // the tester, never the build members get). Never a release build.
        val stagingCallsTest = name == "staging" && providers.gradleProperty("vettidCallsTest").orNull == "true"
        val callsTest = name != "release" && (isDebuggable || stagingCallsTest)
        buildConfigField("boolean", "CALLS_TEST", callsTest.toString())
        // The same, where it can be seen and checked in a built APK (a BuildConfig constant is inlined away): the
        // manifest's `com.vettid.app.CALLS_TEST` meta-data and, for the staging test build, the version name.
        manifestPlaceholders["vettidCallsTest"] = callsTest.toString()
        if (stagingCallsTest) versionNameSuffix = "-staging-callstest"
        // Firebase's receiver and the messaging services exist in the manifest of every `full` build; they are
        // enabled only where the options are (src/full/AndroidManifest.xml, the only manifest that reads this; set
        // on the build type so that the unit-test manifests of a variant get it too).
        manifestPlaceholders["vettidFcmEnabled"] = (fcmOptions(name) != null).toString()        // The account site whose same-device setup link (/vault/enroll/, VAULT-MESSAGING §11.12.1) this build claims
        // as an App Link: its own environment's only. Each site's /.well-known/assetlinks.json names its
        // environment's package (account.staging.vettid.org: com.vettid.app.staging, §11.10.8).
        manifestPlaceholders["vettidAccountHost"] = if (name == "staging") stagingAccountHost else productionAccountHost
    }

    // Two distributions of the same app (README "F-Droid build"; same application id and version). Production ships
    // the `foss` release alone, signed by VettID, on F-Droid and as the direct download (owner decision 2026-12-12):
    // - `full`: debug, devStack and staging builds (no release variant: beforeVariants, below). Google push
    //   (Firebase Cloud Messaging, :core:push-fcm) is linked, and off unless the Gradle properties supply the options.
    // - `foss`: production. No Google proprietary code at all: no Firebase, no Google Play services, no WorkManager.
    //   The on-phone service is the notification path; "Google push" is shown as not available in this build.
    //   Only its release build exists (beforeVariants, below): debug, devStack and staging are `full` only.
    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            isDefault = true
        }
        create("foss") {
            dimension = "distribution"
        }
    }

    // F-Droid (and reproducible builds): no dependency metadata block, which is encrypted with a Google key and
    // cannot be verified by anyone else. One setting for both distributions.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        // The media stack's native libraries (:core:calls) are prebuilt and already stripped. AGP strips native
        // libraries again only where an NDK is installed, so two machines could package different bytes: they go
        // into the APK exactly as the pinned artifact has them (reproducible builds; `check<Variant>Calls` compares).
        jniLibs.keepDebugSymbols += "**/libjingle_peerconnection_so.so"
        // The same for the wallet's secp256k1 library (:core:chain; `check<Variant>Wallet` compares it with the pinned bytes).
        jniLibs.keepDebugSymbols += "**/libsecp256k1-jni.so"
        // The same for the map's MapLibre library (:core:map, Location L2): the bytes of the pinned artifact, whatever the machine.
        jniLibs.keepDebugSymbols += "**/libmaplibre.so"
        resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }

    // The debug screens (component gallery, screenshot launches) serve both debug build types.
    // The on-phone exit test runs against the devStack build (devstack/README.md).
    testBuildType = providers.gradleProperty("vettidTestBuildType").orNull ?: "debug"

    testOptions.unitTests {
        isIncludeAndroidResources = true
        // Robolectric's API 36 runtime reaches into the JDK's file descriptor internals.
        all { it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED") }
    }

    sourceSets {
        // src/full and src/foss: each distribution's DistributionApplication and DistributionModule (and, for
        // `full`, the manifest entries of Google push).
        getByName("debug").kotlin.srcDir("src/debugTools/kotlin")
        getByName("devStack").kotlin.srcDir("src/debugTools/kotlin")
        getByName("release").kotlin.srcDir("src/noDebugTools/kotlin")
        getByName("staging").kotlin.srcDir("src/noDebugTools/kotlin")
        // Calls: `src/calls` wires :core:calls into every build, release included (owner decision 2026-11-14). What a
        // member sees is decided at run time: calls show while the vault is open and its release current.
        getByName("main").kotlin.srcDir("src/calls/kotlin")
        // Wallet (ANDROID-PLAN §4 "Wallet"): `src/wallet` wires :core:chain into the builds that link it (see walletInRelease).
        for (type in listOf("debug", "devStack", "staging")) getByName(type).kotlin.srcDir("src/wallet/kotlin")
        getByName("release").kotlin.srcDir(
            if (providers.gradleProperty("vettidWalletInRelease").orNull == "true") "src/wallet/kotlin" else "src/noWallet/kotlin",
        )
        // Every build that is not production carries a marked launcher icon (src/nonProduction: the white band on
        // the icon's background; not part of the brand kit). Never `release`, so never the F-Droid build.
        listOf("debug", "devStack", "staging").forEach { getByName(it).res.srcDir("src/nonProduction/res") }
    }
}

/**
 * Fails if a release-like APK's dex or resources carry another environment's
 * endpoints or pins, or dev-stack / debug-tools code, or miss their own.
 * `checkFossReleaseApk` (through `checkFossReleaseApkContents`) and `checkStagingApk` run it in CI after the R8 builds.
 */
abstract class ApkContentCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:Input
    abstract val forbidden: ListProperty<String>

    @get:Input
    abstract val required: ListProperty<String>

    @TaskAction
    fun check() {
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            val text = ZipFile(apk).use { z ->
                z.entries().asSequence().filter { it.name.endsWith(".dex") || it.name == "resources.arsc" }
                    .joinToString("\u0000") { e -> z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) } }
            }
            val found = forbidden.get().filter { text.contains(it) }
            val missing = required.get().filterNot { text.contains(it) }
            check(found.isEmpty() && missing.isEmpty()) { "${apk.name}: forbidden $found, missing $missing" }
            logger.lifecycle("${apk.name}: ${forbidden.get().size} forbidden strings absent, ${required.get().size} required present")
        }
    }
}

/**
 * The release log check's synthetic values (VAULT-RELEASES §7.1; vettid.org `testdata/release-log/SOURCE.md`, "TEST-ONLY
 * keys") are in test sources only: fails if any entry of a shipped APK (release or staging; every entry, decompressed:
 * dex, resources, assets, native libraries) holds the synthetic TrustedRoot (as committed, trimmed, or as compact JSON)
 * or any synthetic public key, each as its SubjectPublicKeyInfo DER, its 65-byte point, X || Y or X, in raw bytes, base64
 * (padded and not), base64url and hex (lower and upper case), and as PEM text (the file and each of its lines). A
 * backstop: the real control is the positive pins. Before it scans, it finds its patterns in the synthetic files
 * themselves, so it is seen to see what it looks for.
 * `checkFossReleaseApk` and `checkStagingApk` run it.
 */
abstract class ReleaseLogSyntheticCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:InputDirectory
    abstract val synthetic: DirectoryProperty

    private fun latin1(b: ByteArray) = String(b, Charsets.ISO_8859_1)

    private fun encodings(b: ByteArray): List<String> {
        val hex = b.joinToString("") { "%02x".format(it) }
        val b64 = Base64.getEncoder().encodeToString(b)
        return listOf(latin1(b), b64, b64.trimEnd('='), Base64.getUrlEncoder().withoutPadding().encodeToString(b), hex, hex.uppercase())
    }

    /** Each pattern with a name for the failure message (never its value). */
    private fun patterns(): Map<String, String> {
        val dir = synthetic.get().asFile
        val out = linkedMapOf<String, String>()
        val root = File(dir, "trusted_root.json").readBytes()
        out["the synthetic TrustedRoot"] = latin1(root)
        out["the synthetic TrustedRoot, trimmed"] = latin1(root).trim()
        @Suppress("UNCHECKED_CAST")
        out["the synthetic TrustedRoot, compact"] = groovy.json.JsonOutput.toJson(groovy.json.JsonSlurper().parse(root))
        val keys = File(dir, "keys").listFiles { f -> f.name.endsWith(".pub.pem") }.orEmpty().sortedBy { it.name }
        check(keys.size >= 5) { "${dir}/keys: ${keys.size} public keys" }
        for (k in keys) {
            val body = k.readLines().filterNot { it.startsWith("-----") }.joinToString("")
            val spki = Base64.getDecoder().decode(body)
            check(spki.size == 91) { "${k.name}: not a P-256 SubjectPublicKeyInfo" }
            val point = spki.copyOfRange(26, 91)
            check(point[0] == 4.toByte()) { "${k.name}: not an uncompressed point" }
            for ((form, b) in listOf("SPKI" to spki, "point" to point, "X || Y" to point.copyOfRange(1, 65), "X" to point.copyOfRange(1, 33))) {
                encodings(b).forEachIndexed { i, e -> out["${k.name} $form #$i"] = e }
            }
            // As PEM text: the file, and each base64 line (wrapped at 64, so the base64 above is never found whole).
            out["${k.name} PEM"] = latin1(k.readBytes()).trim()
            k.readLines().filterNot { it.startsWith("-----") }.forEachIndexed { i, line -> out["${k.name} PEM line ${i + 1}"] = line }
        }
        return out
    }

    @TaskAction
    fun check() {
        val p = patterns()
        // The self-test: the committed root and config (which holds the test manifest key's SPKI in base64) are found.
        val own = listOf("trusted_root.json", "config.json").joinToString("\u0000") { latin1(File(synthetic.get().asFile, it).readBytes()) }
        check(own.contains(p.getValue("the synthetic TrustedRoot"))) { "self-test: the root is not found in itself" }
        check(p.filterKeys { it.startsWith("test-manifest.pub.pem SPKI") }.values.any { own.contains(it) }) {
            "self-test: the test manifest key is not found in config.json"
        }
        val logPem = latin1(File(synthetic.get().asFile, "keys/test-log.pub.pem").readBytes())
        val pemPatterns = p.filterKeys { it.startsWith("test-log.pub.pem PEM") }.values
        check(pemPatterns.size >= 3 && pemPatterns.all { logPem.contains(it) }) {
            "self-test: the test log key's PEM text is not found in its file"
        }
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            val found = ZipFile(apk).use { z ->
                z.entries().asSequence().filterNot { it.isDirectory }.flatMap { e ->
                    val text = z.getInputStream(e).use { latin1(it.readBytes()) }
                    p.filterValues { text.contains(it) }.keys.map { "${e.name}: $it" }
                }.toList()
            }
            check(found.isEmpty()) { "${apk.name} carries the release log check's TEST-ONLY values: $found" }
            logger.lifecycle("${apk.name}: none of ${p.size} synthetic release log patterns")
        }
    }
}

/**
 * The release log gate's rules (ANDROID-PLAN §4 "No production build ships without the check"), one pure function so that
 * the gate and its self-test run the same code: what production's pins lack, read from `ReleaseLogPinned.kt`'s code
 * (comments removed: a commented-out line pins nothing) and the packaged production TrustedRoot. Empty: pinned.
 */
object ReleaseLogGate {
    /** Production's Rekor v1 log, as the packaged root must list it. */
    const val PRODUCTION_LOG = "https://rekor.sigstore.dev"

    /** Where production's TrustedRoot is packaged, from the repository's root: a file of vettid.org `vault/release-log/production/`. */
    const val PRODUCTION_ROOT = "core/attestation/src/main/resources/release-log/production/trusted_root.json"

    fun missing(pinnedSource: String, productionRoot: ByteArray?): List<String> {
        val code = pinnedSource.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")
        val out = mutableListOf<String>()
        fun one(name: String, pattern: String): String? {
            val m = Regex(pattern).findAll(code).toList()
            if (m.size != 1) out += "ReleaseLogPinned.$name is not declared exactly once"
            return m.singleOrNull()?.groupValues?.get(1)
        }
        // Pinned is a `ReleaseLogPins(…)` value written out, nothing else (not another channel's, not a lazy or a choice).
        val pins = one("PRODUCTION", """\bval PRODUCTION: ReleaseLogPins\?? =\s*(\S+)""")
        if (pins != null && !pins.startsWith("ReleaseLogPins(")) {
            out += "ReleaseLogPinned.PRODUCTION is not set (production's TrustedRoot from vettid.org " +
                "vault/release-log/production/, with its host and cutover serial, as a ReleaseLogPins(…) value)"
        }
        val serial = one("PRODUCTION_FROM_SERIAL", """\bconst val PRODUCTION_FROM_SERIAL: Long = (\d+)L?\b""")
        if (serial != null && serial != "1") out += "ReleaseLogPinned.PRODUCTION_FROM_SERIAL is $serial, not 1"
        if (one("PRODUCTION_PINNED", """\bconst val PRODUCTION_PINNED: Boolean = (true|false)\b""") == "false") {
            out += "PRODUCTION_PINNED is false"
        }
        if (productionRoot == null) {
            out += "production's TrustedRoot is not packaged ($PRODUCTION_ROOT)"
        } else {
            val logs = runCatching {
                @Suppress("UNCHECKED_CAST")
                val root = groovy.json.JsonSlurper().parse(productionRoot) as Map<String, Any?>
                (root["tlogs"] as List<Map<String, Any?>>).map { it["baseUrl"] }
            }.getOrNull()
            if (logs == null || PRODUCTION_LOG !in logs) {
                out += "the packaged production TrustedRoot does not list $PRODUCTION_LOG (another channel's root, or no root)"
            }
        }
        return out
    }
}

/**
 * Fails while production does not carry its release log pins ([ReleaseLogGate]: `ReleaseLogPinned.PRODUCTION`, serial 1,
 * `PRODUCTION_PINNED`, and production's TrustedRoot packaged, listing production's log), naming what is missing. Every
 * release build (`fossRelease`, the only one: its `pre…Build`, so assemble, bundle and the release unit tests)
 * depends on it, so a local or F-Droid build of an unpinned production fails on
 * its own; only CI drops the dependency, with
 * `-PvettidAllowUnpinnedProduction=true` (never in gradle.properties, the README or the F-Droid recipe). CI also runs this
 * task alone and requires that it fails with this message until production is pinned (README "Release log pins"). Its
 * self-test (`checkReleaseLogGateSelfTest`) runs first.
 */
abstract class ReleaseLogPinnedCheck : DefaultTask() {
    @get:InputFile
    abstract val source: RegularFileProperty

    @get:InputFile
    @get:Optional
    abstract val productionRoot: RegularFileProperty

    @TaskAction
    fun check() {
        val root = productionRoot.orNull?.asFile?.takeIf { it.isFile }?.readBytes()
        val missing = ReleaseLogGate.missing(source.get().asFile.readText(), root)
        check(missing.isEmpty()) {
            "production is not pinned for the release log check: ${missing.joinToString(" and ")}. No production build may ship."
        }
        logger.lifecycle("production carries its release log pins")
    }
}

/**
 * The gate's self-test: [ReleaseLogGate] passes a pinned fixture (the flag, the pins, serial 1 and Sigstore's public
 * TrustedRoot; its serial also as `1L`, and the pins non-null) and refuses, each with its own reason, an unpinned file (a copy of
 * today's), another channel's pins, a cutover serial other than 1, another channel's root (vettid.org's staging root), no root,
 * a root that is not JSON, a second PRODUCTION declaration, a flag set without the pins, and a flag set only in a comment.
 * Fixtures: `tools/release-log/fixtures/`.
 */
abstract class ReleaseLogGateSelfTest : DefaultTask() {
    @get:InputDirectory
    abstract val fixtures: DirectoryProperty

    @TaskAction
    fun check() {
        val dir = fixtures.get().asFile
        val pinned = File(dir, "ReleaseLogPinned.pinned.kt.txt").readText()
        // Fixtures, never the repository's own file: pinning production must not change what the self-test sees.
        val unpinned = File(dir, "ReleaseLogPinned.unpinned.kt.txt").readText()
        val production = File(dir, "production-trusted_root.json").readBytes()
        val staging = File(dir, "staging-trusted_root.json").readBytes()
        check(ReleaseLogGate.missing(pinned, production).isEmpty()) { "self-test: the pinned fixture fails: ${ReleaseLogGate.missing(pinned, production)}" }
        fun refused(case: String, src: String, root: ByteArray?, reason: String) {
            val m = ReleaseLogGate.missing(src, root)
            check(m.any { it.contains(reason) }) { "self-test: $case is not refused for \"$reason\": $m" }
        }
        val serialL = pinned.replace("PRODUCTION_FROM_SERIAL: Long = 1", "PRODUCTION_FROM_SERIAL: Long = 1L")
        check(ReleaseLogGate.missing(serialL, production).isEmpty()) { "self-test: a serial written 1L fails" }
        val nonNull = pinned.replace("val PRODUCTION: ReleaseLogPins? =", "val PRODUCTION: ReleaseLogPins =")
        check(ReleaseLogGate.missing(nonNull, production).isEmpty()) { "self-test: a non-null PRODUCTION fails" }
        refused("the unpinned file", unpinned, null, "ReleaseLogPinned.PRODUCTION is not set")
        refused("the unpinned file", unpinned, null, "PRODUCTION_PINNED is false")
        refused("another channel's pins", pinned.replace(Regex("""(val PRODUCTION: ReleaseLogPins\? =) .*"""), "$1 STAGING"), production, "PRODUCTION is not set")
        refused("a cutover serial of 2", pinned.replace("PRODUCTION_FROM_SERIAL: Long = 1", "PRODUCTION_FROM_SERIAL: Long = 2"), production, "not 1")
        refused("the staging root", pinned, staging, "does not list ${ReleaseLogGate.PRODUCTION_LOG}")
        refused("no root", pinned, null, "is not packaged")
        refused("a root that is not JSON", pinned, "{".toByteArray(), "does not list")
        refused(
            "a second PRODUCTION declaration (a decoy string)",
            pinned.replace("object ReleaseLogPinned {", "object ReleaseLogPinned {\n    private const val DECOY = \"val PRODUCTION: ReleaseLogPins? = null\""),
            production,
            "PRODUCTION is not declared exactly once",
        )
        refused("the flag without the pins", unpinned.replace("PRODUCTION_PINNED: Boolean = false", "PRODUCTION_PINNED: Boolean = true"), production, "PRODUCTION is not set")
        refused(
            "the flag set in a comment",
            pinned.replace("const val PRODUCTION_PINNED: Boolean = true", "// const val PRODUCTION_PINNED: Boolean = true\n    const val PRODUCTION_PINNED: Boolean = false"),
            production,
            "PRODUCTION_PINNED is false",
        )
        logger.lifecycle("the release log gate passes its pinned fixtures and refuses the unpinned ones")
    }
}

/**
 * A release-like build carries its own application id and nothing that would collide with the other environment's
 * app on the same phone (ANDROID-PLAN 0.1.35 §5: `com.vettid.app` for release, `com.vettid.app.staging` for staging,
 * installed side by side). Reads the merged manifest and fails if
 * - its package is not [applicationId];
 * - a content provider's authority or a declared permission's name does not start with that id (two apps cannot
 *   share an authority, nor declare one permission under different signatures);
 * - its verified App Links (`autoVerify`) miss [requiredHosts] or name one of [forbiddenHosts]: a build claims its
 *   own environment's account site only.
 * `checkFossReleaseApk` and `checkStagingApk` run it.
 */
abstract class ApplicationIdCheck : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val applicationId: Property<String>

    @get:Input
    abstract val requiredHosts: ListProperty<String>

    @get:Input
    abstract val forbiddenHosts: ListProperty<String>

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)

        fun all(parent: org.w3c.dom.Element, tag: String) =
            parent.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
        val root = doc.documentElement
        val id = applicationId.get()
        val problems = mutableListOf<String>()
        if (root.getAttribute("package") != id) problems += "package ${root.getAttribute("package")}, expected $id"
        for (p in all(root, "provider")) {
            p.getAttributeNS(ns, "authorities").split(';').filter { it.isNotEmpty() && !it.startsWith("$id.") }
                .forEach { problems += "provider ${p.getAttributeNS(ns, "name")}: authority $it is not under $id" }
        }
        all(root, "permission").map { it.getAttributeNS(ns, "name") }.filterNot { it.startsWith("$id.") }
            .forEach { problems += "declared permission $it is not under $id" }
        val hosts = all(root, "intent-filter").filter { it.getAttributeNS(ns, "autoVerify") == "true" }
            .flatMap { f -> all(f, "data").map { it.getAttributeNS(ns, "host") } }.filter { it.isNotEmpty() }.toSet()
        problems += requiredHosts.get().filterNot { it in hosts }.map { "App Link host $it is missing" }
        problems += forbiddenHosts.get().filter { it in hosts }.map { "App Link host $it belongs to another environment" }
        check(problems.isEmpty()) { "${manifest.get().asFile}: $problems" }
        logger.lifecycle("merged manifest: application id $id, its own authorities and permissions, App Link hosts $hosts")
    }
}

/**
 * Location is shared in the foreground only (ANDROID-PLAN §4 "Location", question 24): a share starts from the member's tap while
 * the app is visible, and a foreground service of type `location` keeps it going with the screen off, so Google Play's
 * background-location review is never needed. Fails if a build's merged manifest asks for `ACCESS_BACKGROUND_LOCATION` (in
 * `uses-permission`, `uses-permission-sdk-23` or `uses-permission-sdk-m`), or lacks what sharing needs: the coarse and fine
 * permissions, `FOREGROUND_SERVICE_LOCATION`, and the service of type `location`. Every variant's build runs it, so every APK
 * (every variant of both distributions) is held to it.
 */
abstract class BackgroundLocationCheck : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)
        fun names(tag: String) =
            doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { (l.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "name") } }
        val asked = listOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m").flatMap(::names)
        val found = asked.filter { it == FORBIDDEN }
        check(found.isEmpty()) { "${manifest.get().asFile}: $found (ANDROID-PLAN §4 Location, question 24: foreground location only)" }
        val missing = REQUIRED.filterNot { it in asked }
        check(missing.isEmpty()) { "${manifest.get().asFile}: location sharing needs $missing" }
        val services = doc.getElementsByTagName("service").let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
        val location = services.firstOrNull { it.getAttributeNS(ns, "name").endsWith(".LocationService") }
        check(location != null && location.getAttributeNS(ns, "foregroundServiceType") == "location") {
            "${manifest.get().asFile}: the location service must be declared with foregroundServiceType=location"
        }
        logger.lifecycle("merged manifest: no background location; foreground location permissions and service present")
    }

    companion object {
        const val FORBIDDEN = "android.permission.ACCESS_BACKGROUND_LOCATION"
        val REQUIRED = listOf(
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_LOCATION",
        )
    }
}

/**
 * Photo attachments need no media or storage permission (ANDROID-PLAN 0.1.39 "Choosing a photo"): photos come from
 * the Photo Picker, which hands over only what the member picks, or from the app's own camera; Save writes through
 * MediaStore without one. Fails if a build's merged manifest asks for one. Every variant's build runs it.
 */
abstract class MediaPermissionCheck : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)
        val tags = listOf("uses-permission", "uses-permission-sdk-23")
        val asked = tags.flatMap { t ->
            doc.getElementsByTagName(t).let { l -> (0 until l.length).map { (l.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "name") } }
        }
        val found = asked.filter { it in FORBIDDEN }
        check(found.isEmpty()) { "${manifest.get().asFile}: media or storage permissions $found (ANDROID-PLAN 0.1.39)" }
        logger.lifecycle("merged manifest: no media or storage permission")
    }

    companion object {
        val FORBIDDEN = setOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.ACCESS_MEDIA_LOCATION",
        )
    }
}

/**
 * Google push adds Firebase Cloud Messaging and nothing else of Firebase or Google (ANDROID-PLAN 0.1.30, Notification
 * modes 4). Fails if a build's merged manifest carries a Firebase start-up provider, WorkManager's start-up
 * initialiser, a Google permission other than the one that receives pushes, an advertising-id permission, a Google
 * component or Firebase registrar that Messaging does not need (Analytics, Crashlytics, …), automatic token creation
 * or metrics export left on, or push components enabled in a build without the Firebase options (or disabled in one
 * with them). `checkFossReleaseApk` and `checkStagingApk` run it for their builds.
 */
abstract class PushManifestCheck : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    /** Whether this build carries the Firebase options. */
    @get:Input
    abstract val pushConfigured: Property<Boolean>

    /** The `foss` distribution: nothing of Google or of WorkManager may be in the manifest at all. */
    @get:Input
    abstract val foss: Property<Boolean>

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)

        fun all(tag: String) = doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }

        fun org.w3c.dom.Element.a(name: String) = getAttributeNS(ns, name)
        val components = listOf("activity", "activity-alias", "service", "receiver", "provider").flatMap { all(it) }
        val problems = mutableListOf<String>()
        val permissions = all("uses-permission").map { it.a("name") }
        if (foss.get()) {
            checkFoss(permissions, all("package").map { it.a("name") }, components.map { it.a("name") }, all("meta-data").map { it.a("name") }, all("action").map { it.a("name") })
            return
        }
        problems += permissions.filter { it.startsWith("com.google.") && it != "com.google.android.c2dm.permission.RECEIVE" }
            .map { "permission $it" }
        problems += permissions.filter { it.contains("AD_ID") || it.contains("ADSERVICES") }.map { "permission $it" }
        problems += components.map { it.a("name") }.filter { it.startsWith("com.google.") && it !in GOOGLE_COMPONENTS }.map { "component $it" }
        val meta = all("meta-data").associate { it.a("name") to it.a("value") }
        problems += meta.keys.filter { it.startsWith("com.google.firebase.components:") && it.substringAfter(':') !in REGISTRARS }
            .map { "Firebase registrar ${it.substringAfter(':')}" }
        if ("androidx.work.WorkManagerInitializer" in meta) problems += "WorkManager is initialised at every start"
        for (flag in OFF_FLAGS) if (meta[flag] != "false") problems += "$flag is not false"
        val expected = pushConfigured.get().toString()
        for (name in PUSH_COMPONENTS) {
            val c = components.singleOrNull { it.a("name") == name }
            if (c == null) problems += "$name is missing" else if (c.a("enabled") != expected) problems += "$name enabled=${c.a("enabled")}, expected $expected"
        }
        check(problems.isEmpty()) { "${manifest.get().asFile}: $problems" }
        logger.lifecycle("merged manifest: Firebase Messaging only, push components enabled=$expected")
    }

    /** The `foss` distribution (F-Droid): no Google permission, component, registrar, query or action, no WorkManager. */
    private fun checkFoss(permissions: List<String>, queries: List<String>, components: List<String>, meta: List<String>, actions: List<String>) {
        fun google(name: String) = FOSS_FORBIDDEN.any { name.startsWith(it) }
        val problems = permissions.filter { google(it) || it.contains("AD_ID") || it.contains("ADSERVICES") }.map { "permission $it" } +
            queries.filter { google(it) }.map { "package query $it" } +
            components.filter { google(it) || it.startsWith("androidx.work.") }.map { "component $it" } +
            meta.filter { google(it) || it.startsWith("firebase_") || it.startsWith("androidx.work.") || it.startsWith("delivery_metrics") }.map { "meta-data $it" } +
            actions.filter { google(it) }.map { "intent action $it" }
        check(problems.isEmpty()) { "${manifest.get().asFile}: the foss distribution must carry nothing of Google: $problems" }
        logger.lifecycle("merged manifest (foss): no Google permission, component, registrar, query or action, no WorkManager")
    }

    companion object {
        /** Manifest names that mean Google proprietary code ([checkFoss]). */
        val FOSS_FORBIDDEN = listOf("com.google.", "com.android.vending", "com.android.installreferrer")

        /** Enabled only in a build with the Firebase options. */
        val PUSH_COMPONENTS = listOf(
            "com.vettid.core.push.fcm.VettIdMessagingService",
            "com.google.firebase.messaging.FirebaseMessagingService",
            "com.google.firebase.iid.FirebaseInstanceIdReceiver",
        )

        /** What firebase-messaging and its own dependencies declare (no FirebaseInitProvider: removed). */
        val GOOGLE_COMPONENTS = PUSH_COMPONENTS + listOf(
            "com.google.firebase.components.ComponentDiscoveryService",
            "com.google.android.gms.common.api.GoogleApiActivity",
            "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
            "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
            "com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver",
        )
        val REGISTRARS = listOf(
            "com.google.firebase.messaging.FirebaseMessagingRegistrar",
            "com.google.firebase.messaging.FirebaseMessagingKtxRegistrar",
            "com.google.firebase.installations.FirebaseInstallationsRegistrar",
            "com.google.firebase.installations.FirebaseInstallationsKtxRegistrar",
            "com.google.firebase.FirebaseCommonKtxRegistrar",
            "com.google.firebase.datatransport.TransportRegistrar",
        )
        val OFF_FLAGS = listOf(
            "firebase_messaging_auto_init_enabled",
            "firebase_analytics_collection_enabled",
            "delivery_metrics_exported_to_big_query_enabled",
        )
    }
}

/**
 * The `foss` distribution contains no Google proprietary code (README "F-Droid build"; F-Droid's inclusion policy).
 * Fails if
 * - the variant's resolved runtime dependency graph has a module of a proprietary group (Firebase, Google Play
 *   services, datatransport, Play Core, ML Kit, install referrer, billing, ads), whoever pulled it in, or
 *   WorkManager, which only Google push used;
 * - an APK's dex carries a class of those packages (their type descriptors survive R8 wherever a class is kept), or
 *   the name of the permission that receives Google pushes;
 * - an APK carries a file that those libraries ship (`firebase-*.properties`, `play-services-*.properties`, …).
 * `checkFossReleaseApk` runs it in CI.
 */
abstract class NoGoogleCheck : DefaultTask() {
    @get:Input
    abstract val graph: Property<ResolvedComponentResult>

    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @TaskAction
    fun check() {
        val seen = mutableSetOf<ResolvedComponentResult>()
        val queue = ArrayDeque(listOf(graph.get()))
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (seen.add(c)) c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue += it.selected }
        }
        val modules = seen.mapNotNull { it.id as? ModuleComponentIdentifier }
        val projects = seen.map { it.id.displayName }.filter { it.contains(":core:push-fcm") }
        val bad = modules.filter { m -> GROUPS.any { m.group == it || m.group.startsWith("$it.") } }.map { it.displayName } + projects
        check(bad.isEmpty()) { "the foss distribution depends on proprietary or push-only modules: $bad" }

        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            ZipFile(apk).use { z ->
                val entries = z.entries().asSequence().toList()
                val files = entries.map { it.name }.filter { n -> FILES.any { n.substringAfterLast('/').startsWith(it) } }
                val dex = entries.filter { it.name.endsWith(".dex") }
                    .joinToString("\u0000") { e -> z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) } }
                val classes = DEX.filter { dex.contains(it) } +
                    Regex("com\\.google\\.android\\.gms[A-Za-z0-9_.$]*").findAll(dex).map { it.value }.filterNot { it in ALLOWED }.distinct()
                // Native libraries (the media stack of :core:calls is prebuilt): the same names, as JNI class paths or
                // as text, would mean a library that reaches for Google Play services or Firebase.
                val native = entries.filter { it.name.startsWith("lib/") && it.name.endsWith(".so") }.flatMap { e ->
                    val text = z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) }
                    NATIVE.filter { text.contains(it) }.map { "${e.name}: $it" }
                }
                check(files.isEmpty() && classes.isEmpty() && native.isEmpty()) {
                    "${apk.name}: Google proprietary code in the foss distribution: files $files, dex $classes, native $native"
                }
            }
            logger.lifecycle("${apk.name}: ${modules.size} modules, none proprietary; no Google class, file or push permission in the APK")
        }
    }

    companion object {
        /** Maven groups (and their sub-groups) that F-Droid does not accept, and WorkManager (push-only here). */
        val GROUPS = listOf(
            "com.google.firebase", "com.google.android.gms", "com.google.android.datatransport", "com.google.android.play",
            "com.google.mlkit", "com.google.android.libraries", "com.google.android.ump", "com.google.android.recaptcha",
            "com.android.installreferrer", "com.android.billingclient", "com.crashlytics.sdk.android", "com.huawei",
            "androidx.work",
        )

        /** Dex strings: the type descriptors of those packages, and Google push's permission and action. */
        val DEX = listOf(
            "Lcom/google/firebase/", "Lcom/google/android/gms/", "Lcom/google/android/datatransport/", "Lcom/google/android/play/",
            "Lcom/google/mlkit/", "Lcom/android/installreferrer/", "Lcom/android/billingclient/", "Lcom/android/vending/",
            "Landroidx/work/", "com.google.android.c2dm", "com.google.firebase",
        )

        /**
         * The one Google Play services name a free library carries as a string: OkHttp (Apache-2.0) looks for a
         * Conscrypt TLS provider under this package name by reflection, on phones that have one. No Google code.
         */
        val ALLOWED = setOf("com.google.android.gms.org.conscrypt.", "com.google.android.gms.org.conscrypt")

        /** Strings that a native library calling into those packages would carry. */
        val NATIVE = listOf(
            "com/google/android/gms", "com.google.android.gms", "com/google/firebase", "com.google.firebase",
            "com/android/vending", "com.android.vending", "com/google/android/play",
        )

        /** Version and marker files those libraries put into an APK. */
        val FILES = listOf("firebase-", "play-services-", "transport-", "com.google.firebase", "com.google.android.gms")
    }
}

/** Which native-library ABIs a build carries: a release is ARM only (owner decision 2026-11-05); debug, devStack and staging have all. */
object AbiRules {
    val RELEASE = listOf("arm64-v8a", "armeabi-v7a")
    val ALL = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
}

/** Fails a release APK that carries a native library for an ABI other than [AbiRules.RELEASE] (`lib/x86/`, `lib/x86_64/`). */
abstract class ReleaseAbiCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @TaskAction
    fun check() {
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            ZipFile(apk).use { z ->
                val abis = z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") }
                    .map { it.removePrefix("lib/").substringBefore('/') }.toSortedSet()
                val extra = abis - AbiRules.RELEASE.toSet()
                check(extra.isEmpty()) { "${apk.name}: native libraries for ABIs a release does not carry: $extra" }
                logger.lifecycle("${apk.name}: native libraries for $abis only")
            }
        }
    }
}

/**
 * The wallet (:core:chain, bitcoin-kmp; ANDROID-PLAN §4 "Wallet", W1) is in the builds that are meant to have it and in no other.
 * With [expected] off (a production release): no `libsecp256k1-jni.so` and no class of ACINQ's libraries or of :core:chain in the dex.
 * With it on (staging; a release built with `-PvettidWalletInRelease=true`): the library for all four ABIs, each byte for byte the
 * one in the pinned artifact (`secp256k1-kmp-jni-android-0.24.0.aar`, SHA-256 `a4d75fc5...e090`, checked by :core:chain).
 */
abstract class WalletApkCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val expected: Property<Boolean>

    @TaskAction
    fun check() {
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            ZipFile(apk).use { z ->
                val entries = z.entries().asSequence().toList()
                val libs = entries.filter { it.name.endsWith("/$LIBRARY") }.associate { e ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    z.getInputStream(e).use { input ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                        }
                    }
                    e.name.removePrefix("lib/").substringBefore('/') to digest.digest().joinToString("") { "%02x".format(it) }
                }
                val dex = entries.filter { it.name.endsWith(".dex") }
                    .joinToString("\u0000") { e -> z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) } }
                val classes = DEX.filter { dex.contains(it) }
                if (expected.get()) {
                    val pinned = NATIVE_SHA256.filterKeys { it in abis.get() }
                    check(libs == pinned) { "${apk.name}: the wallet's native libraries are $libs, expected $pinned" }
                    logger.lifecycle("${apk.name}: wallet: libsecp256k1-jni.so for ${libs.keys.sorted()}, each as pinned")
                } else {
                    check(libs.isEmpty() && classes.isEmpty()) {
                        "${apk.name}: the wallet is not in production builds yet, but found: libraries ${libs.keys}, dex $classes"
                    }
                    logger.lifecycle("${apk.name}: no wallet: no secp256k1 library, no bitcoin-kmp or :core:chain class")
                }
            }
        }
    }

    companion object {
        const val LIBRARY = "libsecp256k1-jni.so"

        /** The four libraries inside `fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.24.0` (:core:chain pins the AAR). */
        val NATIVE_SHA256 = mapOf(
            "arm64-v8a" to "d2de0b61a954f157074a934cb7aa0ccb6ab025edf92b42c604c3f3436fdf297a",
            "armeabi-v7a" to "77db9960f7d6cdbfed5486817b38a259f36cc0effe661e3928081a29b7462f70",
            "x86_64" to "6d93801de3aced51b1869f669d631708710720079cdebdfc952c0f32f28b3cb2",
            "x86" to "5253651ce43124a00a8da493eb55fe0bb60a9bb3bf96420ba39ac9716b00be50",
        )

        /** Type descriptors: ACINQ's libraries and :core:chain. */
        val DEX = listOf("Lfr/acinq/", "Lcom/vettid/core/chain/", "Lcom/vettid/core/wallet/", "Lcom/vettid/app/wallet/", "Lcom/vettid/feature/wallet/")
    }
}

/**
 * Calls are in every build, release included (owner decision 2026-11-14). `check<Variant>Calls`, run by
 * `checkFossReleaseApk` and `checkStagingApk`: the media stack's native library is there for each
 * of the build's ABIs (all four in staging, no split or filter, owner decision 2026-10-12; ARM only in a release,
 * owner decision 2026-11-05) and no other, each byte for byte the one in the pinned artifact (nothing stripped or
 * rebuilt it); the dex has the stack and `:core:calls`; and the merged manifest asks for the permissions calls need
 * and has the call service. [expected] false is the old "no calls" check, kept for a build that must have none.
 */
abstract class CallsApkCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:InputFile
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val expected: Property<Boolean>

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)

        fun names(tag: String) = doc.getElementsByTagName(tag).let { l -> (0 until l.length).map { (l.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "name") } }
        val permissions = names("uses-permission").filter { it in PERMISSIONS }
        val components = listOf("activity", "activity-alias", "service", "receiver", "provider").flatMap { names(it) }
            .filter { it.contains(".calls.") }
        // The call service as core/calls declares it: not exported, phoneCall|microphone|camera (C4).
        val service = doc.getElementsByTagName("service").let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
            .firstOrNull { it.getAttributeNS(ns, "name") == SERVICE }
        val serviceAsDeclared = service != null && service.getAttributeNS(ns, "exported") == "false" &&
            service.getAttributeNS(ns, "foregroundServiceType") == "phoneCall|microphone|camera"
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            ZipFile(apk).use { z ->
                val entries = z.entries().asSequence().toList()
                val libs = entries.filter { it.name.endsWith("/$LIBRARY") }.associate { e ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    z.getInputStream(e).use { input ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                        }
                    }
                    e.name.removePrefix("lib/").substringBefore('/') to digest.digest().joinToString("") { "%02x".format(it) }
                }
                val dex = entries.filter { it.name.endsWith(".dex") }
                    .joinToString("\u0000") { e -> z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) } }
                val classes = DEX.filter { dex.contains(it) }
                if (expected.get()) {
                    val pinned = NATIVE_SHA256.filterKeys { it in abis.get() }
                    check(libs == pinned) { "${apk.name}: the media stack's native libraries are $libs, expected $pinned" }
                    check(DEX[0] in classes && DEX[2] in classes) { "${apk.name}: calls are expected in this build, but found only the classes $classes" }
                    // Exactly these: another call permission (a Bluetooth prompt, a full-screen intent) is a change members see.
                    check(permissions.toSet() == REQUIRED_PERMISSIONS.toSet()) { "${apk.name}: call permissions $permissions, expected exactly $REQUIRED_PERMISSIONS" }
                    check(components == listOf(SERVICE) && serviceAsDeclared) {
                        "${apk.name}: call components $components, expected only $SERVICE, not exported, phoneCall|microphone|camera"
                    }
                    logger.lifecycle("${apk.name}: calls: the media stack for ${libs.keys.sorted()}, each library as pinned")
                } else {
                    check(libs.isEmpty() && classes.isEmpty() && permissions.isEmpty() && components.isEmpty()) {
                        "${apk.name}: calls are not expected in this build, but found: libraries ${libs.keys}, dex $classes, " +
                            "permissions $permissions, components $components"
                    }
                    logger.lifecycle("${apk.name}: no calls: no media stack, no call permission or component")
                }
            }
        }
    }

    companion object {
        const val LIBRARY = "libjingle_peerconnection_so.so"

        /** The one call component (core/calls' manifest). */
        const val SERVICE = "com.vettid.core.calls.CallService"

        /** The four libraries inside `io.github.webrtc-sdk:android:150.7871.04` (AAR SHA-256 `1872dda4…c84c`, core/calls). */
        val NATIVE_SHA256 = mapOf(
            "arm64-v8a" to "2b561520298d9fec3e216baf58a53fbddf4a46dfd247880cbc3821875ed20200",
            "armeabi-v7a" to "5415e7a02ce83e983329575e7c2e46b8ced6c75baea3c41aa52b5699ccb54eda",
            "x86_64" to "b87bbb6d6c81c50f04538cd809575de633a789cc3555af2c5eb6ec414b148908",
            "x86" to "9a532ef72dcda8b4b9874d4f578dbd3a5eb18bce01f9f91bee883bc0962dce3c",
        )

        /** Type descriptors: the media stack's, and :core:calls' own. */
        val DEX = listOf("Lorg/webrtc/", "Lorg/jni_zero/", "Lcom/vettid/core/calls/", "Lcom/vettid/feature/calls/")

        /** What calls may ask for (CALLS-PLAN §4): a build without calls declares none of them. */
        val PERMISSIONS = listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "android.permission.FOREGROUND_SERVICE_PHONE_CALL",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.FOREGROUND_SERVICE_CAMERA",
            "android.permission.MANAGE_OWN_CALLS",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.USE_FULL_SCREEN_INTENT",
        )

        /** What a build with calls asks for today (core/calls' manifest): the microphone, audio routing, the call service. */
        val REQUIRED_PERMISSIONS = listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "android.permission.FOREGROUND_SERVICE_PHONE_CALL",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.FOREGROUND_SERVICE_CAMERA",
            "android.permission.MANAGE_OWN_CALLS",
            "android.permission.USE_FULL_SCREEN_INTENT",
        )
    }
}

/**
 * The build made for the two-phone call tests (`-PvettidCallsTest=true`; :core:calls `MediaFaults`) can break the
 * rules of calls on purpose. It must never be mistaken for, or built as, the staging app members get:
 * - the manifest's `com.vettid.app.CALLS_TEST` meta-data and the dex marker (the test screen's title) agree: both
 *   in a test build, neither in any other;
 * - a test build passes only with `-PvettidCallsTestChecked=true`, so that the ordinary `checkStagingApk` (CI, a
 *   release of the staging app) fails on one;
 * - a signed test build is signed with the automation key and no other ([TEST_SIGNERS]: the signer the staging
 *   vaults pin as class `development`): never with a key whose builds members get. The signing certificate is read
 *   from the APK's signing block (public; no keystore and no password is touched). Unsigned (CI) is fine.
 * A release APK never has the marker (it is among `checkFossReleaseApk`'s forbidden strings).
 */
abstract class CallsTestCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:InputFile
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val acknowledged: Property<Boolean>

    @TaskAction
    fun check() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest.get().asFile)
        val meta = doc.getElementsByTagName("meta-data").let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
            .firstOrNull { it.getAttributeNS(ns, "name") == META }?.getAttributeNS(ns, "value")
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        require(apks.isNotEmpty()) { "no APK in ${apkDir.get().asFile}" }
        for (apk in apks) {
            val dex = ZipFile(apk).use { z ->
                z.entries().asSequence().filter { it.name.endsWith(".dex") }
                    .joinToString("\u0000") { e -> z.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) } }
            }
            val marked = dex.contains(MARKER)
            check(marked == (meta == "true")) { "${apk.name}: the manifest says CALLS_TEST=$meta but the test screen is ${if (marked) "in" else "not in"} the dex" }
            if (!marked) {
                logger.lifecycle("${apk.name}: not a call-test build")
                continue
            }
            check(acknowledged.get()) {
                "${apk.name} is a CALL-TEST build (it can break the rules of calls on purpose). Not the staging app: " +
                    "pass -PvettidCallsTestChecked=true if this is the build for the two-phone tests."
            }
            val signers = signerDigests(apk)
            check(TEST_SIGNERS.containsAll(signers)) {
                "${apk.name}: a call-test build signed with $signers. Only the automation key ($TEST_SIGNERS) may sign one: " +
                    "pass -PvettidStagingSigning=<the automation key's properties file>."
            }
            logger.lifecycle("${apk.name}: CALL-TEST build, signers ${signers.ifEmpty { setOf("none (unsigned)") }}")
        }
    }

    companion object {
        const val META = "com.vettid.app.CALLS_TEST"
        const val MARKER = "VettID call tests (test build)"

        /**
         * SHA-256 of the signing certificates a call-test build may carry: the staging channel's `development`
         * signer (vettid-vault `enclave/releasecfg/staging.json` at release/staging/10). Public values. The
         * channel's `vettid` signer (`bd83a075…b2c4` there) and every other key are refused.
         */
        val TEST_SIGNERS = setOf("2fed27b72746797a931fd414ff3dac4cd969fa0c2ff36209ae05365f580014f2")
        private const val EOCD = 0x06054b50
        private const val SIG_MAGIC = "APK Sig Block 42"
        private val SCHEMES = setOf(0x7109871a, 0xf05368c0.toInt(), 0x1b93ad61)

        /**
         * The SHA-256 digests of the signing certificates in [apk]'s APK Signing Block (schemes 2, 3 and 3.1): for
         * each signer, the certificates of its signed data. Empty for an unsigned APK.
         */
        fun signerDigests(apk: File): Set<String> {
            val bytes = apk.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val eocd = (bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 65535)).firstOrNull { b.getInt(it) == EOCD } ?: return emptySet()
            val cd = b.getInt(eocd + 16)
            if (cd < 32 || String(bytes, cd - 16, 16, Charsets.US_ASCII) != SIG_MAGIC) return emptySet()
            val size = b.getLong(cd - 24).toInt()
            val out = mutableSetOf<String>()
            var p = cd - size
            val end = cd - 24
            while (p + 12 <= end) {
                val len = b.getLong(p).toInt()
                val id = b.getInt(p + 8)
                if (id in SCHEMES) out += certificates(b.duplicate().order(ByteOrder.LITTLE_ENDIAN), p + 12, bytes)
                p += 8 + len
            }
            return out
        }

        /** scheme block: signers(len) { signer(len) { signedData(len) { digests(len) certificates(len) { cert(len) … } … } … } … } */
        private fun certificates(b: ByteBuffer, start: Int, bytes: ByteArray): Set<String> {
            val out = mutableSetOf<String>()
            val signersEnd = start + 4 + b.getInt(start)
            var signer = start + 4
            while (signer + 4 <= signersEnd) {
                val signerLen = b.getInt(signer)
                val signed = signer + 4
                val digestsLen = b.getInt(signed + 4)
                var cert = signed + 4 + 4 + digestsLen
                val certsEnd = cert + 4 + b.getInt(cert)
                cert += 4
                while (cert + 4 <= certsEnd) {
                    val n = b.getInt(cert)
                    val d = MessageDigest.getInstance("SHA-256").digest(bytes.copyOfRange(cert + 4, cert + 4 + n))
                    out += d.joinToString("") { "%02x".format(it) }
                    cert += 4 + n
                }
                signer += 4 + signerLen
            }
            return out
        }
    }
}

/**
 * The wallet (:core:chain, bitcoin-kmp) in a release build: off until the wallet is promoted (staging first,
 * STAGING-DEVELOPMENT-PLAN). `-PvettidWalletInRelease=true` links it in, for the one CI step that keeps the F-Droid
 * distribution building with it (`:app:assembleFossRelease :app:checkFossReleaseApk`). Such a build has the
 * application id `com.vettid.app.walletcheck` and is never published.
 */
val walletInRelease = providers.gradleProperty("vettidWalletInRelease").orNull == "true"

/*
 * Dependency locking: the runtime classpaths of the release-like builds (the production `foss` release, and staging,
 * which carries the wallet) are locked in app/gradle.lockfile, which the dependency scan reads
 * (.github/workflows/deps-scan.yml) and which pins those builds. A dependency change updates it (one command, which
 * writes both):
 *   ./gradlew :app:dependencies --write-locks
 * Not in the wallet-in-release check build: its classpath (the wallet linked in a release) is never shipped.
 */
val lockedClasspaths = setOf("fossReleaseRuntimeClasspath", "fullStagingRuntimeClasspath")
if (!walletInRelease) {
    configurations.matching { it.name in lockedClasspaths }.configureEach {
        resolutionStrategy.activateDependencyLocking()
    }
}

/**
 * Calls in every build (owner decision 2026-11-14): a release dex must reach the call code of :core:crypto and
 * :core:vault, so it must keep these strings (they are in that code and nowhere else, and R8 does not rename strings).
 * Their absence would mean R8 dropped calls, or the controller is no longer wired.
 */
val callsMarkers = listOf(
    "vettid/vms/2/call-media", "vettid/vms/2/call-frame", "vettid/vms/2/call-share", "vettid/vms/2/call-vouch", "vettid/vms/2/call-key",
    "vettid-media-suites", "vettid-media-suite", "call.start", "call.ringing", "call.ice", "call.list",
    "call.permission.set", "call.permission.list",
)

/**
 * The wallet's vault request types (`WalletApi.kt`, :core:vault): a release APK must not contain them, so that no code that ships in
 * release can reach the wallet (the feed and History labels such as `wallet.signed` stay; these names are in no label). W2-1 adds
 * `wallet.psbt.inspect` and `wallet.history`; `wallet.sign` is NOT a marker: the check matches substrings and the `wallet.signed` label
 * (feed, History) that stays in release contains it. A release that carried `walletSign` is still caught by the others (the wallet
 * code that calls it is linked with them) and by `Lcom/vettid/feature/wallet/` in the DEX check.
 */
val walletMarkers = listOf(
    "wallet.list", "wallet.get", "wallet.update", "wallet.address.new", "wallet.address.list", "wallet.address.used",
    "wallet.caps.set", "wallet.psbt.inspect", "wallet.history", "vettid_wallet_screens",
)

/**
 * Those that a release built with `-PvettidWalletInRelease=true` must contain, so that the check is seen to see what it looks for:
 * the ones the app reaches (R8 removes the rest). W1c-1 reaches `wallet.list` (the list read while the vault is open). W1c-2a's
 * screens add `wallet.create`, which is in neither list: the check matches substrings, and History's `wallet.created` label (which
 * stays in release) contains it; `Lcom/vettid/feature/wallet/` in the DEX check covers those screens. W1c-2b's screens reach
 * `wallet.update` (the receiving address type) and the address requests (Receive, the look-up), and `wallet.get` (the wallet is read again after this phone issued or marked addresses). W1d's screens reach `wallet.caps.set` (the limits chosen at creation or import); `wallet.caps.raise` is not a marker: `Guard.kt` (in every build) already names it among the credential operations that count a failed check.
 * `vettid_wallet_screens` is the screens' own marker (`WALLET_SCREENS_MARKER` in :feature:wallet, the list's test tag): R8 keeps the
 * string whatever it renames.
 */
val walletMarkersReached = listOf(
    "wallet.list", "wallet.get", "wallet.update", "wallet.address.new", "wallet.address.list", "wallet.address.used", "wallet.caps.set",
    "vettid_wallet_screens",
)

val productionPins = listOf(
    "https://account.vettid.org",
    "https://vettid.org/.well-known/vettid/pcr-manifest.json",
    // ManifestKeys.KEY_A_SPKI_B64 and KEY_B_SPKI_B64 (prefix past the common P-256 SPKI header)
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE7xDU6CSVsFDJvP7UXigsN9SDB",
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIcIodW3liYaxACuOdB0If8igq",
)
val stagingPins = listOf(
    "staging.vettid.org",
    // ManifestKeys.STAGING_KEY_A_SPKI_B64
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEok8gqeC5VcGx4KL",
)
// The dev stack's addresses and the debug tools' launch extras and gallery.
val devOnly = listOf("127.0.0.1", "relay.vettid.test", "vettid.start", "vettid.screenshot", "Component gallery")

fun String.cap() = replaceFirstChar { it.uppercase() }

/**
 * The one exception to the release log gate (ANDROID-PLAN 0.1.152 §4 "The one exception"): the pull request and branch
 * CI job, which tests unsigned APKs and publishes nothing, may build the production release (`fossRelease`) without
 * `:app:checkReleaseLogPinned`, by passing `-PvettidAllowUnpinnedProduction=true` on its own command line. Honored only
 * when that value is among this invocation's command-line project properties, neither the
 * `ORG_GRADLE_PROJECT_vettidAllowUnpinnedProduction` environment variable nor the
 * `org.gradle.project.vettidAllowUnpinnedProduction` system property is set, and the job is CI's `android` job
 * (`GITHUB_ACTIONS` true, `GITHUB_JOB` android: a guard against accidents, not a control). The property seen any other
 * way (a `gradle.properties` file, the environment, another machine or job) fails the build. Removed, with CI's skip,
 * by the change that pins production.
 */
val allowUnpinnedProduction: Boolean = run {
    val name = "vettidAllowUnpinnedProduction"
    val seen = providers.gradleProperty(name).isPresent
    val onCommandLine = gradle.startParameter.projectProperties[name] == "true"
    val inherited = System.getenv("ORG_GRADLE_PROJECT_$name") != null || System.getProperty("org.gradle.project.$name") != null
    // A gradle.properties that also sets it (Gradle's user home, the build's root, this project): the command line would
    // win over it, so it is looked for, not inferred from the value.
    val inFile = listOf(File(gradle.gradleUserHomeDir, "gradle.properties"), rootDir.resolve("gradle.properties"), projectDir.resolve("gradle.properties"))
        .filter { it.isFile }
        .any { f -> Properties().apply { f.inputStream().use { load(it) } }.containsKey(name) }
    val ciJob = System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("GITHUB_JOB") == "android"
    val honored = onCommandLine && !inherited && !inFile && ciJob
    if (seen && !honored) {
        throw GradleException(
            "-P$name is honored only on the command line of CI's android job (ANDROID-PLAN §4 \"The one exception\"): " +
                "not from gradle.properties, the environment or a system property, and not elsewhere",
        )
    }
    honored
}

val releaseLogSynthetic = rootProject.layout.projectDirectory.dir("core/attestation/src/test/resources/release-log/synthetic")

val releaseLogPinnedSource = rootProject.layout.projectDirectory.file(
    "core/attestation/src/main/kotlin/com/vettid/core/attestation/releaselog/ReleaseLogPinned.kt",
)

val releaseLogGateSelfTest = tasks.register<ReleaseLogGateSelfTest>("checkReleaseLogGateSelfTest") {
    fixtures.set(rootProject.layout.projectDirectory.dir("tools/release-log/fixtures"))
}

tasks.register<ReleaseLogPinnedCheck>("checkReleaseLogPinned") {
    dependsOn(releaseLogGateSelfTest)
    source.set(releaseLogPinnedSource)
    val root = rootProject.layout.projectDirectory.file(ReleaseLogGate.PRODUCTION_ROOT)
    if (root.asFile.isFile) productionRoot.set(root)
}

androidComponents {
    // The `foss` distribution is built for release only (production: F-Droid and the direct download); every other
    // build type is `full`, as before the distributions existed: no variant is built or tested twice. There is no
    // `full` release (owner decision 2026-12-12): nothing ships it, and an APK that cannot be built cannot be signed
    // by mistake. CI checks that no task of the `full` release exists (`:app:assembleFullRelease` is not found).
    beforeVariants(selector().withFlavor("distribution" to "foss")) { it.enable = it.buildType == "release" }
    beforeVariants(selector().withFlavor("distribution" to "full").withBuildType("release")) { it.enable = false }
    // Unit tests of the production release too (AGP makes them for debug only), the `foss` one: production ships
    // `foss` only (owner decision 2026-12-12). `src/testRelease` holds what must hold in the release's own
    // configuration (ReleaseCallGateTest: calls are in every build, owner decision 2026-11-14). Only the package
    // `com.vettid.app.release` runs there (the filter below): the app's other tests are written for the debug build and
    // fail under release. A test in `src/testRelease` outside that package never runs.
    beforeVariants(selector().withBuildType("release").withFlavor("distribution" to "foss")) {
        (it as HasHostTestsBuilder).hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }

    // Google push's options in BuildConfig: the `full` distribution only.
    onVariants(selector().withFlavor("distribution" to "full")) { v ->
        val fcm = fcmOptions(v.buildType!!)
        for ((field, option) in listOf("FCM_APPLICATION_ID" to "ApplicationId", "FCM_PROJECT_ID" to "ProjectId", "FCM_API_KEY" to "ApiKey", "FCM_SENDER_ID" to "SenderId")) {
            v.buildConfigFields!!.put(field, BuildConfigField("String", "\"${fcm?.get(option).orEmpty()}\"", null))
        }
    }

    onVariants { v ->
        val foss = v.flavorName == "foss"
        // The task names of the `full` distribution are the ones from before the distributions (checkStagingApk,
        // checkStagingPushManifest, …). `foss`, the release: checkFossReleasePushManifest, checkFossReleaseApplicationId,
        // checkFossReleaseApk.
        val name = if (foss) v.name.cap() else v.buildType!!.cap()
        val media = tasks.register<MediaPermissionCheck>("check${v.name.cap()}MediaPermissions") {
            manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
        val backgroundLocation = tasks.register<BackgroundLocationCheck>("check${v.name.cap()}BackgroundLocation") {
            manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
        // Every build of every variant (`full`'s debug, devStack and staging; the `foss` release) runs both: APKs,
        // bundles and unit tests (not pre*Build, which the merged manifest itself depends on).
        tasks.matching { t ->
            t.name in setOf("assemble${v.name.cap()}", "bundle${v.name.cap()}", "test${v.name.cap()}UnitTest")
        }.configureEach { dependsOn(media, backgroundLocation) }
        tasks.register<PushManifestCheck>("check${name}PushManifest") {
            manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            pushConfigured.set(!foss && fcmOptions(v.buildType!!) != null)
            this.foss.set(foss)
        }
        // The application id of each release-like build (ANDROID-PLAN 0.1.35 §5), and its own account site only.
        val staging = v.buildType == "staging"
        if (staging || v.buildType == "release") {
            tasks.register<ApplicationIdCheck>("check${name}ApplicationId") {
                manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                applicationId.set(
                    when {
                        staging -> stagingApplicationId
                        walletInRelease -> "$releaseApplicationId.walletcheck"
                        else -> releaseApplicationId
                    },
                )
                requiredHosts.set(listOf(if (staging) stagingAccountHost else productionAccountHost))
                forbiddenHosts.set(listOf(if (staging) productionAccountHost else stagingAccountHost))
            }
        }
        if (staging || v.buildType == "release") {
            tasks.register<CallsApkCheck>("check${name}Calls") {
                apkDir.set(v.artifacts.get(SingleArtifact.APK))
                manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                expected.set(true)
                abis.set(if (staging) AbiRules.ALL else AbiRules.RELEASE)
            }
        }
        if (staging || v.buildType == "release") {
            tasks.register<WalletApkCheck>("check${name}Wallet") {
                apkDir.set(v.artifacts.get(SingleArtifact.APK))
                expected.set(staging || walletInRelease)
                abis.set(if (staging) AbiRules.ALL else AbiRules.RELEASE)
            }
        }
        if (staging) {
            tasks.register<CallsTestCheck>("check${name}CallsTest") {
                apkDir.set(v.artifacts.get(SingleArtifact.APK))
                manifest.set(v.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                acknowledged.set(providers.gradleProperty("vettidCallsTestChecked").orNull == "true")
            }
        }
        // Every production release build waits for the release log gate (above); CI alone builds one unpinned.
        if (v.buildType == "release" && !allowUnpinnedProduction) {
            val pre = "pre${v.name.cap()}Build"
            tasks.matching { it.name == pre }.configureEach { dependsOn("checkReleaseLogPinned") }
        }
        if (v.buildType == "release" || v.buildType == "staging") {
            tasks.register<ReleaseLogSyntheticCheck>("check${name}ReleaseLogSynthetic") {
                apkDir.set(v.artifacts.get(SingleArtifact.APK))
                synthetic.set(releaseLogSynthetic)
            }
        }
        when (v.buildType) {
            "release" -> {
                check(foss) { "the release is the foss distribution's only (beforeVariants above)" }
                tasks.register<ReleaseAbiCheck>("check${name}Abi") { apkDir.set(v.artifacts.get(SingleArtifact.APK)) }
                val contents = tasks.register<ApkContentCheck>("checkFossReleaseApkContents") {
                    dependsOn(
                        "check${name}PushManifest", "check${name}ApplicationId", "check${name}Calls", "check${name}Wallet", "check${name}Abi",
                        "check${name}ReleaseLogSynthetic",
                    )
                    apkDir.set(v.artifacts.get(SingleArtifact.APK))
                    // Each environment has its own Firebase project (PUSH-GATEWAY §10.4): never the other one's app.
                    forbidden.set(
                        stagingPins + devOnly + listOfNotNull(fcmOptions("staging")?.get("ApplicationId")) +
                            CallsTestCheck.MARKER + "calltest_" + (if (walletInRelease) emptyList() else walletMarkers),
                    )
                    required.set(productionPins + callsMarkers + (if (walletInRelease) walletMarkersReached else emptyList()))
                }
                val runtime = configurations.named("${v.name}RuntimeClasspath")
                tasks.register<NoGoogleCheck>("checkFossReleaseApk") {
                    dependsOn(contents)
                    graph.set(runtime.flatMap { it.incoming.resolutionResult.rootComponent })
                    apkDir.set(v.artifacts.get(SingleArtifact.APK))
                }
            }
            "staging" -> tasks.register<ApkContentCheck>("checkStagingApk") {
                dependsOn(
                    "check${name}PushManifest", "check${name}ApplicationId", "check${name}Calls", "check${name}CallsTest", "check${name}Wallet",
                    "check${name}ReleaseLogSynthetic",
                )
                apkDir.set(v.artifacts.get(SingleArtifact.APK))
                forbidden.set(productionPins + devOnly + listOfNotNull(fcmOptions("release")?.get("ApplicationId")))
                required.set(stagingPins)
            }
        }
    }
}

// The release's unit tests: `src/testRelease` only (see the host tests enabled above).
tasks.withType<Test>().matching { it.name == "testFossReleaseUnitTest" }.configureEach {
    filter { includeTestsMatching("com.vettid.app.release.*") }
}
// The source scans in `src/test` (InitOrderSourceTest, HttpClientSourceTest, …) read the sources of every module and
// source set, not only this variant's: those files are the tests' inputs too, so a change anywhere runs them again.
tasks.withType<Test>().configureEach {
    inputs.files(
        fileTree(rootDir) {
            include("app/src/**/*.kt", "core/*/src/**/*.kt", "feature/*/src/**/*.kt")
            exclude("**/src/*test*/**", "**/src/*Test*/**")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("scannedSources")
}
// AGP adds `src/test` to every variant's unit tests; the release's run none of them, so they are not compiled either.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().matching { it.name == "compileFossReleaseUnitTestKotlin" }.configureEach {
    val shared = project.layout.projectDirectory.dir("src/test").asFile.path + File.separator
    exclude { it.file.path.startsWith(shared) }
}

// The `full` distribution's per-variant tasks keep the names they had before the distributions (CI, the READMEs and
// devstack/README.md use them): `:app:testDebugUnitTest` is `:app:testFullDebugUnitTest`, and so on. Without these,
// a root `./gradlew testDebugUnitTest` would silently skip the app's own tests. The release is `foss` alone (above):
// `testReleaseUnitTest` runs `testFossReleaseUnitTest`, and `lintRelease` `lintFossRelease`.
afterEvaluate {
    for (type in listOf("debug", "devStack", "staging", "release")) {
        val t = type.cap()
        for ((alias, target) in listOf(
            "test${t}UnitTest" to (if (type == "release") "testFossReleaseUnitTest" else "testFull${t}UnitTest"),
            "lint$t" to (if (type == "release") "lintFossRelease" else "lintFull$t"),
            "install$t" to "installFull$t",
            "uninstall$t" to "uninstallFull$t",
            "connected${t}AndroidTest" to "connectedFull${t}AndroidTest",
        )) {
            if (target in tasks.names && alias !in tasks.names) {
                tasks.register(alias) {
                    group = if (type == "release") "foss distribution" else "full distribution"
                    description = "Runs $target (the name from before the distributions)."
                    dependsOn(target)
                }
            }
        }
    }
}

dependencies {
    constraints {
        // guava reaches the app only through CameraX and media3 (33.3.1-android). Before 33.7.2 its CompactHashMap,
        // CompactHashSet and MapMakerInternalMap allocate a size read from a Java-serialized stream unchecked
        // (GHSA-xxph-c9ww-hj94). The app reads no Java-serialized data; the floor keeps a release clear of it anyway.
        implementation(libs.guava) { because("GHSA-xxph-c9ww-hj94") }
    }
    implementation(projects.core.ui)
    implementation(projects.core.data)
    implementation(projects.core.notify)
    // Sharing the member's location (ANDROID-PLAN §4 "Location", L1a): in both distributions, no Google code, no background location.
    implementation(projects.core.location)
    // The map is given the shared HTTP client (AppModule.locationRepository); the libraries are :core:map's.
    implementation(projects.core.map)
    // Calls: every build, release included (owner decision 2026-11-14; CallsApkCheck above).
    implementation(projects.core.calls)
    implementation(projects.feature.calls)
    // Wallet (ANDROID-PLAN §4 "Wallet", W1): not in production builds until it is promoted (see walletInRelease above).
    for (type in listOf("debug", "devStack", "staging")) {
        "${type}Implementation"(projects.core.chain)
        "${type}Implementation"(projects.core.wallet)
        "${type}Implementation"(projects.feature.wallet)
    }
    if (walletInRelease) {
        "releaseImplementation"(projects.core.chain)
        "releaseImplementation"(projects.core.wallet)
        "releaseImplementation"(projects.feature.wallet)
    }
    // Google push: the `full` distribution only. Looked up by path, not by accessor: an F-Droid build removes the
    // module's directory, and settings.gradle.kts then does not include it (the `foss` distribution never needs it).
    findProject(":core:push-fcm")?.let { "fullImplementation"(it) }
    // Configuration.Provider only (DistributionApplication of `full`): WorkManager itself is used by :core:push-fcm.
    "fullImplementation"(libs.androidx.work.runtime)
    implementation(projects.feature.messages)
    implementation(projects.feature.connections)
    implementation(projects.feature.approvals)
    implementation(projects.feature.items)
    implementation(projects.feature.history)
    implementation(projects.feature.devices)
    implementation(projects.feature.votes)
    implementation(projects.feature.credential)
    implementation(projects.feature.settings)
    implementation(projects.feature.notifications)
    implementation(projects.feature.onboarding)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    "devStackImplementation"(libs.androidx.compose.ui.tooling)
    // TEST-ONLY helpers (the dev stack's control API and TEST attestation CA): devStack builds only.
    "devStackImplementation"(projects.core.testing)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    // TagColorsViewModelTest: the in-memory tags and owner check (TEST ONLY).
    testImplementation(projects.core.testing)
    // (GC #20071) InputGuard's test-only window hook (OwnerCheckInputTest).
    testImplementation(testFixtures(projects.core.ui))
    // The account sheet rendered under Robolectric (as :core:ui's FormScaffoldHeaderTest).
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)

    // The A3 exit test (devStack build, on the phone against the local dev stack) and Compose UI tests.
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    // Espresso 3.7 for API 37 (the version Compose's test library pulls in calls a removed InputManager method).
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}
