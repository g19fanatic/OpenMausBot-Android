package com.openmausbot.companion

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.ProcessLifecycleOwner
import com.openmausbot.companion.audio.VoicePreviewPlayer
import com.openmausbot.companion.audio.VoiceNotePlayer
import com.openmausbot.companion.avatar.AvatarDiskCache
import com.openmausbot.companion.avatar.AvatarImageStore
import com.openmausbot.companion.connector.DeviceToolDispatcher
import com.openmausbot.companion.connector.PhoneJobCoordinator
import com.openmausbot.companion.connector.SmsSentLog
import com.openmausbot.companion.core.Session
import com.openmausbot.companion.core.SseDiagnostics
import com.openmausbot.companion.core.TokenStore
import com.openmausbot.companion.discovery.NsdDiscovery
import com.openmausbot.companion.lifecycle.AlwaysOnConnectionService
import com.openmausbot.companion.lifecycle.AlwaysOnConnectionState
import com.openmausbot.companion.lifecycle.ServiceProcessAnchor
import com.openmausbot.companion.lifecycle.SessionLingerController
import com.openmausbot.companion.lifecycle.installSessionLinger
import com.openmausbot.companion.notifications.LocalNotificationPoster
import com.openmausbot.companion.permissions.CompanionPermissions
import com.openmausbot.companion.sharing.ShareInbox
import com.openmausbot.companion.storage.AlwaysOnPreferences
import com.openmausbot.companion.storage.DataStoreConnectionStore
import com.openmausbot.companion.storage.DeviceConnectorPreferences
import com.openmausbot.companion.storage.OnboardingPreferences
import com.openmausbot.companion.storage.KeystoreTokenStore
import com.openmausbot.companion.ui.FilePreviews
import com.openmausbot.companion.ui.MessageBitmapCache
import com.openmausbot.companion.ui.UiPreferences
import com.openmausbot.companion.wear.WearConnectionPublisher
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application entry: owns the long-lived [Session] and wires
 * [ProcessLifecycleOwner] the way iOS `scenePhase` drives connect and linger.
 */
class OpenMausApp : Application() {
    private val appJob = SupervisorJob()
    val appScope = CoroutineScope(appJob + Dispatchers.Main.immediate)
    private val networkAvailable = MutableStateFlow(true)

    lateinit var session: Session
        private set

    /**
     * The one token store shared by [Session] and the Wear OS sync service, so
     * a watch request reads the exact token the active connection was paired
     * with instead of opening a second encrypted store.
     */
    internal lateinit var tokenStore: TokenStore
        private set

    /** Phone-side publisher for the Wear OS connection-info DataItem. */
    internal lateinit var wearConnectionPublisher: WearConnectionPublisher
        private set

    lateinit var notifications: LocalNotificationPoster
        private set
    lateinit var discovery: NsdDiscovery
        private set
    lateinit var permissions: CompanionPermissions
        private set

