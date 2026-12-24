package com.openmausbot.companion.connector

import com.openmausbot.companion.core.PhoneJob
import com.openmausbot.companion.core.PhoneJobResult
import com.openmausbot.companion.core.PhoneRegistration
import com.openmausbot.companion.storage.DeviceConnectorConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneJobCoordinatorTest {

    @Test
    fun `does not register or poll when toggles are OFF or permissions missing`() = runTest {
        val isLive = MutableStateFlow(true)
        val connId = MutableStateFlow<String?>("conn-1")
        val config = MutableStateFlow(DeviceConnectorConfig(calendarEnabled = true, contactsEnabled = true))
        var registerCalls = 0
        var pollCalls = 0

        val coordinator = PhoneJobCoordinator(
            scope = this,
            isLiveFlow = isLive,
            connectionIdFlow = connId,
            configFlow = config,
            isCalendarGranted = { false },
            isContactsGranted = { false },
            installIdProvider = { "install-12345678" },
            deviceNameProvider = { "Pixel 9" },
            appVersionProvider = { "0.11.18" },
            timeZoneProvider = { "Asia/Tokyo" },
            registerPhoneSelf = { registerCalls++ },
            unregisterPhoneSelf = {},
            pollPhoneJob = {
                pollCalls++
                null
            },
            leasePhoneJob = { true },
            dispatchPhoneJob = { PhoneJobResult.success(buildJsonObject {}) },
            submitPhoneJobResult = { _, _ -> },
        )

        coordinator.start()
        advanceUntilIdle()

        assertEquals(0, registerCalls)
        assertEquals(0, pollCalls)
        coordinator.stop()
    }

    @Test
    fun `registers, polls, leases, dispatches, and unregisters when toggled OFF`() = runTest {
        val isLive = MutableStateFlow(true)
        val connId = MutableStateFlow<String?>("conn-1")
        val config = MutableStateFlow(DeviceConnectorConfig(calendarEnabled = true, contactsEnabled = false))
        val registrations = mutableListOf<PhoneRegistration>()
        val submitted = mutableListOf<Pair<String, PhoneJobResult>>()
        var unregisterCalls = 0
        var pollCount = 0
        val secondPollGate = CompletableDeferred<Unit>()
        val unregisterGate = CompletableDeferred<Unit>()

        val coordinator = PhoneJobCoordinator(
            scope = this,
            isLiveFlow = isLive,
            connectionIdFlow = connId,
            configFlow = config,
            isCalendarGranted = { true },
            isContactsGranted = { false },
            installIdProvider = { "install-12345678" },
            deviceNameProvider = { "Pixel 9" },
            appVersionProvider = { "0.11.18" },
            timeZoneProvider = { "Asia/Tokyo" },
            registerPhoneSelf = { registrations.add(it) },
            unregisterPhoneSelf = {
                unregisterCalls++
                unregisterGate.complete(Unit)
            },
            pollPhoneJob = {
                pollCount++
                when (pollCount) {
                    1 -> PhoneJob(id = "job-1", tool = "PHONE_LIST_EVENTS")
                    2 -> PhoneJob(id = "job-2", tool = "PHONE_LIST_EVENTS")
                    else -> {
                        secondPollGate.await()
                        null
                    }
                }
            },
            leasePhoneJob = { id -> id == "job-1" },
            dispatchPhoneJob = { job ->
                PhoneJobResult.success(buildJsonObject { put("handled", job.id) })
            },
            submitPhoneJobResult = { id, result -> submitted.add(id to result) },
        )

        coordinator.start()
        advanceUntilIdle()

        assertEquals(1, registrations.size)
        assertEquals(mapOf("calendar" to "full"), registrations.single().capabilities)
        assertEquals(1, submitted.size)
        assertEquals("job-1", submitted.single().first)
        assertTrue(submitted.single().second.ok)

        config.value = DeviceConnectorConfig(calendarEnabled = false, contactsEnabled = false)
        unregisterGate.await()
        advanceUntilIdle()

        assertEquals(1, unregisterCalls)
        secondPollGate.complete(Unit)
        coordinator.stop()
    }

    @Test
    fun `buildCapabilities computes sorted messages tokens across all combinations and flavor gating`() {
        val empty = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = true,
            smsReadGranted = true,
            smsSendGranted = true,
        )
        assertTrue("messages" !in empty)

        val readOnly = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsReadEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = true,
            smsReadGranted = true,
            smsSendGranted = false,
        )
        assertEquals(mapOf("messages" to "read"), readOnly)

        val draftOnly = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsDraftEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = false,
            smsReadGranted = false,
            smsSendGranted = false,
        )
        assertEquals(mapOf("messages" to "draft"), draftOnly)

        val directSendOnly = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsSendEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = true,
            smsReadGranted = false,
            smsSendGranted = true,
        )
        assertEquals(mapOf("messages" to "direct_send"), directSendOnly)

        val allThree = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsReadEnabled = true, smsDraftEnabled = true, smsSendEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = true,
            smsReadGranted = true,
            smsSendGranted = true,
        )
        assertEquals(mapOf("messages" to "direct_send,draft,read"), allThree)

        // Play flavor hides direct read and direct_send even when enabled & granted.
        val playAllToggled = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsReadEnabled = true, smsDraftEnabled = true, smsSendEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = false,
            smsReadGranted = true,
            smsSendGranted = true,
        )
        assertEquals(mapOf("messages" to "draft"), playAllToggled)

        // Missing SMS permissions omit read and direct_send even on sideload flavor.
        val sideloadNoPerms = PhoneJobCoordinator.buildCapabilities(
            config = DeviceConnectorConfig(smsReadEnabled = true, smsSendEnabled = true),
            calendarGranted = false,
            contactsGranted = false,
            smsDirectSupported = true,
            smsReadGranted = false,
            smsSendGranted = false,
        )
        assertTrue(sideloadNoPerms.isEmpty())
    }

    @Test
    fun `enabling Draft SMS alone registers messages draft and starts polling`() = runTest {
        val isLive = MutableStateFlow(true)
        val connId = MutableStateFlow<String?>("conn-draft")
        val config = MutableStateFlow(DeviceConnectorConfig(smsDraftEnabled = true))
        val registrations = mutableListOf<PhoneRegistration>()
        val pollGate = CompletableDeferred<Unit>()
        var pollCalls = 0

        val coordinator = PhoneJobCoordinator(
            scope = this,
            isLiveFlow = isLive,
            connectionIdFlow = connId,
            configFlow = config,
            isCalendarGranted = { false },
            isContactsGranted = { false },
            isSmsDirectSupported = { false },
            isSmsReadGranted = { false },
            isSmsSendGranted = { false },
            installIdProvider = { "install-draft-1234" },
            deviceNameProvider = { "Pixel 9" },
            appVersionProvider = { "0.11.34" },
            timeZoneProvider = { "UTC" },
            registerPhoneSelf = { registrations.add(it) },
            unregisterPhoneSelf = {},
            pollPhoneJob = {
                pollCalls++
                pollGate.await()
                null
            },
            leasePhoneJob = { false },
            dispatchPhoneJob = { PhoneJobResult.success(buildJsonObject {}) },
            submitPhoneJobResult = { _, _ -> },
        )

        coordinator.start()
        advanceUntilIdle()

        assertEquals(1, registrations.size)
        assertEquals(mapOf("messages" to "draft"), registrations.single().capabilities)
        assertEquals(1, pollCalls)

        pollGate.complete(Unit)
        coordinator.stop()
    }
}
