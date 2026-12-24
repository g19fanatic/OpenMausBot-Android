package com.openmausbot.companion.connector

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.openmausbot.companion.BuildConfig
import com.openmausbot.companion.core.APIError
import com.openmausbot.companion.core.PhoneJob
import com.openmausbot.companion.core.PhoneJobResult
import com.openmausbot.companion.core.PhoneRegistration
import com.openmausbot.companion.core.Session
import com.openmausbot.companion.storage.DeviceConnectorConfig
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Manages `/api/phones/self` registration and `/api/phones/self/jobs` long-polling.
 *
 * Power-saving guarantee: when no advertised capability is active (e.g. neither
 * calendar, contacts, nor any SMS mode is opted in and permitted), or when
 * [Session] is not [Session.Status.Live], no polling coroutine runs at all.
 */
class PhoneJobCoordinator(
    private val scope: CoroutineScope,
    private val isLiveFlow: StateFlow<Boolean>,
    private val connectionIdFlow: StateFlow<String?>,
    private val configFlow: StateFlow<DeviceConnectorConfig>,
    private val isCalendarGranted: () -> Boolean,
    private val isContactsGranted: () -> Boolean,
    private val isSmsDirectSupported: () -> Boolean = { BuildConfig.SMS_DIRECT_SUPPORTED },
    private val isSmsReadGranted: () -> Boolean = { false },
    private val isSmsSendGranted: () -> Boolean = { false },
    private val installIdProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val appVersionProvider: () -> String?,
    private val timeZoneProvider: () -> String = { TimeZone.getDefault().id },
    private val registerPhoneSelf: suspend (PhoneRegistration) -> Unit,
    private val unregisterPhoneSelf: suspend () -> Unit,
    private val pollPhoneJob: suspend () -> PhoneJob?,
    private val leasePhoneJob: suspend (String) -> Boolean,
    private val dispatchPhoneJob: suspend (PhoneJob) -> PhoneJobResult,
    private val submitPhoneJobResult: suspend (String, PhoneJobResult) -> Unit,
) {
    private data class DesiredState(
        val isLive: Boolean,
        val connectionId: String?,
        val capabilities: Map<String, String>,
    )

    private val permissionTick = MutableStateFlow(0)
    private var observerJob: Job? = null
    private var pollJob: Job? = null
    private var registeredConnectionId: String? = null

    fun start() {
        if (observerJob != null) return
        observerJob = scope.launch {
            combine(
                isLiveFlow,
                connectionIdFlow,
                configFlow,
                permissionTick,
            ) { isLive, connectionId, config, _ ->
                val capabilities = buildCapabilities(
                    config = config,
                    calendarGranted = isCalendarGranted(),
                    contactsGranted = isContactsGranted(),
                    smsDirectSupported = isSmsDirectSupported(),
                    smsReadGranted = isSmsReadGranted(),
                    smsSendGranted = isSmsSendGranted(),
                )
                DesiredState(
                    isLive = isLive,
                    connectionId = connectionId,
                    capabilities = capabilities,
                )
            }
                .distinctUntilChanged()
                .collect { desired ->
                    applyDesiredState(desired)
                }
        }
    }

    fun refreshPermissions() {
        permissionTick.value += 1
    }

    fun observeLifecycle(lifecycle: Lifecycle) {
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    refreshPermissions()
                }
            },
        )
    }

    fun stop() {
        observerJob?.cancel()
        observerJob = null
        pollJob?.cancel()
        pollJob = null
        registeredConnectionId = null
    }

    private suspend fun applyDesiredState(desired: DesiredState) {
        pollJob?.cancel()
        pollJob = null

        if (!desired.isLive || desired.capabilities.isEmpty()) {
            val previouslyRegistered = registeredConnectionId
            registeredConnectionId = null
            if (desired.isLive && desired.capabilities.isEmpty() && previouslyRegistered != null) {
                runCatching { unregisterPhoneSelf() }
            }
            return
        }

        val registration = PhoneRegistration(
            installId = installIdProvider().take(MAX_INSTALL_ID_LENGTH),
            name = deviceNameProvider().trim().ifEmpty { "Android" }.take(MAX_NAME_LENGTH),
            platform = "android",
            appVersion = appVersionProvider()?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_APP_VERSION_LENGTH),
            timeZone = timeZoneProvider().trim().takeIf { it.isNotEmpty() }?.take(MAX_TIMEZONE_LENGTH),
            capabilities = desired.capabilities,
        )

        pollJob = scope.launch {
            var registered = false
            var errorCount = 0
            while (isActive) {
                try {
                    if (!registered) {
                        registerPhoneSelf(registration)
                        registered = true
                        registeredConnectionId = desired.connectionId
                    }
                    val job = pollPhoneJob()
                    errorCount = 0
                    if (job != null) {
                        val active = leasePhoneJob(job.id)
                        if (active) {
                            val result = dispatchPhoneJob(job)
                            submitPhoneJobResult(job.id, result)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is APIError.Status && (e.code == 401 || e.code == 404 || e.code == 410)) {
                        registered = false
                    }
                    val backoffMs = BACKOFF_MS[minOf(errorCount, BACKOFF_MS.lastIndex)]
                    errorCount++
                    delay(backoffMs)
                }
            }
        }
    }

    companion object {
        private const val MAX_INSTALL_ID_LENGTH = 64
        private const val MAX_NAME_LENGTH = 120
        private const val MAX_APP_VERSION_LENGTH = 40
        private const val MAX_TIMEZONE_LENGTH = 64
        private val BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L)

        internal fun buildCapabilities(
            config: DeviceConnectorConfig,
            calendarGranted: Boolean,
            contactsGranted: Boolean,
            smsDirectSupported: Boolean,
            smsReadGranted: Boolean,
            smsSendGranted: Boolean,
        ): Map<String, String> = buildMap {
            if (config.calendarEnabled && calendarGranted) {
                put("calendar", "full")
            }
            if (config.contactsEnabled && contactsGranted) {
                put("contacts", "full")
            }
            val messageTokens = buildList {
                if (smsDirectSupported && config.smsSendEnabled && smsSendGranted) {
                    add("direct_send")
                }
                if (config.smsDraftEnabled) {
                    add("draft")
                }
                if (smsDirectSupported && config.smsReadEnabled && smsReadGranted) {
                    add("read")
                }
            }.sorted()
            if (messageTokens.isNotEmpty()) {
                put("messages", messageTokens.joinToString(","))
            }
        }

        fun forSession(
            scope: CoroutineScope,
            session: Session,
            isLiveFlow: StateFlow<Boolean>,
            connectionIdFlow: StateFlow<String?>,
            configFlow: StateFlow<DeviceConnectorConfig>,
            isCalendarGranted: () -> Boolean,
            isContactsGranted: () -> Boolean,
            isSmsDirectSupported: () -> Boolean = { BuildConfig.SMS_DIRECT_SUPPORTED },
            isSmsReadGranted: () -> Boolean = { false },
            isSmsSendGranted: () -> Boolean = { false },
            installIdProvider: () -> String,
            deviceNameProvider: () -> String,
            appVersionProvider: () -> String?,
            dispatcher: DeviceToolDispatcher,
        ): PhoneJobCoordinator = PhoneJobCoordinator(
            scope = scope,
            isLiveFlow = isLiveFlow,
            connectionIdFlow = connectionIdFlow,
            configFlow = configFlow,
            isCalendarGranted = isCalendarGranted,
            isContactsGranted = isContactsGranted,
            isSmsDirectSupported = isSmsDirectSupported,
            isSmsReadGranted = isSmsReadGranted,
            isSmsSendGranted = isSmsSendGranted,
            installIdProvider = installIdProvider,
            deviceNameProvider = deviceNameProvider,
            appVersionProvider = appVersionProvider,
            registerPhoneSelf = session::registerPhoneSelf,
            unregisterPhoneSelf = session::unregisterPhoneSelf,
            pollPhoneJob = session::pollPhoneJob,
            leasePhoneJob = session::leasePhoneJob,
            dispatchPhoneJob = dispatcher::dispatchPhoneJob,
            submitPhoneJobResult = session::submitPhoneJobResult,
        )
    }
}
