package com.vettid.app.di

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.vettid.app.env.currentEnvironment
import com.vettid.app.net.ConnectivityGate
import com.vettid.app.net.PoolEviction
import com.vettid.core.data.account.SetupLinkInbox
import com.vettid.core.data.social.InviteLinkInbox
import com.vettid.core.data.env.AppEnvironment
import com.vettid.core.data.feed.FeedRepository
import com.vettid.core.data.prefs.NotificationMode
import com.vettid.core.data.prefs.PushMemory
import com.vettid.core.data.vault.BackgroundVault
import com.vettid.core.data.vault.PushVault
import com.vettid.core.notify.AndroidPoster
import com.vettid.core.notify.AndroidServiceControl
import com.vettid.core.notify.BootStart
import com.vettid.core.notify.FeedNotifier
import com.vettid.core.notify.ModeController
import com.vettid.core.notify.NoVaultSweep
import com.vettid.core.notify.NotificationOpenInbox
import com.vettid.core.notify.NotifySettings
import com.vettid.core.notify.NotifyVisibility
import com.vettid.core.notify.PushControl
import com.vettid.core.notify.PushMemoryStore
import com.vettid.core.notify.PushProvider
import com.vettid.core.notify.PushRegState
import com.vettid.core.notify.PushRegistrar
import com.vettid.core.notify.ServiceStatus
import com.vettid.core.notify.VaultNotifySource
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.location.LocationRepository
import com.vettid.core.data.prefs.NotificationPreviews
import com.vettid.core.location.AndroidLocationPlatform
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import com.vettid.app.BuildConfig
import com.vettid.core.data.lock.AppLock
import com.vettid.core.data.lock.ScreenshotAllowance
import com.vettid.core.data.lock.FileWrappedKeyFile
import com.vettid.core.data.lock.KeystoreAppLockKeys
import com.vettid.core.data.prefs.DataStorePreferencesRepository
import com.vettid.core.data.prefs.PreferencesRepository
import com.vettid.core.data.items.ItemsRepository
import com.vettid.core.data.items.SharingRepository
import com.vettid.core.data.social.ApprovalsRepository
import com.vettid.core.data.social.ConnectionsRepository
import com.vettid.core.data.social.MessagesRepository
import com.vettid.core.data.vault.AccountRepository
import com.vettid.core.data.vault.CanaryManifestInbox
import com.vettid.core.data.vault.CanaryManifestRepository
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.RelaySafetyNet
import com.vettid.core.data.vault.OwnerCheckRepository
import com.vettid.core.data.devices.DevicesRepository
import com.vettid.core.data.devices.ItemWaysList
import com.vettid.core.data.devices.ItemWaysRepository
import com.vettid.core.data.devices.PairingRepository
import com.vettid.core.data.presence.PresenceRepository
import com.vettid.core.data.votes.VotesRepository
import com.vettid.core.data.vault.HistoryExportRepository
import com.vettid.core.data.vault.HistoryRepository
import com.vettid.core.data.vault.ProfileRepository
import com.vettid.core.data.vault.ReleaseNotesClient
import com.vettid.core.data.vault.ReleaseNotesRepository
import com.vettid.core.data.vault.ReleaseUpdateRepository
import com.vettid.core.data.vault.VaultManager
import com.vettid.core.data.vault.TimeScaleSource
import com.vettid.core.data.vault.VaultRepository
import com.vettid.core.data.wipe.AndroidWipeTargets
import com.vettid.core.data.wipe.AppDataClear
import com.vettid.core.data.wipe.LocalWipe
import com.vettid.core.data.wipe.WipeHook
import com.vettid.core.relay.NetworkGate
import com.vettid.core.relay.TransportRetry
import com.vettid.core.relay.fixedUserAgent
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

