package com.openmausbot.companion.connector

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.openmausbot.companion.permissions.CompanionPermissions
import java.io.Reader
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class SmsAttachmentMeta(
    val partId: String,
    val contentType: String,
    val name: String? = null,
    val sizeBytes: Long? = null,
)

internal data class SmsMessageRecord(
    val id: String,
    val threadId: String?,
    val kind: String,
    val direction: String,
    val address: String,
    val addresses: List<String> = listOf(address),
    val body: String,
    val timestampMs: Long,
    val read: Boolean? = null,
    val source: String = SOURCE_PROVIDER,
    val attachments: List<SmsAttachmentMeta> = emptyList(),
) {
    companion object {
        const val SOURCE_PROVIDER = "provider"
        const val SOURCE_COMPANION_SENT = "companion_sent"
    }
}

internal sealed interface ParsedThreadId {
    data class Numeric(val id: String) : ParsedThreadId
    data class LocalAddress(val address: String) : ParsedThreadId
    data class SyntheticAddress(val address: String) : ParsedThreadId
}

internal interface SmsProviderDataSource {
    suspend fun readRecentForThreads(
        sinceMs: Long?,
        maxSmsRows: Int,
        maxMmsRows: Int,
        threadLimit: Int,
    ): List<SmsMessageRecord>

    suspend fun listMessages(
        threadId: String?,
        address: String?,
        sinceMs: Long?,
        limit: Int,
    ): List<SmsMessageRecord>

    suspend fun searchMessages(
        query: String,
        address: String?,
        limit: Int,
    ): List<SmsMessageRecord>
}

internal interface SmsContactDirectory {
    suspend fun lookupDisplayName(phoneNumber: String): String?
    suspend fun findNumbersByName(nameQuery: String): List<Pair<String, String>>
}

internal fun interface DirectSmsSender {
    suspend fun send(destination: String, text: String): Int
}

internal fun interface DraftSmsLauncher {
    suspend fun openComposer(recipient: String, text: String)
}

/**
 * SMS/MMS reading, compose-sheet drafting, and direct `SmsManager` sending.
 *
 * Security & privacy invariants:
 * - Never logs phone numbers, contact names, or message bodies.
 * - Enriches contact names ONLY when [canResolveContacts] returns true
 *   (both contacts toggle ON and `READ_CONTACTS` granted).
 * - Never loads raw binary MMS attachment payloads (metadata only).
 * - Enforces per-body character cap ([MAX_BODY_CHARS]) and response JSON byte
 *   budget ([MAX_RESPONSE_BYTES]) well below the 256 KiB server limit.
 */
