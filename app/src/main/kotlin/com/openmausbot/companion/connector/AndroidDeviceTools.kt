package com.openmausbot.companion.connector

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import com.openmausbot.companion.permissions.CompanionPermissions
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Platform implementations of the Android Connector tools.
 * Never logs personal information (events, contacts, notifications, phone numbers, messages).
 */
class AndroidDeviceTools(
    private val context: Context,
    private val permissions: CompanionPermissions,
    private val notificationBuffer: DeviceNotificationBuffer = DeviceNotificationBuffer.shared,
    canResolveContacts: () -> Boolean = { false },
    smsSentLog: SmsSentLog = SmsSentLog(context.applicationContext),
    onDirectSmsSent: (recipientLabel: String, snippet: String) -> Unit = { _, _ -> },
) : DeviceToolExecutor {

    private val smsTools = AndroidSmsTools(
        context = context.applicationContext,
        permissions = permissions,
        canResolveContacts = canResolveContacts,
        smsSentLog = smsSentLog,
        onDirectSmsSent = onDirectSmsSent,
    )

    override suspend fun calendarList(args: JsonObject): JsonObject {
        if (!permissions.calendarGranted()) {
            throw SecurityException("READ_CALENDAR permission is not granted")
        }
        val now = System.currentTimeMillis()
        val startMs = args.optionalLong("startMs") ?: now
        val endMs = args.optionalLong("endMs") ?: (startMs + SEVEN_DAYS_MS)
        val limit = (args.optionalInt("limit") ?: DEFAULT_CALENDAR_LIMIT).coerceIn(1, MAX_CALENDAR_LIMIT)

        val events = withContext(Dispatchers.IO) {
            calendarProviderResult(emptyList()) {
                val projection = arrayOf(
                    CalendarContract.Instances.EVENT_ID,
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.EVENT_LOCATION,
                    CalendarContract.Instances.ALL_DAY,
                    CalendarContract.Instances.STATUS,
                )
                val result = mutableListOf<JsonObject>()
                CalendarContract.Instances.query(context.contentResolver, projection, startMs, endMs)?.use { cursor ->
                    val eventIdIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                    val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                    val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                    val endIdx = cursor.getColumnIndex(CalendarContract.Instances.END)
                    val locationIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                    val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                    val statusIdx = cursor.getColumnIndex(CalendarContract.Instances.STATUS)

                    while (cursor.moveToNext() && result.size < limit) {
                        val status = if (statusIdx >= 0 && !cursor.isNull(statusIdx)) cursor.getInt(statusIdx) else null
                        if (!isCalendarEventVisible(status)) continue
                        result.add(
                            buildJsonObject {
                                if (eventIdIdx >= 0) put("eventId", cursor.getLong(eventIdIdx))
                                if (titleIdx >= 0) cursor.getString(titleIdx)?.let { put("title", it) }
                                if (beginIdx >= 0) put("beginMs", cursor.getLong(beginIdx))
                                if (endIdx >= 0) put("endMs", cursor.getLong(endIdx))
                                if (locationIdx >= 0) cursor.getString(locationIdx)?.takeIf { it.isNotBlank() }?.let {
                                    put("location", it)
                                }
                                if (allDayIdx >= 0) put("allDay", cursor.getInt(allDayIdx) != 0)
                            },
                        )
                    }
                }
                result
            }
        }

        return buildJsonObject {
            put("events", JsonArray(events))
        }
    }

    override suspend fun phoneListEvents(args: JsonObject): JsonObject {
        if (!permissions.calendarGranted()) {
            throw SecurityException("READ_CALENDAR permission is not granted")
        }
        val startMs = parseEpochMillis(args["from"], "from")
        val endMs = parseEpochMillis(args["to"], "to")
        if (endMs < startMs) {
            throw IllegalArgumentException("to must not be before from")
        }
        val calendarFilter = args.optionalString("calendar")?.trim()?.takeIf { it.isNotEmpty() }
        val limit = (args.optionalInt("limit") ?: DEFAULT_CALENDAR_LIMIT).coerceIn(1, MAX_CALENDAR_LIMIT)
        val zone = ZoneId.systemDefault()

        val events = withContext(Dispatchers.IO) {
            calendarProviderResult(emptyList()) {
                val projection = arrayOf(
                    CalendarContract.Instances.EVENT_ID,
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.EVENT_LOCATION,
                    CalendarContract.Instances.ALL_DAY,
                    CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Instances.STATUS,
                )
                val result = mutableListOf<JsonObject>()
                CalendarContract.Instances.query(context.contentResolver, projection, startMs, endMs)?.use { cursor ->
                    val eventIdIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                    val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                    val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                    val endIdx = cursor.getColumnIndex(CalendarContract.Instances.END)
                    val locationIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                    val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                    val calendarIdx = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
                    val statusIdx = cursor.getColumnIndex(CalendarContract.Instances.STATUS)

                    while (cursor.moveToNext() && result.size < limit) {
                        val status = if (statusIdx >= 0 && !cursor.isNull(statusIdx)) cursor.getInt(statusIdx) else null
                        if (!isCalendarEventVisible(status)) continue
                        val calendarName = if (calendarIdx >= 0) cursor.getString(calendarIdx) else null
                        if (calendarFilter != null && !calendarName.equals(calendarFilter, ignoreCase = true)) {
                            continue
                        }
                        val id = if (eventIdIdx >= 0) cursor.getLong(eventIdIdx).toString() else ""
                        val title = if (titleIdx >= 0) cursor.getString(titleIdx).orEmpty() else ""
                        val beginMs = if (beginIdx >= 0) cursor.getLong(beginIdx) else startMs
                        val finishMs = if (endIdx >= 0) cursor.getLong(endIdx) else beginMs
                        val location = if (locationIdx >= 0) cursor.getString(locationIdx)?.takeIf { it.isNotBlank() } else null
                        val allDay = if (allDayIdx >= 0) cursor.getInt(allDayIdx) != 0 else false

                        result.add(
                            buildJsonObject {
                                put("id", id)
                                put("title", title)
                                put("start", formatIso8601(beginMs, zone))
                                put("end", formatIso8601(finishMs, zone))
                                put("allDay", allDay)
                                location?.let { put("location", it) }
                                calendarName?.takeIf { it.isNotBlank() }?.let { put("calendar", it) }
                            },
                        )
                    }
                }
                result
            }
        }

        return buildJsonObject {
            put("events", JsonArray(events))
        }
    }

    override suspend fun contactsSearch(args: JsonObject): JsonObject {
        if (!permissions.contactsGranted()) {
            throw SecurityException("READ_CONTACTS permission is not granted")
        }
        val query = args.optionalString("query")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("query must not be blank")
        val limit = (args.optionalInt("limit") ?: DEFAULT_CONTACTS_LIMIT).coerceIn(1, MAX_CONTACTS_LIMIT)

        val contacts = withContext(Dispatchers.IO) {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
            )
            val selection = likeSelection(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            val pattern = likeContainsPattern(query)
            val selectionArgs = arrayOf(pattern, pattern)
            val sortOrder = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"

            val result = mutableListOf<JsonObject>()
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)

                while (cursor.moveToNext() && result.size < limit) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val number = if (numberIdx >= 0) cursor.getString(numberIdx) else null
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else null
                    result.add(
                        buildJsonObject {
                            name?.let { put("name", it) }
                            number?.let { put("phoneNumber", it) }
                            type?.let { put("type", it) }
                        },
                    )
                }
            }
            result
        }

        return buildJsonObject {
            put("contacts", JsonArray(contacts))
        }
    }

    override suspend fun phoneSearchContacts(args: JsonObject): JsonObject {
        if (!permissions.contactsGranted()) {
            throw SecurityException("READ_CONTACTS permission is not granted")
        }
        val query = args.optionalString("query")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("query must not be blank")
        val limit = (args.optionalInt("limit") ?: DEFAULT_CONTACTS_LIMIT).coerceIn(1, MAX_CONTACTS_LIMIT)

        val contacts = withContext(Dispatchers.IO) {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            val selection = likeSelection(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            val pattern = likeContainsPattern(query)
            val selectionArgs = arrayOf(pattern, pattern)
            val sortOrder = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"

            data class ContactAccumulator(
                val id: String,
                var name: String,
                val phones: LinkedHashSet<String> = linkedSetOf(),
            )

            val grouped = linkedMapOf<String, ContactAccumulator>()
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)

                while (cursor.moveToNext()) {
                    val contactId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else ""
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val number = if (numberIdx >= 0) cursor.getString(numberIdx)?.trim()?.takeIf { it.isNotEmpty() } else null
                    val key = contactId.ifEmpty { name }
                    val existing = grouped[key]
                    if (existing == null) {
                        if (grouped.size >= limit) continue
                        val acc = ContactAccumulator(id = contactId, name = name)
                        number?.let { acc.phones.add(it) }
                        grouped[key] = acc
                    } else {
                        if (existing.name.isEmpty() && name.isNotEmpty()) existing.name = name
                        number?.let { existing.phones.add(it) }
                    }
                }
            }

            grouped.values.map { acc ->
                val phoneList = acc.phones.toList()
                buildJsonObject {
                    put("id", acc.id)
                    put("name", acc.name)
                    put(
                        "phones",
                        buildJsonArray {
                            phoneList.forEach { add(JsonPrimitive(it)) }
                        },
                    )
                    phoneList.firstOrNull()?.let { put("phoneNumber", it) }
                }
            }
        }

        return buildJsonObject {
            put("contacts", JsonArray(contacts))
        }
    }

    override suspend fun notificationsRecent(args: JsonObject): JsonObject {
        if (!permissions.notificationAccessEnabled(context)) {
            throw SecurityException("Notification access is not enabled")
        }
        val limit = (args.optionalInt("limit") ?: DEFAULT_NOTIFICATIONS_LIMIT).coerceIn(1, MAX_NOTIFICATIONS_LIMIT)
        val sinceMs = args.optionalLong("sinceMs")
        val items = notificationBuffer.recent(limit = limit, sinceMs = sinceMs)

        return buildJsonObject {
            put(
                "notifications",
                buildJsonArray {
                    items.forEach { item ->
                        add(
                            buildJsonObject {
                                put("packageName", item.packageName)
                                item.title?.let { put("title", it) }
                                item.text?.let { put("text", it) }
                                put("postedAtMs", item.postedAtMs)
                            },
                        )
                    }
                },
            )
        }
    }

    override suspend fun phoneDial(args: JsonObject): JsonObject {
        val rawNumber = args.optionalString("phoneNumber")?.trim()
            ?.takeIf { it.isNotEmpty() && VALID_DIAL_REGEX.matches(it) }
            ?: throw IllegalArgumentException("Invalid phoneNumber")

        withContext(Dispatchers.Main.immediate) {
            val intent = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", rawNumber, null)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        return buildJsonObject {
            put("opened", true)
        }
    }

    override suspend fun phoneListMessageThreads(args: JsonObject): JsonObject =
        smsTools.phoneListMessageThreads(args)

    override suspend fun phoneListMessages(args: JsonObject): JsonObject =
        smsTools.phoneListMessages(args)

    override suspend fun phoneSearchMessages(args: JsonObject): JsonObject =
        smsTools.phoneSearchMessages(args)

    override suspend fun phoneSendMessage(args: JsonObject): JsonObject =
        smsTools.phoneSendMessage(args)

    override suspend fun phoneSendSms(args: JsonObject): JsonObject =
        smsTools.phoneSendSms(args)

    private fun JsonObject.optionalString(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.optionalInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.optionalLong(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    companion object {
        private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000L
        private const val DEFAULT_CALENDAR_LIMIT = 50
        private const val MAX_CALENDAR_LIMIT = 100
        private const val DEFAULT_CONTACTS_LIMIT = 20
        private const val MAX_CONTACTS_LIMIT = 50
        private const val DEFAULT_NOTIFICATIONS_LIMIT = 20
        private const val MAX_NOTIFICATIONS_LIMIT = 50
        private val VALID_DIAL_REGEX = Regex("^[0-9+*#\\-() ]+$")

        internal fun parseEpochMillis(element: JsonElement?, fieldName: String): Long {
            val primitive = element as? JsonPrimitive
                ?: throw IllegalArgumentException("$fieldName is required")
            if (!primitive.isString) {
                primitive.longOrNull?.let { return it }
            }
            val raw = primitive.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("$fieldName must not be blank")
            return runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
                .recoverCatching { Instant.parse(raw).toEpochMilli() }
                .getOrElse {
                    raw.toLongOrNull()
                        ?: throw IllegalArgumentException("Invalid ISO 8601 timestamp for $fieldName")
                }
        }

        internal fun formatIso8601(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            Instant.ofEpochMilli(epochMs).atZone(zone).toOffsetDateTime().toString()

        internal fun escapeLike(value: String): String = value
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

        internal fun likeContainsPattern(query: String): String = "%${escapeLike(query)}%"

        internal fun likeSelection(firstColumn: String, secondColumn: String): String =
            "$firstColumn LIKE ? ESCAPE '\\' OR $secondColumn LIKE ? ESCAPE '\\'"

        /** Canceled events are hidden; tentative, confirmed, and unknown statuses stay visible. */
        internal fun isCalendarEventVisible(status: Int?): Boolean =
            status != CalendarContract.Events.STATUS_CANCELED

        /**
         * A misbehaving calendar provider must not crash the connector, but a
         * revoked permission or bad argument still needs its dispatcher mapping.
         */
        internal inline fun <T> calendarProviderResult(fallback: T, block: () -> T): T =
            try {
                block()
            } catch (error: SecurityException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw error
            } catch (_: RuntimeException) {
                fallback
            }
    }
}
