package com.openmausbot.companion.storage

import android.content.SharedPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceConnectorPreferencesTest {

    @Test
    fun `all connector toggles and SMS flags default to false`() {
        val prefs = DeviceConnectorPreferences(InMemorySharedPreferences())
        val config = prefs.config.value

        assertFalse(config.calendarEnabled)
        assertFalse(config.contactsEnabled)
        assertFalse(config.notificationsEnabled)
        assertFalse(config.phoneDialEnabled)
        assertFalse(config.smsReadEnabled)
        assertFalse(config.smsDraftEnabled)
        assertFalse(config.smsSendEnabled)
        assertFalse(prefs.isSmsSendConfirmed())
        assertFalse(prefs.hasAskedSmsRead())
        assertFalse(prefs.hasAskedSmsSend())

        for (kind in ConnectorToolKind.entries) {
            assertFalse(prefs.isEnabled(kind), "${kind.name} must default to false")
        }
    }

    @Test
    fun `SMS toggles, confirmation, and asked flags persist across instances`() {
        val backing = InMemorySharedPreferences()
        val first = DeviceConnectorPreferences(backing)

        assertTrue(first.setEnabled(ConnectorToolKind.SMS_READ, true))
        assertTrue(first.setEnabled(ConnectorToolKind.SMS_DRAFT, true))
        assertTrue(first.setEnabled(ConnectorToolKind.SMS_SEND, true))
        assertTrue(first.markSmsSendConfirmed())
        assertTrue(first.markSmsReadAsked())
        assertTrue(first.markSmsSendAsked())

        val reloaded = DeviceConnectorPreferences(backing)
        assertTrue(reloaded.config.value.smsReadEnabled)
        assertTrue(reloaded.config.value.smsDraftEnabled)
        assertTrue(reloaded.config.value.smsSendEnabled)
        assertTrue(reloaded.isEnabled(ConnectorToolKind.SMS_READ))
        assertTrue(reloaded.isEnabled(ConnectorToolKind.SMS_DRAFT))
        assertTrue(reloaded.isEnabled(ConnectorToolKind.SMS_SEND))
        assertTrue(reloaded.isSmsSendConfirmed())
        assertTrue(reloaded.hasAskedSmsRead())
        assertTrue(reloaded.hasAskedSmsSend())

        assertTrue(reloaded.setEnabled(ConnectorToolKind.SMS_SEND, false))
        assertFalse(DeviceConnectorPreferences(backing).isEnabled(ConnectorToolKind.SMS_SEND))
    }

    @Test
    fun `fromToolName maps all 5 SMS tools and aliases accurately`() {
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("android_sms_threads"))
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("android_sms_list"))
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("android_sms_search"))
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("PHONE_LIST_MESSAGE_THREADS"))
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("PHONE_LIST_MESSAGES"))
        assertEquals(ConnectorToolKind.SMS_READ, ConnectorToolKind.fromToolName("PHONE_SEARCH_MESSAGES"))

        assertEquals(ConnectorToolKind.SMS_DRAFT, ConnectorToolKind.fromToolName("android_sms_draft"))
        assertEquals(ConnectorToolKind.SMS_DRAFT, ConnectorToolKind.fromToolName("PHONE_SEND_MESSAGE"))

        assertEquals(ConnectorToolKind.SMS_SEND, ConnectorToolKind.fromToolName("android_sms_send"))
        assertEquals(ConnectorToolKind.SMS_SEND, ConnectorToolKind.fromToolName("PHONE_SEND_SMS"))

        assertNull(ConnectorToolKind.fromToolName("PHONE_DELETE_SMS"))
        assertNull(ConnectorToolKind.fromToolName(""))
    }
}

private class InMemorySharedPreferences : SharedPreferences {
    private val map = linkedMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = map.toMutableMap()
    override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = linkedSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
            if (key != null) pending[key] = values?.toSet()
        }
        override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
        override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
        override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
        override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
        override fun clear() = apply { clearAll = true }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clearAll) map.clear()
            removals.forEach { map.remove(it) }
            map.putAll(pending)
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}