class AndroidSmsTools internal constructor(
    private val smsReadGranted: () -> Boolean,
    private val smsSendGranted: () -> Boolean,
    private val canResolveContacts: () -> Boolean,
    private val smsSentLog: SmsSentLog,
    private val dataSource: SmsProviderDataSource,
    private val contactDirectory: SmsContactDirectory,
    private val directSmsSender: DirectSmsSender,
    private val draftSmsLauncher: DraftSmsLauncher,
    private val onDirectSmsSent: (recipientLabel: String, snippet: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) {
    constructor(
        context: Context,
        permissions: CompanionPermissions,
        canResolveContacts: () -> Boolean,
        smsSentLog: SmsSentLog,
        onDirectSmsSent: (recipientLabel: String, snippet: String) -> Unit = { _, _ -> },
    ) : this(
        smsReadGranted = permissions::smsReadGranted,
        smsSendGranted = permissions::smsSendGranted,
        canResolveContacts = canResolveContacts,
        smsSentLog = smsSentLog,
        dataSource = ContentResolverSmsDataSource(context.applicationContext),
        contactDirectory = ContentResolverSmsContactDirectory(context.applicationContext),
        directSmsSender = PlatformDirectSmsSender(context.applicationContext),
        draftSmsLauncher = IntentDraftSmsLauncher(context.applicationContext),
        onDirectSmsSent = onDirectSmsSent,
    )

    suspend fun phoneListMessageThreads(args: JsonObject): JsonObject {
        if (!smsReadGranted()) {
            throw SecurityException("READ_SMS permission is not granted")
        }
        val limit = (args.optionalInt("limit") ?: DEFAULT_THREADS_LIMIT).coerceIn(1, MAX_THREADS_LIMIT)
        val sinceMs = args.optionalEpochMs("sinceMs")
        val maxSmsScan = maxOf(limit * THREAD_SMS_SCAN_MULTIPLIER, MIN_THREAD_SMS_SCAN)
        val maxMmsScan = maxOf(limit * THREAD_MMS_SCAN_MULTIPLIER, MIN_THREAD_MMS_SCAN)

        val providerMessages = dataSource.readRecentForThreads(
            sinceMs = sinceMs,
            maxSmsRows = maxSmsScan,
            maxMmsRows = maxMmsScan,
            threadLimit = limit,
        )
        val sentRecords = smsSentLog.forAddressOrThread(sinceMs = sinceMs)
        val resolveContacts = canResolveContacts()
        val contactCache = HashMap<String, String?>()

        val resolver: suspend (String) -> String? = { addr ->
            if (!resolveContacts) {
                null
            } else {
                val key = normalizePhoneAddress(addr)
                if (contactCache.containsKey(key)) {
                    contactCache[key]
                } else {
                    val found = runCatching { contactDirectory.lookupDisplayName(addr) }.getOrNull()
                    contactCache[key] = found
                    found
                }
            }
        }

        return mergeThreads(
            providerMessages = providerMessages,
            sentRecords = sentRecords,
            limit = limit,
            contactResolver = resolver,
            zone = zoneProvider(),
        )
    }

    suspend fun phoneListMessages(args: JsonObject): JsonObject {
        if (!smsReadGranted()) {
            throw SecurityException("READ_SMS permission is not granted")
        }
        val rawThreadId = args.optionalString("threadId")?.trim()?.takeIf { it.isNotEmpty() }
        val explicitAddress = args.optionalString("address")?.trim()?.takeIf { it.isNotEmpty() }
        val sinceMs = args.optionalEpochMs("sinceMs")
        val limit = (args.optionalInt("limit") ?: DEFAULT_MESSAGES_LIMIT).coerceIn(1, MAX_MESSAGES_LIMIT)

        val parsedThread = rawThreadId?.let(::parseThreadId)
        val providerThreadId: String?
        val effectiveAddress: String?
        when (parsedThread) {
            null -> {
                providerThreadId = null
                effectiveAddress = explicitAddress
            }
            is ParsedThreadId.Numeric -> {
                providerThreadId = parsedThread.id
                effectiveAddress = explicitAddress
            }
            is ParsedThreadId.LocalAddress -> {
                if (explicitAddress != null && !addressesMatch(explicitAddress, parsedThread.address)) {
                    return buildJsonObject { put("messages", JsonArray(emptyList())) }
                }
                providerThreadId = null
                effectiveAddress = explicitAddress ?: parsedThread.address
            }
            is ParsedThreadId.SyntheticAddress -> {
                if (explicitAddress != null && !addressesMatch(explicitAddress, parsedThread.address)) {
                    return buildJsonObject { put("messages", JsonArray(emptyList())) }
                }
                providerThreadId = null
                effectiveAddress = explicitAddress ?: parsedThread.address
            }
        }

        val providerMessages = dataSource.listMessages(
            threadId = providerThreadId,
            address = effectiveAddress,
            sinceMs = sinceMs,
            limit = limit,
        )
        val discoveredAddresses = if (providerThreadId != null && effectiveAddress == null) {
            providerMessages.flatMap { it.addresses }.distinct()
        } else {
            emptyList()
        }
        val sentRecords = smsSentLog.forAddressOrThread(
            threadId = rawThreadId,
            address = effectiveAddress,
            addresses = discoveredAddresses,
            sinceMs = sinceMs,
        )

        val resolveContacts = canResolveContacts()
        val contactCache = HashMap<String, String?>()
        val resolver: suspend (String) -> String? = { addr ->
            if (!resolveContacts) {
                null
            } else {
                val key = normalizePhoneAddress(addr)
                if (contactCache.containsKey(key)) {
                    contactCache[key]
                } else {
                    val found = runCatching { contactDirectory.lookupDisplayName(addr) }.getOrNull()
                    contactCache[key] = found
                    found
                }
            }
        }

        return mergeMessages(
            providerMessages = providerMessages,
            sentRecords = sentRecords,
            limit = limit,
            contactResolver = resolver,
            zone = zoneProvider(),
        )
    }

    suspend fun phoneSearchMessages(args: JsonObject): JsonObject {
        if (!smsReadGranted()) {
            throw SecurityException("READ_SMS permission is not granted")
        }
        val query = args.optionalString("query")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("query must not be blank")
        val address = args.optionalString("address")?.trim()?.takeIf { it.isNotEmpty() }
        val limit = (args.optionalInt("limit") ?: DEFAULT_SEARCH_LIMIT).coerceIn(1, MAX_SEARCH_LIMIT)

        val providerMessages = dataSource.searchMessages(
            query = query,
            address = address,
            limit = limit,
        )
        val sentRecords = smsSentLog.search(query = query, address = address)

        val resolveContacts = canResolveContacts()
        val contactCache = HashMap<String, String?>()
        val resolver: suspend (String) -> String? = { addr ->
            if (!resolveContacts) {
                null
            } else {
                val key = normalizePhoneAddress(addr)
                if (contactCache.containsKey(key)) {
                    contactCache[key]
                } else {
                    val found = runCatching { contactDirectory.lookupDisplayName(addr) }.getOrNull()
                    contactCache[key] = found
                    found
                }
            }
        }

        return mergeMessages(
            providerMessages = providerMessages,
            sentRecords = sentRecords,
            limit = limit,
            contactResolver = resolver,
            zone = zoneProvider(),
        )
    }

    suspend fun phoneSendMessage(args: JsonObject): JsonObject {
        val rawTo = (args.optionalString("to") ?: args.optionalString("phoneNumber"))?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("to must not be blank")
        val text = (args.optionalString("text") ?: args.optionalString("body"))?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("text must not be blank")
        if (text.length > MAX_BODY_CHARS) {
            throw IllegalArgumentException("text exceeds maximum length of $MAX_BODY_CHARS characters")
        }

        val recipient = normalizePhoneAddress(resolveRecipient(rawTo))
        draftSmsLauncher.openComposer(recipient, text)

        return buildJsonObject {
            put("opened", true)
            put("mode", "draft")
        }
    }

    suspend fun phoneSendSms(args: JsonObject): JsonObject {
        if (!smsSendGranted()) {
            throw SecurityException("SEND_SMS permission is not granted")
        }
        val rawTo = (args.optionalString("to") ?: args.optionalString("phoneNumber"))?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("to must not be blank")
        val text = (args.optionalString("text") ?: args.optionalString("body"))
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("text must not be blank")
        if (text.length > MAX_BODY_CHARS) {
            throw IllegalArgumentException("text exceeds maximum length of $MAX_BODY_CHARS characters")
        }

        val resolvedNumber = normalizePhoneAddress(resolveRecipient(rawTo))
        val parts = directSmsSender.send(resolvedNumber, text)
        val sentAtMs = clock()
        val record = smsSentLog.record(
            address = resolvedNumber,
            body = text,
            parts = parts,
            timestampMs = sentAtMs,
        )

        val recipientLabel = if (canResolveContacts()) {
            runCatching { contactDirectory.lookupDisplayName(resolvedNumber) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: resolvedNumber
        } else {
            resolvedNumber
        }
        val snippet = text.replace('\n', ' ').trim().take(NOTIFICATION_SNIPPET_CHARS)
        runCatching { onDirectSmsSent(recipientLabel, snippet) }

        return buildJsonObject {
            put("sent", true)
            put("mode", "direct")
            put("parts", parts)
            put("localRecordId", record.id)
            put("to", resolvedNumber)
            put("sentAt", AndroidDeviceTools.formatIso8601(sentAtMs, zoneProvider()))
        }
    }

    private suspend fun resolveRecipient(rawTo: String): String {
        val trimmed = rawTo.trim()
        if (isValidPhoneNumber(trimmed)) {
            return trimmed
        }
        if (!canResolveContacts()) {
            throw IllegalArgumentException("Invalid phone number")
        }
        val candidates = contactDirectory.findNumbersByName(trimmed)
        return selectUniqueContactNumber(candidates, trimmed)
    }

    private fun JsonObject.optionalString(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.optionalInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.optionalEpochMs(key: String): Long? {
        val element = this[key] ?: return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) {
            return primitive.longOrNull
        }
        val raw = primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return raw.toLongOrNull() ?: AndroidDeviceTools.parseEpochMillis(primitive, key)
    }

    companion object {
        const val DEFAULT_THREADS_LIMIT = 20
        const val MAX_THREADS_LIMIT = 50
        const val DEFAULT_MESSAGES_LIMIT = 30
        const val MAX_MESSAGES_LIMIT = 100
        const val DEFAULT_SEARCH_LIMIT = 20
        const val MAX_SEARCH_LIMIT = 50
        const val MAX_BODY_CHARS = 4_000
        const val MAX_RESPONSE_BYTES = 180 * 1024
        const val DEDUP_WINDOW_MS = 10_000L
        internal const val MAX_PROVIDER_SCAN_ROWS = 500
        private const val THREAD_SNIPPET_CHARS = 240
        private const val NOTIFICATION_SNIPPET_CHARS = 80
        private const val THREAD_SMS_SCAN_MULTIPLIER = 40
        private const val MIN_THREAD_SMS_SCAN = 1_000
        private const val THREAD_MMS_SCAN_MULTIPLIER = 15
        private const val MIN_THREAD_MMS_SCAN = 300
        private const val MMS_SECONDS_THRESHOLD = 100_000_000_000L
        private val VALID_PHONE_REGEX = Regex("^[0-9+*#\\-(). ]+$")
        internal const val AMBIGUOUS_RECIPIENT_ERROR =
            "Ambiguous recipient; call PHONE_SEARCH_CONTACTS and pass an explicit phone number"

        internal fun parseThreadId(raw: String): ParsedThreadId {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Invalid threadId")
            if (trimmed.startsWith("local:")) {
                val addr = trimmed.removePrefix("local:").trim()
                if (addr.isEmpty()) throw IllegalArgumentException("Invalid threadId")
                return ParsedThreadId.LocalAddress(addr)
            }
            if (trimmed.startsWith("addr:")) {
                val addr = trimmed.removePrefix("addr:").trim()
                if (addr.isEmpty()) throw IllegalArgumentException("Invalid threadId")
                return ParsedThreadId.SyntheticAddress(addr)
            }
            if (trimmed.all(Char::isDigit)) {
                return ParsedThreadId.Numeric(trimmed)
            }
            throw IllegalArgumentException("Invalid threadId")
        }

        internal fun selectUniqueContactNumber(
            candidates: List<Pair<String, String>>,
            query: String,
        ): String {
            val valid = candidates.mapNotNull { (name, number) ->
                val cleanNum = number.trim()
                if (isValidPhoneNumber(cleanNum)) name.trim() to cleanNum else null
            }
            if (valid.isEmpty()) {
                throw IllegalArgumentException("Recipient could not be resolved to a valid phone number")
            }

            val exact = valid.filter { (name, _) -> name.equals(query, ignoreCase = true) }
            val pool = exact.ifEmpty { valid }
            val distinctNumbers = mutableListOf<String>()
            for ((_, number) in pool) {
                addNormalizedUniqueAddress(distinctNumbers, number)
            }

            if (distinctNumbers.size > 1) {
                throw IllegalArgumentException(AMBIGUOUS_RECIPIENT_ERROR)
            }
            return distinctNumbers.single()
        }

        internal fun readCappedChars(reader: Reader, maxChars: Int): String {
            if (maxChars <= 0) return ""
            val buffer = CharArray(maxChars)
            var offset = 0
            while (offset < buffer.size) {
                val read = reader.read(buffer, offset, buffer.size - offset)
                if (read == -1) break
                offset += read
            }
            return if (offset > 0) String(buffer, 0, offset) else ""
        }

        /** Converts Android MMS `date` (epoch seconds) to epoch milliseconds. */
        internal fun mmsTimestampToMillis(rawDate: Long): Long = when {
            rawDate <= 0L -> 0L
            rawDate < MMS_SECONDS_THRESHOLD -> rawDate * 1_000L
            else -> rawDate
        }

        internal fun isValidPhoneNumber(raw: String): Boolean {
            val trimmed = raw.trim()
            return trimmed.isNotEmpty() &&
                VALID_PHONE_REGEX.matches(trimmed) &&
                trimmed.any { it.isDigit() }
        }

        internal fun isPlainTextContentType(contentType: String?): Boolean {
            val ct = contentType?.trim()?.lowercase(Locale.ROOT) ?: return false
            return ct == "text/plain" || ct.startsWith("text/plain;")
        }

        internal fun isSmilContentType(contentType: String?): Boolean {
            val ct = contentType?.trim()?.lowercase(Locale.ROOT) ?: return false
            return ct == "application/smil" || ct.startsWith("application/smil;")
        }

        internal fun addNormalizedUniqueAddress(list: MutableList<String>, raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            val existingIdx = list.indexOfFirst { addressesMatch(it, trimmed) }
            if (existingIdx < 0) {
                list.add(trimmed)
            } else if (!list[existingIdx].trim().startsWith("+") && trimmed.startsWith("+")) {
                list[existingIdx] = trimmed
            }
        }

        internal fun truncateBody(body: String, maxChars: Int = MAX_BODY_CHARS): Pair<String, Boolean> {
            if (body.length <= maxChars) return body to false
            return body.take(maxChars) to true
        }

        internal fun isDuplicateOfProvider(
            sent: SmsSentRecord,
            providerMessages: List<SmsMessageRecord>,
        ): Boolean {
            val sentBody = sent.body.trim()
            return providerMessages.any { msg ->
                msg.direction == "outgoing" &&
                    abs(msg.timestampMs - sent.timestampMs) <= DEDUP_WINDOW_MS &&
                    addressesMatch(msg.address, sent.address) &&
                    msg.body.trim() == sentBody
            }
        }

        internal fun buildAttachmentMeta(
            partId: String,
            contentType: String?,
            name: String?,
            filename: String?,
            contentLocation: String?,
            sizeBytes: Long?,
        ): SmsAttachmentMeta? {
            val ct = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (isPlainTextContentType(ct) || isSmilContentType(ct)) {
                return null
            }
            val displayName = listOf(name, filename, contentLocation)
                .firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
            val validSize = sizeBytes?.takeIf { it >= 0L }
            return SmsAttachmentMeta(
                partId = partId,
                contentType = ct,
                name = displayName,
                sizeBytes = validSize,
            )
        }

        internal suspend fun mergeMessages(
            providerMessages: List<SmsMessageRecord>,
            sentRecords: List<SmsSentRecord>,
            limit: Int,
            contactResolver: suspend (String) -> String?,
            zone: ZoneId,
            maxResponseBytes: Int = MAX_RESPONSE_BYTES,
        ): JsonObject {
            val combined = ArrayList<SmsMessageRecord>(providerMessages.size + sentRecords.size)
            combined.addAll(providerMessages)
            for (sent in sentRecords) {
                if (!isDuplicateOfProvider(sent, providerMessages)) {
                    combined.add(
                        SmsMessageRecord(
                            id = "local:${sent.id}",
                            threadId = sent.threadId,
                            kind = "sms",
                            direction = "outgoing",
                            address = sent.address,
                            body = sent.body,
                            timestampMs = sent.timestampMs,
                            read = true,
                            source = SmsMessageRecord.SOURCE_COMPANION_SENT,
                        ),
                    )
                }
            }

            combined.sortByDescending { it.timestampMs }
            val selected = combined.take(limit)

            val outputMessages = ArrayList<JsonObject>(selected.size)
            var totalBytes = 64 // envelope overhead
            var truncated = false

            for (msg in selected) {
                val (cappedBody, bodyWasTruncated) = truncateBody(msg.body)
                if (bodyWasTruncated) truncated = true
                val contactName = if (msg.address.isNotBlank()) contactResolver(msg.address) else null

                val item = buildJsonObject {
                    put("id", msg.id)
                    msg.threadId?.takeIf { it.isNotBlank() }?.let { put("threadId", it) }
                    put("kind", msg.kind)
                    put("direction", msg.direction)
                    put("address", msg.address)
                    contactName?.takeIf { it.isNotBlank() }?.let { put("contactName", it) }
                    put("body", cappedBody)
                    put("sentAt", AndroidDeviceTools.formatIso8601(msg.timestampMs, zone))
                    put("timestampMs", msg.timestampMs)
                    msg.read?.let { put("read", it) }
                    put("source", msg.source)
                    if (msg.attachments.isNotEmpty()) {
                        put(
                            "attachments",
                            buildJsonArray {
                                msg.attachments.forEach { att ->
                                    add(
                                        buildJsonObject {
                                            put("partId", att.partId)
                                            put("contentType", att.contentType)
                                            att.name?.let { put("name", it) }
                                            att.sizeBytes?.let { put("sizeBytes", it) }
                                        },
                                    )
                                }
                            },
                        )
                    }
                }

                val itemBytes = item.toString().toByteArray(Charsets.UTF_8).size + 2
                if (outputMessages.isNotEmpty() && totalBytes + itemBytes > maxResponseBytes) {
                    truncated = true
                    break
                }
                if (outputMessages.isEmpty() && totalBytes + itemBytes > maxResponseBytes) {
                    val overflow = (totalBytes + itemBytes) - maxResponseBytes
                    val reducedLen = maxOf(0, cappedBody.length - overflow - 64)
                    val shrunkItem = buildJsonObject {
                        for ((k, v) in item) {
                            if (k == "body") {
                                put("body", cappedBody.take(reducedLen))
                            } else {
                                put(k, v)
                            }
                        }
                    }
                    outputMessages.add(shrunkItem)
                    truncated = true
                    break
                }
                outputMessages.add(item)
                totalBytes += itemBytes
            }

            return buildJsonObject {
                put("messages", JsonArray(outputMessages))
                if (truncated) {
                    put("truncated", true)
                }
            }
        }

        internal suspend fun mergeThreads(
            providerMessages: List<SmsMessageRecord>,
            sentRecords: List<SmsSentRecord>,
            limit: Int,
            contactResolver: suspend (String) -> String?,
            zone: ZoneId,
            maxResponseBytes: Int = MAX_RESPONSE_BYTES,
        ): JsonObject {
            data class ThreadAcc(
                val threadId: String,
                val addresses: MutableList<String> = mutableListOf(),
                var snippet: String? = null,
                var lastMessageMs: Long = Long.MIN_VALUE,
                var messageCount: Int = 0,
                var unreadCount: Int = 0,
                var isMms: Boolean = false,
            )

            val byThreadId = linkedMapOf<String, ThreadAcc>()

            for (msg in providerMessages) {
                val tid = msg.threadId?.takeIf { it.isNotBlank() }
                    ?: "addr:${normalizePhoneAddress(msg.address)}"
                val acc = byThreadId.getOrPut(tid) { ThreadAcc(threadId = tid) }
                msg.addresses.forEach { addr ->
                    addNormalizedUniqueAddress(acc.addresses, addr)
                }
                acc.messageCount += 1
                if (msg.read == false && msg.direction == "incoming") {
                    acc.unreadCount += 1
                }
                if (msg.kind == "mms") {
                    acc.isMms = true
                }
                if (msg.timestampMs >= acc.lastMessageMs) {
                    acc.lastMessageMs = msg.timestampMs
                    acc.snippet = buildSnippet(msg.body, msg.attachments)
                }
            }

            for (sent in sentRecords) {
                if (isDuplicateOfProvider(sent, providerMessages)) continue
                val matched = sent.threadId?.let { byThreadId[it] }
                    ?: byThreadId.values.firstOrNull { acc ->
                        acc.addresses.size == 1 &&
                            acc.addresses.any { addressesMatch(it, sent.address) }
                    }
                if (matched != null) {
                    matched.messageCount += 1
                    addNormalizedUniqueAddress(matched.addresses, sent.address)
                    if (sent.timestampMs >= matched.lastMessageMs) {
                        matched.lastMessageMs = sent.timestampMs
                        matched.snippet = sent.body.replace('\n', ' ').trim().take(THREAD_SNIPPET_CHARS)
                            .takeIf { it.isNotEmpty() }
                    }
                } else {
                    val syntheticId = sent.threadId ?: "local:${sent.normalizedAddress}"
                    val acc = byThreadId.getOrPut(syntheticId) { ThreadAcc(threadId = syntheticId) }
                    addNormalizedUniqueAddress(acc.addresses, sent.address)
                    acc.messageCount += 1
                    if (sent.timestampMs >= acc.lastMessageMs) {
                        acc.lastMessageMs = sent.timestampMs
                        acc.snippet = sent.body.replace('\n', ' ').trim().take(THREAD_SNIPPET_CHARS)
                            .takeIf { it.isNotEmpty() }
                    }
                }
            }

            val sorted = byThreadId.values
                .sortedByDescending { it.lastMessageMs }
                .take(limit)

            val outputThreads = ArrayList<JsonObject>(sorted.size)
            var totalBytes = 64
            var truncated = false

            for (acc in sorted) {
                val addrList = acc.addresses.toList()
                val resolvedNames = addrList.mapNotNull { addr ->
                    contactResolver(addr)?.takeIf { it.isNotBlank() }
                }.distinct()

                val item = buildJsonObject {
                    put("threadId", acc.threadId)
                    put(
                        "addresses",
                        buildJsonArray {
                            addrList.forEach { add(JsonPrimitive(it)) }
                        },
                    )
                    if (resolvedNames.isNotEmpty()) {
                        put(
                            "contactNames",
                            buildJsonArray {
                                resolvedNames.forEach { add(JsonPrimitive(it)) }
                            },
                        )
                    }
                    acc.snippet?.let { put("snippet", it) }
                    put("lastMessageAt", AndroidDeviceTools.formatIso8601(acc.lastMessageMs, zone))
                    put("lastMessageMs", acc.lastMessageMs)
                    put("messageCount", acc.messageCount)
                    put("unreadCount", acc.unreadCount)
                    put("isMms", acc.isMms)
                }

                val itemBytes = item.toString().toByteArray(Charsets.UTF_8).size + 2
                if (outputThreads.isNotEmpty() && totalBytes + itemBytes > maxResponseBytes) {
                    truncated = true
                    break
                }
                outputThreads.add(item)
                totalBytes += itemBytes
            }

            return buildJsonObject {
                put("threads", JsonArray(outputThreads))
                if (truncated) {
                    put("truncated", true)
                }
            }
        }

        private fun buildSnippet(body: String, attachments: List<SmsAttachmentMeta>): String? {
            val cleaned = body.replace('\n', ' ').trim()
            if (cleaned.isNotEmpty()) {
                return cleaned.take(THREAD_SNIPPET_CHARS)
            }
            if (attachments.isNotEmpty()) {
                return attachments.first().contentType
            }
            return null
        }
    }
}

private class ContentResolverSmsDataSource(
    private val context: Context,
) : SmsProviderDataSource {

    override suspend fun readRecentForThreads(
        sinceMs: Long?,
        maxSmsRows: Int,
        maxMmsRows: Int,
        threadLimit: Int,
    ): List<SmsMessageRecord> = withContext(Dispatchers.IO) {
        val sms = querySms(
            threadId = null,
            address = null,
            sinceMs = sinceMs,
            query = null,
            limit = maxSmsRows,
        )
        val mms = queryMmsForThreads(
            sinceMs = sinceMs,
            maxMmsRows = maxMmsRows,
            detailThreadBudget = maxOf(threadLimit * 2, 40),
        )
        sms + mms
    }

    override suspend fun listMessages(
        threadId: String?,
        address: String?,
        sinceMs: Long?,
        limit: Int,
    ): List<SmsMessageRecord> = withContext(Dispatchers.IO) {
        val sms = querySms(
            threadId = threadId,
            address = address,
            sinceMs = sinceMs,
            query = null,
            limit = limit,
        )
        val mms = queryMms(
            threadId = threadId,
            address = address,
            sinceMs = sinceMs,
            limit = limit,
        )
        (sms + mms).sortedByDescending { it.timestampMs }.take(limit)
    }

    override suspend fun searchMessages(
        query: String,
        address: String?,
        limit: Int,
    ): List<SmsMessageRecord> = withContext(Dispatchers.IO) {
        val sms = querySms(
            threadId = null,
            address = address,
            sinceMs = null,
            query = query,
            limit = limit,
        )
        val mms = searchMmsByText(query = query, address = address, limit = limit)
        (sms + mms).sortedByDescending { it.timestampMs }.take(limit)
    }

    private fun querySms(
        threadId: String?,
        address: String?,
        sinceMs: Long?,
        query: String?,
        limit: Int,
    ): List<SmsMessageRecord> = AndroidDeviceTools.calendarProviderResult(emptyList()) {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()

        clauses.add("${Telephony.Sms.TYPE} != ?")
        args.add(Telephony.Sms.MESSAGE_TYPE_DRAFT.toString())

        if (threadId != null) {
            clauses.add("${Telephony.Sms.THREAD_ID} = ?")
            args.add(threadId)
        }
        if (sinceMs != null) {
            clauses.add("${Telephony.Sms.DATE} >= ?")
            args.add(sinceMs.toString())
        }
        if (query != null) {
            clauses.add("${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'")
            args.add(AndroidDeviceTools.likeContainsPattern(query))
        }

        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
        )
        val selection = clauses.joinToString(" AND ")
        val result = mutableListOf<SmsMessageRecord>()

        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            selection,
            args.toTypedArray(),
            "${Telephony.Sms.DATE} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
            val threadIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)
            val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
            val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
            val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
            var scanned = 0

            while (cursor.moveToNext() && result.size < limit) {
                scanned++
                if (address != null && scanned > AndroidSmsTools.MAX_PROVIDER_SCAN_ROWS) {
                    break
                }
                val rowAddr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty().trim() else ""
                if (address != null && !addressesMatch(rowAddr, address)) {
                    continue
                }
                val id = if (idIdx >= 0) cursor.getLong(idIdx).toString() else ""
                val tid = if (threadIdx >= 0 && !cursor.isNull(threadIdx)) {
                    cursor.getLong(threadIdx).toString()
                } else {
                    null
                }
                val body = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                val dateMs = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
                val direction = if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing"
                val read = if (readIdx >= 0 && !cursor.isNull(readIdx)) cursor.getInt(readIdx) != 0 else null

                result.add(
                    SmsMessageRecord(
                        id = "sms:$id",
                        threadId = tid,
                        kind = "sms",
                        direction = direction,
                        address = rowAddr,
                        addresses = if (rowAddr.isNotEmpty()) listOf(rowAddr) else emptyList(),
                        body = body,
                        timestampMs = dateMs,
                        read = read,
                    ),
                )
            }
        }
        result
    }

    /**
     * Thread-list optimized MMS reader: avoids N+1 Binder IPC (`readMmsParts` /
     * `openAssetFileDescriptor`) across every historical MMS row by scanning
     * lightweight MMS headers first and only loading addresses + plain-text
     * snippets (zero attachment size probes) for the latest MMS of each winning
     * thread.
     */
    private fun queryMmsForThreads(
        sinceMs: Long?,
        maxMmsRows: Int,
        detailThreadBudget: Int,
    ): List<SmsMessageRecord> = AndroidDeviceTools.calendarProviderResult(emptyList()) {
        data class MmsHeader(
            val mmsId: String,
            val threadId: String?,
            val dateMs: Long,
            val direction: String,
            val read: Boolean?,
            val subject: String?,
        )

        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        clauses.add("${Telephony.Mms.MESSAGE_BOX} != ?")
        args.add(Telephony.Mms.MESSAGE_BOX_DRAFTS.toString())
        if (sinceMs != null) {
            clauses.add("${Telephony.Mms.DATE} >= ?")
            args.add(maxOf(0L, sinceMs / 1_000L).toString())
        }

        val projection = arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.READ,
            Telephony.Mms.SUBJECT,
        )
        val headers = mutableListOf<MmsHeader>()
        context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            projection,
            clauses.joinToString(" AND "),
            args.toTypedArray(),
            "${Telephony.Mms.DATE} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
            val threadIdx = cursor.getColumnIndex(Telephony.Mms.THREAD_ID)
            val dateIdx = cursor.getColumnIndex(Telephony.Mms.DATE)
            val boxIdx = cursor.getColumnIndex(Telephony.Mms.MESSAGE_BOX)
            val readIdx = cursor.getColumnIndex(Telephony.Mms.READ)
            val subIdx = cursor.getColumnIndex(Telephony.Mms.SUBJECT)

            while (cursor.moveToNext() && headers.size < maxMmsRows) {
                val mmsId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
                val dateMs = AndroidSmsTools.mmsTimestampToMillis(if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                if (sinceMs != null && dateMs < sinceMs) continue
                val tid = if (threadIdx >= 0 && !cursor.isNull(threadIdx)) {
                    cursor.getLong(threadIdx).toString()
                } else {
                    null
                }
                val msgBox = if (boxIdx >= 0) cursor.getInt(boxIdx) else Telephony.Mms.MESSAGE_BOX_INBOX
                val direction = if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX) "incoming" else "outgoing"
                val read = if (readIdx >= 0 && !cursor.isNull(readIdx)) cursor.getInt(readIdx) != 0 else null
                val subject = if (subIdx >= 0) cursor.getString(subIdx)?.trim()?.takeIf { it.isNotEmpty() } else null
                headers.add(MmsHeader(mmsId, tid, dateMs, direction, read, subject))
            }
        }

        // Only fetch addresses + text-only snippet for the latest MMS of each distinct thread
        // (bounded to detailThreadBudget) so we never perform N+1 IPC over hundreds of old MMS rows.
        val latestPerThread = linkedMapOf<String, String>()
        for (h in headers) {
            val key = h.threadId ?: "mms:${h.mmsId}"
            if (key !in latestPerThread && latestPerThread.size < detailThreadBudget) {
                latestPerThread[key] = h.mmsId
            }
        }
        val winningMmsIds = latestPerThread.values.toSet()

        headers.map { h ->
            if (h.mmsId in winningMmsIds) {
                val addrInfo = readMmsAddresses(h.mmsId, h.direction)
                val textBody = readMmsTextOnly(h.mmsId).ifBlank { h.subject.orEmpty() }
                SmsMessageRecord(
                    id = "mms:${h.mmsId}",
                    threadId = h.threadId,
                    kind = "mms",
                    direction = h.direction,
                    address = addrInfo.primaryAddress,
                    addresses = addrInfo.allAddresses,
                    body = textBody,
                    timestampMs = h.dateMs,
                    read = h.read,
                )
            } else {
                SmsMessageRecord(
                    id = "mms:${h.mmsId}",
                    threadId = h.threadId,
                    kind = "mms",
                    direction = h.direction,
                    address = "",
                    addresses = emptyList(),
                    body = h.subject.orEmpty(),
                    timestampMs = h.dateMs,
                    read = h.read,
                )
            }
        }
    }

    private fun queryMms(
        threadId: String?,
        address: String?,
        sinceMs: Long?,
        limit: Int,
    ): List<SmsMessageRecord> = AndroidDeviceTools.calendarProviderResult(emptyList()) {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()

        clauses.add("${Telephony.Mms.MESSAGE_BOX} != ?")
        args.add(Telephony.Mms.MESSAGE_BOX_DRAFTS.toString())

        if (threadId != null) {
            clauses.add("${Telephony.Mms.THREAD_ID} = ?")
            args.add(threadId)
        }
        if (sinceMs != null) {
            val sinceSec = maxOf(0L, sinceMs / 1_000L)
            clauses.add("${Telephony.Mms.DATE} >= ?")
            args.add(sinceSec.toString())
        }

        val projection = arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.READ,
            Telephony.Mms.SUBJECT,
        )
        val selection = clauses.joinToString(" AND ")
        val result = mutableListOf<SmsMessageRecord>()

        context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            projection,
            selection,
            args.toTypedArray(),
            "${Telephony.Mms.DATE} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
            val threadIdx = cursor.getColumnIndex(Telephony.Mms.THREAD_ID)
            val dateIdx = cursor.getColumnIndex(Telephony.Mms.DATE)
            val boxIdx = cursor.getColumnIndex(Telephony.Mms.MESSAGE_BOX)
            val readIdx = cursor.getColumnIndex(Telephony.Mms.READ)
            val subIdx = cursor.getColumnIndex(Telephony.Mms.SUBJECT)
            var scanned = 0

            while (cursor.moveToNext() && result.size < limit) {
                scanned++
                if (address != null && scanned > AndroidSmsTools.MAX_PROVIDER_SCAN_ROWS) {
                    break
                }
                val mmsId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
                val rawDate = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                val dateMs = AndroidSmsTools.mmsTimestampToMillis(rawDate)
                if (sinceMs != null && dateMs < sinceMs) continue

                val msgBox = if (boxIdx >= 0) cursor.getInt(boxIdx) else Telephony.Mms.MESSAGE_BOX_INBOX
                val direction = if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX) "incoming" else "outgoing"
                val addrInfo = readMmsAddresses(mmsId, direction)
                if (address != null && addrInfo.allAddresses.none { addressesMatch(it, address) }) {
                    continue
                }

                val tid = if (threadIdx >= 0 && !cursor.isNull(threadIdx)) {
                    cursor.getLong(threadIdx).toString()
                } else {
                    null
                }
                val read = if (readIdx >= 0 && !cursor.isNull(readIdx)) cursor.getInt(readIdx) != 0 else null
                val subject = if (subIdx >= 0) cursor.getString(subIdx)?.trim()?.takeIf { it.isNotEmpty() } else null
                val parts = readMmsParts(mmsId)
                val body = parts.textBody.ifBlank { subject.orEmpty() }

                result.add(
                    SmsMessageRecord(
                        id = "mms:$mmsId",
                        threadId = tid,
                        kind = "mms",
                        direction = direction,
                        address = addrInfo.primaryAddress,
                        addresses = addrInfo.allAddresses,
                        body = body,
                        timestampMs = dateMs,
                        read = read,
                        attachments = parts.attachments,
                    ),
                )
            }
        }
        result
    }

    private fun searchMmsByText(
        query: String,
        address: String?,
        limit: Int,
    ): List<SmsMessageRecord> = AndroidDeviceTools.calendarProviderResult(emptyList()) {
        val likePattern = AndroidDeviceTools.likeContainsPattern(query)
        val scanBudget = if (address != null) {
            AndroidSmsTools.MAX_PROVIDER_SCAN_ROWS
        } else {
            maxOf(limit * 3, 100)
        }
        val matchingMids = LinkedHashSet<String>()

        // 1. Match text/plain MMS parts (case-insensitive MIME match handles charset params).
        val partUri = Uri.parse("content://mms/part")
        context.contentResolver.query(
            partUri,
            arrayOf("mid"),
            "LOWER(ct) LIKE 'text/plain%' AND text LIKE ? ESCAPE '\\'",
            arrayOf(likePattern),
            "_id DESC",
        )?.use { cursor ->
            val midIdx = cursor.getColumnIndex("mid")
            while (cursor.moveToNext() && matchingMids.size < scanBudget) {
                if (midIdx >= 0 && !cursor.isNull(midIdx)) {
                    matchingMids.add(cursor.getLong(midIdx).toString())
                }
            }
        }

        // 2. Also match MMS subjects.
        context.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf(Telephony.Mms._ID),
            "${Telephony.Mms.SUBJECT} LIKE ? ESCAPE '\\' AND ${Telephony.Mms.MESSAGE_BOX} != ?",
            arrayOf(likePattern, Telephony.Mms.MESSAGE_BOX_DRAFTS.toString()),
            "${Telephony.Mms.DATE} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
            while (cursor.moveToNext() && matchingMids.size < scanBudget) {
                if (idIdx >= 0 && !cursor.isNull(idIdx)) {
                    matchingMids.add(cursor.getLong(idIdx).toString())
                }
            }
        }

        if (matchingMids.isEmpty()) return@calendarProviderResult emptyList()

        val projection = arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.READ,
            Telephony.Mms.SUBJECT,
        )
        val result = mutableListOf<SmsMessageRecord>()

        // Query in chunks of 100 to stay well below SQLite's bind-parameter limit.
        for (chunk in matchingMids.chunked(100)) {
            if (result.size >= limit) break
            val placeholders = chunk.joinToString(",") { "?" }
            val mmsSelection =
                "${Telephony.Mms._ID} IN ($placeholders) AND ${Telephony.Mms.MESSAGE_BOX} != ?"
            val mmsArgs = (chunk + Telephony.Mms.MESSAGE_BOX_DRAFTS.toString()).toTypedArray()

            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                projection,
                mmsSelection,
                mmsArgs,
                "${Telephony.Mms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Mms._ID)
                val threadIdx = cursor.getColumnIndex(Telephony.Mms.THREAD_ID)
                val dateIdx = cursor.getColumnIndex(Telephony.Mms.DATE)
                val boxIdx = cursor.getColumnIndex(Telephony.Mms.MESSAGE_BOX)
                val readIdx = cursor.getColumnIndex(Telephony.Mms.READ)
                val subIdx = cursor.getColumnIndex(Telephony.Mms.SUBJECT)

                while (cursor.moveToNext() && result.size < limit) {
                    val mmsId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
                    val rawDate = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val dateMs = AndroidSmsTools.mmsTimestampToMillis(rawDate)
                    val msgBox = if (boxIdx >= 0) cursor.getInt(boxIdx) else Telephony.Mms.MESSAGE_BOX_INBOX
                    val direction = if (msgBox == Telephony.Mms.MESSAGE_BOX_INBOX) "incoming" else "outgoing"
                    val addrInfo = readMmsAddresses(mmsId, direction)
                    if (address != null && addrInfo.allAddresses.none { addressesMatch(it, address) }) {
                        continue
                    }
                    val tid = if (threadIdx >= 0 && !cursor.isNull(threadIdx)) {
                        cursor.getLong(threadIdx).toString()
                    } else {
                        null
                    }
                    val read = if (readIdx >= 0 && !cursor.isNull(readIdx)) cursor.getInt(readIdx) != 0 else null
                    val subject = if (subIdx >= 0) cursor.getString(subIdx)?.trim()?.takeIf { it.isNotEmpty() } else null
                    val parts = readMmsParts(mmsId)
                    val body = parts.textBody.ifBlank { subject.orEmpty() }

                    result.add(
                        SmsMessageRecord(
                            id = "mms:$mmsId",
                            threadId = tid,
                            kind = "mms",
                            direction = direction,
                            address = addrInfo.primaryAddress,
                            addresses = addrInfo.allAddresses,
                            body = body,
                            timestampMs = dateMs,
                            read = read,
                            attachments = parts.attachments,
                        ),
                    )
                }
            }
        }
        result.sortedByDescending { it.timestampMs }.take(limit)
    }

    private data class MmsAddresses(
        val primaryAddress: String,
        val allAddresses: List<String>,
    )

    private fun readMmsAddresses(mmsId: String, direction: String): MmsAddresses {
        val uri = Uri.parse("content://mms/$mmsId/addr")
        val projection = arrayOf(
            Telephony.Mms.Addr.ADDRESS,
            Telephony.Mms.Addr.TYPE,
        )
        val all = linkedSetOf<String>()
        var fromAddr: String? = null
        var toAddr: String? = null

        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val addrIdx = cursor.getColumnIndex(Telephony.Mms.Addr.ADDRESS)
                val typeIdx = cursor.getColumnIndex(Telephony.Mms.Addr.TYPE)
                while (cursor.moveToNext()) {
                    val raw = if (addrIdx >= 0) cursor.getString(addrIdx)?.trim().orEmpty() else ""
                    if (raw.isEmpty() || raw.equals(INSERT_ADDRESS_TOKEN, ignoreCase = true)) continue
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else 0
                    all.add(raw)
                    if (type == MMS_ADDR_TYPE_FROM && fromAddr == null) fromAddr = raw
                    if (type == MMS_ADDR_TYPE_TO && toAddr == null) toAddr = raw
                }
            }
        }

        val primary = when (direction) {
            "incoming" -> fromAddr ?: all.firstOrNull().orEmpty()
            else -> toAddr ?: all.firstOrNull().orEmpty()
        }
        return MmsAddresses(primaryAddress = primary, allAddresses = all.toList())
    }

    private data class MmsParts(
        val textBody: String,
        val attachments: List<SmsAttachmentMeta>,
    )

    private fun readMmsTextOnly(mmsId: String): String {
        val partUri = Uri.parse("content://mms/part")
        val textParts = mutableListOf<String>()
        runCatching {
            context.contentResolver.query(
                partUri,
                arrayOf("_id", "ct", "text", "_data"),
                "mid = ? AND LOWER(ct) LIKE 'text/plain%'",
                arrayOf(mmsId),
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val textIdx = cursor.getColumnIndex("text")
                val dataIdx = cursor.getColumnIndex("_data")
                while (cursor.moveToNext()) {
                    val partId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
                    val inlineText = if (textIdx >= 0) cursor.getString(textIdx) else null
                    val dataPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    val resolvedText = when {
                        !inlineText.isNullOrEmpty() -> inlineText
                        !dataPath.isNullOrEmpty() -> readPlainTextPartCapped(partId)
                        else -> null
                    }
                    if (!resolvedText.isNullOrEmpty()) {
                        textParts.add(resolvedText)
                    }
                }
            }
        }
        return textParts.joinToString("\n")
    }

    private fun readMmsParts(mmsId: String): MmsParts {
        val partUri = Uri.parse("content://mms/part")
        val projection = arrayOf("_id", "ct", "text", "name", "fn", "cl", "_data")
        val textParts = mutableListOf<String>()
        val attachments = mutableListOf<SmsAttachmentMeta>()

        runCatching {
            context.contentResolver.query(
                partUri,
                projection,
                "mid = ?",
                arrayOf(mmsId),
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex("_id")
                val ctIdx = cursor.getColumnIndex("ct")
                val textIdx = cursor.getColumnIndex("text")
                val nameIdx = cursor.getColumnIndex("name")
                val fnIdx = cursor.getColumnIndex("fn")
                val clIdx = cursor.getColumnIndex("cl")
                val dataIdx = cursor.getColumnIndex("_data")

                while (cursor.moveToNext()) {
                    val partId = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
                    val ct = if (ctIdx >= 0) cursor.getString(ctIdx) else null
                    if (ct.isNullOrBlank() || AndroidSmsTools.isSmilContentType(ct)) {
                        continue
                    }
                    if (AndroidSmsTools.isPlainTextContentType(ct)) {
                        val inlineText = if (textIdx >= 0) cursor.getString(textIdx) else null
                        val dataPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                        val resolvedText = when {
                            !inlineText.isNullOrEmpty() -> inlineText
                            !dataPath.isNullOrEmpty() -> readPlainTextPartCapped(partId)
                            else -> null
                        }
                        if (!resolvedText.isNullOrEmpty()) {
                            textParts.add(resolvedText)
                        }
                    } else {
                        val sizeBytes = queryPartSizeBytes(partId)
                        val meta = AndroidSmsTools.buildAttachmentMeta(
                            partId = partId,
                            contentType = ct,
                            name = if (nameIdx >= 0) cursor.getString(nameIdx) else null,
                            filename = if (fnIdx >= 0) cursor.getString(fnIdx) else null,
                            contentLocation = if (clIdx >= 0) cursor.getString(clIdx) else null,
                            sizeBytes = sizeBytes,
                        )
                        if (meta != null) {
                            attachments.add(meta)
                        }
                    }
                }
            }
        }

        return MmsParts(
            textBody = textParts.joinToString("\n"),
            attachments = attachments,
        )
    }

    private fun readPlainTextPartCapped(partId: String): String? = runCatching {
        val uri = Uri.parse("content://mms/part/$partId")
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val reader = stream.bufferedReader(Charsets.UTF_8)
            AndroidSmsTools.readCappedChars(reader, AndroidSmsTools.MAX_BODY_CHARS + 1)
                .takeIf { it.isNotEmpty() }
        }
    }.getOrNull()

    private fun queryPartSizeBytes(partId: String): Long? = runCatching {
        val uri = Uri.parse("content://mms/part/$partId")
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            afd.length.takeIf { it >= 0L }
        }
    }.getOrNull()

    companion object {
        private const val INSERT_ADDRESS_TOKEN = "insert-address-token"
        private const val MMS_ADDR_TYPE_FROM = 137
        private const val MMS_ADDR_TYPE_TO = 151
    }
}