/** The process-wide scope (mailbox collector, event observer). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppScope

@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one provider per binding
object AppModule {
    private const val READ_TIMEOUT_S = 70L

    @Provides
    @Singleton
    fun environment(): AppEnvironment = currentEnvironment

    @Provides
    @Singleton
    @AppScope
    fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + safetyNet)

    /**
     * A relay or transport error that escapes a coroutine of the process scope is logged, never fatal; anything else
     * crashes. Class names only, never a message (the owner's rule, 2026-10-23); the stack frames are kept in every
     * build (the owner, 2026-10-23: they carry no data, and a crash report without them cannot be traced).
     */
    private val safetyNet = RelaySafetyNet(
        onRelayError = { e -> android.util.Log.w("VettID", RelaySafetyNet.relayLine(e)) },
        fatal = RelaySafetyNet.crash(keepFrames = true),
    )

    /** One pool for every client derived from [http]; emptied when the network changes or the app comes back (VettIdApplication). */
    @Provides
    @Singleton
    fun connectionPool(): ConnectionPool = ConnectionPool()

    @Provides
    @Singleton
    fun networkGate(@ApplicationContext context: Context, eviction: PoolEviction): NetworkGate =
        ConnectivityGate(context, onNewNetwork = { eviction.evict() })

    /** Empties [connectionPool] on the IO dispatcher: closing a TLS connection writes to the network. */
    @Provides
    @Singleton
    fun poolEviction(pool: ConnectionPool, @AppScope scope: CoroutineScope): PoolEviction = PoolEviction(pool, scope)

    /** Transport failures while the phone wakes from Doze are retried before anything reaches the screen ([TransportRetry]). */
    @Provides
    @Singleton
    fun http(pool: ConnectionPool, gate: NetworkGate): OkHttpClient = OkHttpClient.Builder()
        .connectionPool(pool)
        .addInterceptor(TransportRetry(gate))
        .fixedUserAgent()
        .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    @Provides
    @Singleton
    fun vaultManager(
        @ApplicationContext context: Context,
        env: AppEnvironment,
        http: OkHttpClient,
        @AppScope scope: CoroutineScope,
        wipe: LocalWipe,
    ): VaultManager = VaultManager(context, env, http, scope, deviceName = Build.MODEL ?: "Android", wiper = wipe)

    /** The way out of a wipe that did not finish: VettID's data on this phone erased by the system (local only). */
    @Provides
    @Singleton
    fun appDataClear(@ApplicationContext context: Context): AppDataClear = AppDataClear.android(context)

    /** The wipe of a replaced phone (owner decision, 2026-10-05): what it erases, and the in-memory state it resets. */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // a provider's parameters are what it is built from
    fun localWipe(
        @ApplicationContext context: Context,
        prefs: PreferencesRepository,
        appLock: AppLock,
        setupLinks: SetupLinkInbox,
        inviteLinks: InviteLinkInbox,
        canaryManifests: CanaryManifestInbox,
        moduleHooks: Set<@JvmSuppressWildcards WipeHook>,
    ): LocalWipe = LocalWipe(
        AndroidWipeTargets(context),
        hooks = wipeHooks(
            moduleHooks,
            listOf(
                { appLock.reset() },
                { prefs.clear() },
                { setupLinks.consume() },
                { inviteLinks.consume() },
                { canaryManifests.consume() },
            ),
        ),
    )

    /**
     * The wipe's in-memory steps: the modules' hooks first ([WipeHook]: the wallet's generation moves before any store is reset
     * or erased), then the app's own. [LocalWipe.resetMemory] runs every one even if one throws.
     */
    internal fun wipeHooks(moduleHooks: Set<WipeHook>, own: List<suspend () -> Unit>): List<suspend () -> Unit> =
        moduleHooks.map { h -> suspend { h.run() } } + own

    @Provides
    fun accountRepository(m: VaultManager): AccountRepository = m

    @Provides
    fun vaultRepository(m: VaultManager): VaultRepository = m

    @Provides
    fun credentialRepository(m: VaultManager): CredentialRepository = m

    @Provides
    fun moveRepository(m: VaultManager): MoveRepository = m

    @Provides
    fun ownerCheckRepository(m: VaultManager): OwnerCheckRepository = m.ownerCheck

    @Provides
    fun timeScaleSource(m: VaultManager): TimeScaleSource = m

    @Provides
    fun profileRepository(m: VaultManager): ProfileRepository = m.profile

    @Provides
    fun historyRepository(m: VaultManager): HistoryRepository = m.history

    @Provides
    fun historyExportRepository(m: VaultManager): HistoryExportRepository = m.historyExport

    @Provides
    fun devicesRepository(m: VaultManager): DevicesRepository = m.devices

    @Provides
    fun itemWaysRepository(m: VaultManager): ItemWaysRepository = m.itemWays

    @Provides
    fun itemWaysList(m: VaultManager): ItemWaysList = m.itemWays

    @Provides
    fun pairingRepository(m: VaultManager): PairingRepository = m.pairing

    @Provides
    fun votesRepository(m: VaultManager): VotesRepository = m.votes

    @Provides
    fun presenceRepository(m: VaultManager): PresenceRepository = m.presence

    /**
     * Sharing the member's location (ANDROID-PLAN §4 "Location", L1a): the platform's positions and the foreground service are
     * attached to the manager's sharing here. The application injects it at the start of the process, so that the shares of
     * an earlier run are taken up again at the first unlock. The notification says a first name only while no cover is up
     * (the app lock's) and the member's notifications show names.
     */
    @Provides
    @Singleton
    fun locationRepository(
        @ApplicationContext context: Context,
        m: VaultManager,
        prefs: PreferencesRepository,
        appLock: AppLock,
        http: OkHttpClient,
        @AppScope scope: CoroutineScope,
    ): LocationRepository {
        // The map's client derives from the shared one (its pool, network gate and retry), never a client of its own.
        com.vettid.core.map.MapNetwork.install(http)
        val names = combine(
            m.social.connections,
            appLock.coverFlow(scope),
            prefs.preferences.map { it.notificationPreviews != NotificationPreviews.NOTHING },
        ) { connections, covered, show ->
            if (covered || !show) {
                emptyMap()
            } else {
                connections.mapNotNull { c -> AccountNames.cleaned(c.firstName)?.let { c.id to it } }.toMap()
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
        m.location.attach(AndroidLocationPlatform(context, m.location, names))
        return m.location
    }

    @Provides
    fun itemsRepository(m: VaultManager): ItemsRepository = m.items

    @Provides
    fun sharingRepository(m: VaultManager): SharingRepository = m.sharing

    @Provides
    fun feedRepository(m: VaultManager): FeedRepository = m.feed

    // --- the notification modes (ANDROID-PLAN 0.1.23 D7) ---

    @Provides
    fun backgroundVault(m: VaultManager): BackgroundVault = m

    // The PushProvider is the distribution's: Google push in `full`, none in `foss` (DistributionModule).

    @Provides
    fun pushVault(m: VaultManager): PushVault = m

    @Provides
    fun pushControl(r: PushRegistrar): PushControl = r

    /** The registration with the member's vault: `app_id` is this build's application id. */
    @Provides
    @Singleton
    fun pushRegistrar(
        @ApplicationContext context: Context,
        prefs: PreferencesRepository,
        m: VaultManager,
        push: PushProvider,
        @AppScope scope: CoroutineScope,
    ): PushRegistrar = PushRegistrar(
        scope,
        push,
        m,
        appId = context.packageName,
        memory = object : PushMemoryStore {
            override suspend fun load(): PushMemory = prefs.preferences.first().push

            override suspend fun save(m: PushMemory) = prefs.setPushMemory(m)
        },
        mode = { prefs.preferences.first().effectiveNotificationMode },
        // Steps only: the registrar never passes a token or a challenge code here.
        log = { android.util.Log.i("PushRegistrar", it) },
    )

    @Provides
    @Singleton
    fun serviceStatus(): ServiceStatus = ServiceStatus()

    @Provides
    @Singleton
    fun notifyVisibility(): NotifyVisibility = NotifyVisibility()

    @Provides
    @Singleton
    fun notificationOpenInbox(feed: dagger.Lazy<FeedNotifier>, manager: VaultManager): NotificationOpenInbox =
        NotificationOpenInbox { feed.get().onDismissed(it) } // the tag of an item notification is its item id
            // The member's own lock on this phone drops a tap not yet taken. A lock the phone only learns of (the vault locked
            // itself, or elsewhere) does not: the tap that woke the app may come just before it, and opens after the unlock.
            .also { taps -> manager.onBeforeLock { taps.vaultClosed() } }

    /** A wipe from a closed vault (a replaced phone) also drops a notification tap not yet taken. Lazy: the inbox needs the manager. */
    @Provides
    @dagger.multibindings.IntoSet
    fun notificationTapsWipe(taps: dagger.Lazy<NotificationOpenInbox>): com.vettid.core.data.wipe.WipeHook =
        com.vettid.core.data.wipe.WipeHook { taps.get().vaultClosed() }

    @Provides
    @Singleton
    fun modeController(
        @ApplicationContext context: Context,
        prefs: PreferencesRepository,
        m: VaultManager,
        push: PushProvider,
        registrar: PushRegistrar,
        @AppScope scope: CoroutineScope,
    ): ModeController = ModeController(
        scope, prefs.preferences.map { it.effectiveNotificationMode }, m.phase, AndroidServiceControl(context), push, registrar,
    )

    /**
     * After a reboot or an app update: the service, if the mode is the on-phone service (or Google push cannot
     * deliver for now, which the registration says a moment later) and the phone has a vault.
     */
    @Provides
    fun bootStart(prefs: PreferencesRepository, m: VaultManager, modes: ModeController, registrar: PushRegistrar): BootStart = BootStart {
        val mode = prefs.preferences.first().effectiveNotificationMode
        modes.apply(mode, m.enrolledOnThisPhone)
        if (mode == NotificationMode.PUSH && m.enrolledOnThisPhone) {
            withTimeoutOrNull(BOOT_PUSH_WAIT_MS) { registrar.status.first { it.state != PushRegState.OFF } }
            modes.apply(mode, m.enrolledOnThisPhone)
        }
    }

    private const val BOOT_PUSH_WAIT_MS = 3_000L

    @Provides
    @Singleton
    fun feedNotifier(
        @ApplicationContext context: Context,
        prefs: PreferencesRepository,
        m: VaultManager,
        visibility: NotifyVisibility,
        appLock: AppLock,
        @AppScope scope: CoroutineScope,
    ): FeedNotifier = FeedNotifier(
        scope,
        // The cover is up while the app lock is locked, and until its state is known (AppLockGate shows the lock, or "starting").
        VaultNotifySource(m, scope, appLock.coverFlow(scope), appLock::wouldShowLock) { context.resources },
        prefs.preferences.map { NotifySettings(it.effectiveNotificationMode, it.notificationPreviews) }
            .stateIn(scope, SharingStarted.Eagerly, NotifySettings(NotificationMode.OFF)), // until the preferences are read
        visibility.visible,
        { context.resources },
        AndroidPoster(context),
    )

    @Provides
    fun canaryManifestRepository(m: VaultManager): CanaryManifestRepository = m.canary

    @Provides
    fun releaseUpdateRepository(m: VaultManager): ReleaseUpdateRepository = m.releaseUpdate

    /** VAULT-MESSAGING 0.45.0 §11.14.9 step 7: a lost answer's decision while the app is in the background. */
    @Provides
    @Singleton
    fun changeDecisionNotifier(
        @ApplicationContext context: Context,
        m: VaultManager,
        @AppScope scope: CoroutineScope,
    ): com.vettid.app.notify.ChangeDecisionNotifier = com.vettid.app.notify.ChangeDecisionNotifier(context, m, scope)

    /** Release L's Q4 (owner decision 2026-10-23): the pending lock's job, and its notice in the background. */
    @Provides
    @Singleton
    fun pendingLockNotifier(
        @ApplicationContext context: Context,
        m: VaultManager,
        @AppScope scope: CoroutineScope,
    ): com.vettid.app.notify.PendingLockNotifier = com.vettid.app.notify.PendingLockNotifier(context, m, scope)

    /** No vault on this phone: no notification of VettID stays (owner report 2026-10-11). */
    @Provides
    @Singleton
    fun noVaultSweep(@ApplicationContext context: Context, m: VaultManager, @AppScope scope: CoroutineScope): NoVaultSweep =
        NoVaultSweep(scope, m.phase) { context.getSystemService(NotificationManager::class.java)?.cancelAll() }

    /**
     * What's new (ANDROID-PLAN 0.1.31): the channel's release log on the pinned manifest's host, in memory only.
     * The client refuses redirects, sends no cookies and times out after 10 s.
     */
    @Provides
    @Singleton
    fun releaseNotesRepository(env: AppEnvironment, http: OkHttpClient): ReleaseNotesRepository =
        ReleaseNotesClient(env.http(http), env.endpoints.manifestUrl)

    /** Scan to add items (GC #22684): the claim client, on snacks.vettid.org only. */
    @Provides
    @Singleton
    fun snackClaims(env: AppEnvironment, http: OkHttpClient): com.vettid.core.data.items.SnackClaims =
        com.vettid.core.data.items.SnackClaimClient(env.http(http))

    @Provides
    @Singleton
    fun snackLinkInbox(): com.vettid.core.data.items.SnackLinkInbox = com.vettid.core.data.items.SnackLinkInbox()

    /** A wipe drops a waiting scan-to-add link. */
    @Provides
    @dagger.multibindings.IntoSet
    fun snackLinkWipeHook(inbox: com.vettid.core.data.items.SnackLinkInbox): com.vettid.core.data.wipe.WipeHook =
        com.vettid.core.data.wipe.WipeHook { inbox.clear() }

    @Provides
    fun connectionsRepository(m: VaultManager): ConnectionsRepository = m.social

    @Provides
    fun messagesRepository(m: VaultManager): MessagesRepository = m.social

    @Provides
    fun attachmentsRepository(m: VaultManager): com.vettid.core.data.social.AttachmentsRepository = m.attachments

    @Provides
    fun approvalsRepository(m: VaultManager): ApprovalsRepository = m.social

    @Provides
    @Singleton
    fun preferences(@ApplicationContext context: Context): PreferencesRepository = DataStorePreferencesRepository(context)

    @Provides
    @Singleton
    fun appLock(@ApplicationContext context: Context, prefs: PreferencesRepository): AppLock =
        AppLock(
            prefs, KeystoreAppLockKeys(), FileWrappedKeyFile(File(context.noBackupFilesDir, "app-lock.bin")),
            com.vettid.app.lock.AndroidCoverAlarm(context),
        )

    /**
     * "Allow screenshots" (A6 audit S1): off in release and staging builds until the member turns it on; on in the
     * development builds (debug, devStack), whose screens are screenshotted all the time.
     */
    @Provides
    @Singleton
    fun screenshotAllowance(@AppScope scope: CoroutineScope): ScreenshotAllowance =
        ScreenshotAllowance(onByDefault = BuildConfig.DEBUG, scope = scope, now = android.os.SystemClock::elapsedRealtime)

    @Provides
    @Singleton
    fun setupLinkInbox(): SetupLinkInbox = SetupLinkInbox()

    @Provides
    @Singleton
    fun inviteLinkInbox(): InviteLinkInbox = InviteLinkInbox()

    @Provides
    @Singleton
    fun canaryManifestInbox(): CanaryManifestInbox = CanaryManifestInbox()
}
