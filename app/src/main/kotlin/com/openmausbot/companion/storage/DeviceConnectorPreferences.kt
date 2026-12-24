package com.openmausbot.companion.storage

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Supported Android Connector tools that can be individually opted into
 * by the user in Settings.
 */
enum class ConnectorToolKind(val toolName: String) {
    CALENDAR("android_calendar_list"),
    CONTACTS("android_contacts_search"),
    NOTIFICATIONS("android_notifications_recent"),
    PHONE_DIAL("android_phone_dial"),
    SMS_READ("android_sms_list"),
    SMS_DRAFT("android_sms_draft"),
    SMS_SEND("android_sms_send"),
    ;

    companion object {
        fun fromToolName(name: String): ConnectorToolKind? = when (name) {
            "android_calendar_list", "PHONE_LIST_EVENTS" -> CALENDAR
            "android_contacts_search", "PHONE_SEARCH_CONTACTS" -> CONTACTS
            "android_notifications_recent" -> NOTIFICATIONS
            "android_phone_dial" -> PHONE_DIAL
            "android_sms_threads",
            "android_sms_list",
            "android_sms_search",
            "PHONE_LIST_MESSAGE_THREADS",
            "PHONE_LIST_MESSAGES",
            "PHONE_SEARCH_MESSAGES",
            -> SMS_READ
            "android_sms_draft", "PHONE_SEND_MESSAGE" -> SMS_DRAFT
            "android_sms_send", "PHONE_SEND_SMS" -> SMS_SEND
            else -> null
        }
    }
}

/** Snapshot of all Android Connector tool opt-in switches (all default false). */
data class DeviceConnectorConfig(
    val calendarEnabled: Boolean = false,
    val contactsEnabled: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val phoneDialEnabled: Boolean = false,
    val smsReadEnabled: Boolean = false,
    val smsDraftEnabled: Boolean = false,
    val smsSendEnabled: Boolean = false,
) {
    fun isEnabled(kind: ConnectorToolKind): Boolean = when (kind) {
        ConnectorToolKind.CALENDAR -> calendarEnabled
        ConnectorToolKind.CONTACTS -> contactsEnabled
        ConnectorToolKind.NOTIFICATIONS -> notificationsEnabled
        ConnectorToolKind.PHONE_DIAL -> phoneDialEnabled
        ConnectorToolKind.SMS_READ -> smsReadEnabled
        ConnectorToolKind.SMS_DRAFT -> smsDraftEnabled
        ConnectorToolKind.SMS_SEND -> smsSendEnabled
    }
}

/**
 * Durable opt-in toggles for Android Connector tools. All tools default to
 * disabled (`false`) and must be explicitly enabled by the user.
 */
class DeviceConnectorPreferences(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE),
    )

    private val _config = MutableStateFlow(readConfig())
    val config: StateFlow<DeviceConnectorConfig> = _config.asStateFlow()

    fun isEnabled(kind: ConnectorToolKind): Boolean = _config.value.isEnabled(kind)

    /** Persists the toggle synchronously via `commit()` and updates [config]. */
    fun setEnabled(kind: ConnectorToolKind, enabled: Boolean): Boolean {
        if (isEnabled(kind) == enabled) return true
        val saved = prefs.edit().putBoolean(keyFor(kind), enabled).commit()
        if (saved) {
            _config.value = readConfig()
        }
        return saved
    }

    /** True once the user has confirmed the first-time direct SMS warning dialog. */
    fun isSmsSendConfirmed(): Boolean = prefs.getBoolean(KEY_SMS_SEND_CONFIRMED, false)

    fun markSmsSendConfirmed(): Boolean =
        prefs.edit().putBoolean(KEY_SMS_SEND_CONFIRMED, true).commit()

    /** Tracks whether READ_SMS runtime prompt was already launched (for Android 13+ Restricted Settings fallback). */
    fun hasAskedSmsRead(): Boolean = prefs.getBoolean(KEY_SMS_READ_ASKED, false)

    fun markSmsReadAsked(): Boolean =
        prefs.edit().putBoolean(KEY_SMS_READ_ASKED, true).commit()

    /** Tracks whether SEND_SMS runtime prompt was already launched (for Android 13+ Restricted Settings fallback). */
    fun hasAskedSmsSend(): Boolean = prefs.getBoolean(KEY_SMS_SEND_ASKED, false)

    fun markSmsSendAsked(): Boolean =
        prefs.edit().putBoolean(KEY_SMS_SEND_ASKED, true).commit()

    /** Returns a durable install ID matching `^[\\w-]{8,64}$`. */
    fun installId(): String {
        val existing = prefs.getString(KEY_INSTALL_ID, null)
        if (!existing.isNullOrBlank() && INSTALL_ID_REGEX.matches(existing)) {
            return existing
        }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_ID, generated).apply()
        return generated
    }

    private fun readConfig(): DeviceConnectorConfig = DeviceConnectorConfig(
        calendarEnabled = prefs.getBoolean(KEY_CALENDAR_ENABLED, false),
        contactsEnabled = prefs.getBoolean(KEY_CONTACTS_ENABLED, false),
        notificationsEnabled = prefs.getBoolean(KEY_NOTIFICATIONS_ENABLED, false),
        phoneDialEnabled = prefs.getBoolean(KEY_PHONE_DIAL_ENABLED, false),
        smsReadEnabled = prefs.getBoolean(KEY_SMS_READ_ENABLED, false),
        smsDraftEnabled = prefs.getBoolean(KEY_SMS_DRAFT_ENABLED, false),
        smsSendEnabled = prefs.getBoolean(KEY_SMS_SEND_ENABLED, false),
    )

    private fun keyFor(kind: ConnectorToolKind): String = when (kind) {
        ConnectorToolKind.CALENDAR -> KEY_CALENDAR_ENABLED
        ConnectorToolKind.CONTACTS -> KEY_CONTACTS_ENABLED
        ConnectorToolKind.NOTIFICATIONS -> KEY_NOTIFICATIONS_ENABLED
        ConnectorToolKind.PHONE_DIAL -> KEY_PHONE_DIAL_ENABLED
        ConnectorToolKind.SMS_READ -> KEY_SMS_READ_ENABLED
        ConnectorToolKind.SMS_DRAFT -> KEY_SMS_DRAFT_ENABLED
        ConnectorToolKind.SMS_SEND -> KEY_SMS_SEND_ENABLED
    }

    companion object {
        const val NAME = "openmaus.device_connector"
        const val KEY_CALENDAR_ENABLED = "calendar_enabled"
        const val KEY_CONTACTS_ENABLED = "contacts_enabled"
        const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
        const val KEY_PHONE_DIAL_ENABLED = "phone_dial_enabled"
        const val KEY_SMS_READ_ENABLED = "sms_read_enabled"
        const val KEY_SMS_DRAFT_ENABLED = "sms_draft_enabled"
        const val KEY_SMS_SEND_ENABLED = "sms_send_enabled"
        const val KEY_SMS_SEND_CONFIRMED = "sms_send_confirmed"
        const val KEY_SMS_READ_ASKED = "sms_read_asked"
        const val KEY_SMS_SEND_ASKED = "sms_send_asked"
        const val KEY_INSTALL_ID = "phone_install_id"
        private val INSTALL_ID_REGEX = Regex("^[\\w-]{8,64}$")
    }
}