private class ContentResolverSmsContactDirectory(
    private val context: Context,
) : SmsContactDirectory {

    override suspend fun lookupDisplayName(phoneNumber: String): String? = withContext(Dispatchers.IO) {
        val trimmed = phoneNumber.trim()
        if (trimmed.isEmpty()) return@withContext null
        runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(trimmed),
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.trim()?.takeIf { it.isNotEmpty() } else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    override suspend fun findNumbersByName(nameQuery: String): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            val trimmed = nameQuery.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? ESCAPE '\\'"
            val selectionArgs = arrayOf(AndroidDeviceTools.likeContainsPattern(trimmed))
            val matches = mutableListOf<Pair<String, String>>()

            AndroidDeviceTools.calendarProviderResult(emptyList()) {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (cursor.moveToNext() && matches.size < 50) {
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                        val num = if (numIdx >= 0) cursor.getString(numIdx)?.trim().orEmpty() else ""
                        if (num.isNotEmpty() && AndroidSmsTools.isValidPhoneNumber(num)) {
                            matches.add(name to num)
                        }
                    }
                }
                matches
            }
        }
}

private class PlatformDirectSmsSender(
    private val context: Context,
) : DirectSmsSender {

    override suspend fun send(destination: String, text: String): Int = withContext(Dispatchers.IO) {
        val manager = resolveSmsManager()
        val parts = manager.divideMessage(text)
            ?: throw IllegalStateException("SmsManager failed to divide message")
        if (parts.isEmpty()) {
            throw IllegalStateException("SmsManager produced empty message parts")
        }
        if (parts.size > 1) {
            manager.sendMultipartTextMessage(destination, null, parts, null, null)
        } else {
            manager.sendTextMessage(destination, null, parts[0], null, null)
        }
        parts.size
    }

    private fun resolveSmsManager(): SmsManager {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (base != null) {
                val subId = SubscriptionManager.getDefaultSmsSubscriptionId()
                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    val subManager = runCatching { base.createForSubscriptionId(subId) }.getOrNull()
                    if (subManager != null) return subManager
                }
                return base
            }
        }
        @Suppress("DEPRECATION")
        return SmsManager.getDefault()
    }
}

private class IntentDraftSmsLauncher(
    private val context: Context,
) : DraftSmsLauncher {

    override suspend fun openComposer(recipient: String, text: String) {
        withContext(Dispatchers.Main.immediate) {
            val intent = Intent(
                Intent.ACTION_SENDTO,
                Uri.parse("smsto:${Uri.encode(recipient)}"),
            ).apply {
                putExtra("sms_body", text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