    /**
     * One instance for the whole process: [Session] writes the first-pair
     * education marker into it as part of committing a pairing, and the root
     * router reads it to decide whether that step is due.
     */
    lateinit var onboarding: OnboardingPreferences
        private set
    lateinit var avatars: AvatarImageStore
        private set
    lateinit var voicePreview: VoicePreviewPlayer
        private set
    lateinit var voiceNotes: VoiceNotePlayer
        private set
    lateinit var linger: SessionLingerController
        private set
    lateinit var shareInbox: ShareInbox
        private set
    lateinit var alwaysOn: AlwaysOnPreferences
        private set
    lateinit var deviceConnectorPreferences: DeviceConnectorPreferences
        private set
    lateinit var smsSentLog: SmsSentLog
        private set
    lateinit var deviceToolDispatcher: DeviceToolDispatcher
        private set
    lateinit var phoneJobCoordinator: PhoneJobCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        UiPreferences.init(this)
        SseDiagnostics.observer = { failure ->
            android.util.Log.w(
                "OpenMausSse",
                "decode failed kind=${failure.kind ?: "-"} error=${failure.errorType}",
            )
        }
        com.openmausbot.companion.ui.updateChiefCallShortcut(
            context = this,
            chiefName = null,
            isJa = java.util.Locale.getDefault().language == "ja",
        )
        shareInbox = ShareInbox()
        ShareInbox.cleanStale(cacheDir)
        // Launch stays non-blocking. The preview store awaits the shared
        // completion barrier on its own IO coroutine before writing anything.
        FilePreviews.startStaleCleanup(this, appScope)
        notifications = LocalNotificationPoster(this)
        discovery = NsdDiscovery(this)
        permissions = CompanionPermissions(this)
        onboarding = OnboardingPreferences(this)
        deviceConnectorPreferences = DeviceConnectorPreferences(this)
        smsSentLog = SmsSentLog(this)
        deviceToolDispatcher = DeviceToolDispatcher(
            context = this,
            preferences = deviceConnectorPreferences,
            permissions = permissions,
            smsSentLog = smsSentLog,
            onDirectSmsSent = notifications::postDirectSmsSent,
        )
        observeNetworkAvailability()
        val deviceNameProvider: () -> String = {
            // User-visible device name; Settings.Global.DEVICE_NAME on API 25+.
            android.provider.Settings.Global.getString(contentResolver, "device_name")
                ?.takeIf { it.isNotBlank() }
                ?: android.os.Build.MODEL
        }
        val tokens = KeystoreTokenStore(this)
        tokenStore = tokens
        session = Session(
            scope = appScope,
            connectionStore = DataStoreConnectionStore(this),
            tokenStore = tokens,
            onboardingStore = onboarding,
            deviceNameProvider = deviceNameProvider,
            notificationSink = notifications,
            networkAvailable = networkAvailable,
            deviceToolHandler = deviceToolDispatcher::dispatch,
        )
        wearConnectionPublisher = WearConnectionPublisher(this)
        phoneJobCoordinator = PhoneJobCoordinator.forSession(
            scope = appScope,
            session = session,
            isLiveFlow = session.status
                .map { it is Session.Status.Live }
                .stateIn(appScope, SharingStarted.Eagerly, session.status.value is Session.Status.Live),
            connectionIdFlow = session.connection
                .map { it?.id }
                .stateIn(appScope, SharingStarted.Eagerly, session.connection.value?.id),
            configFlow = deviceConnectorPreferences.config,
            isCalendarGranted = permissions::calendarGranted,
            isContactsGranted = permissions::contactsGranted,
            isSmsDirectSupported = { BuildConfig.SMS_DIRECT_SUPPORTED },
            isSmsReadGranted = permissions::smsReadGranted,
            isSmsSendGranted = permissions::smsSendGranted,
            installIdProvider = deviceConnectorPreferences::installId,
            deviceNameProvider = deviceNameProvider,
            appVersionProvider = {
                runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName
                }.getOrNull()
            },
            dispatcher = deviceToolDispatcher,
        )
        phoneJobCoordinator.start()
        phoneJobCoordinator.observeLifecycle(ProcessLifecycleOwner.get().lifecycle)
        // Issue #49 Tier 2-6: authenticated avatar attachments are cached in
        // memory and (bounded, SHA-256-keyed, app-private cacheDir) on disk so
        // a previously seen avatar paints before/without the network. PC has
        // no server-rendered object-avatar image route, so `avatarUrl` is the
        // only remote-image source and the 2D mascot stays the fallback.
        avatars = AvatarImageStore(
            fetch = session::avatarData,
            disk = AvatarDiskCache(File(cacheDir, "avatars")),
        )
        voicePreview = VoicePreviewPlayer(this)
        voiceNotes = VoiceNotePlayer(this)

        // iOS resets the avatar cache inside signOut. Wait for launch-time
        // restore before observing Unpaired so a cold-start transient Unpaired
        // emission never wipes avatars or SmsSentLog on restart.
        appScope.launch {
            try {
                session.awaitRestored()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Restore reports its own failures; continue observing status changes.
            }
            session.status
                .map { it is Session.Status.Unpaired }
                .distinctUntilChanged()
                .collect { unpaired ->
                    if (unpaired) {
                        // Disk deletion is IO; keep it off the main dispatcher
                        // (appScope is Main.immediate).
                        withContext(Dispatchers.IO) {
                            avatars.clearBlocking()
                            smsSentLog.clear()
                        }
                        MessageBitmapCache.clear()
                    }
                }
        }

        // Foreground reconnects; background lingers. Cutting the stream at
        // onStop would drop a turn that completes seconds after Home — the
        // notification is produced by this stream and nothing else.
        // `session.linger()` on iOS (`ios/App/CompanionApp.swift:26`).
        linger = installSessionLinger(
            lifecycle = ProcessLifecycleOwner.get().lifecycle,
            session = session,
            scope = appScope,
            anchor = ServiceProcessAnchor(this),
            alwaysOn = { AlwaysOnConnectionState.active },
        )

        alwaysOn = AlwaysOnPreferences(this)
        // The setting is on until someone saves an explicit false. Start the
        // foreground service only once a pairing is actually restored, so an
        // unpaired phone does not post the "staying connected" notification.
        // A reboot is covered by AlwaysOnBootReceiver the same way.
        appScope.launch {
            session.connection.collect { connection ->
                if (alwaysOn.enabled.value && connection != null) {
                    AlwaysOnConnectionService.start(this@OpenMausApp)
                }
            }
        }

        // Wear OS connection-info sync. Waiting for the launch-time restore
        // avoids a transient null connection clearing a paired watch's item.
        // A null connection or an Unpaired session clears the phone-published
        // DataItem; otherwise the shared token store supplies the token and
        // the publisher skips writes when the content fingerprint is unchanged.
        appScope.launch {
            try {
                session.awaitRestored()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Restore reports its own failures; nothing is syncable yet.
            }
            combine(session.connection, session.status) { connection, status ->
                connection to (status is Session.Status.Unpaired)
            }.collect { (connection, unpaired) ->
                try {
                    if (connection == null || unpaired) {
                        wearConnectionPublisher.clear()
                    } else {
                        when (val stored = tokenStore.read(connection.id)) {
                            is TokenStore.ReadResult.Found ->
                                wearConnectionPublisher.publish(connection, stored.token)
                            TokenStore.ReadResult.Missing,
                            is TokenStore.ReadResult.Unavailable,
                            -> Unit
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // Keep the collector alive; a later session change retries.
                }
            }
        }
    }

    private fun observeNetworkAvailability() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val hasNetwork = runCatching {
            val active = cm.activeNetwork
            val caps = active?.let(cm::getNetworkCapabilities)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(true)
        networkAvailable.value = hasNetwork

        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    networkAvailable.value = true
                }

                override fun onLost(network: Network) {
                    val active = cm.activeNetwork
                    val caps = active?.let(cm::getNetworkCapabilities)
                    networkAvailable.value =
                        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    networkAvailable.value =
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            })
        }
    }
}
