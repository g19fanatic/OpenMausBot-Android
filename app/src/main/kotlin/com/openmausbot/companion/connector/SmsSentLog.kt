package com.openmausbot.companion.connector

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SmsSentRecord(
    val id: String,
    val threadId: String? = null,
    val address: String,
    val normalizedAddress: String,
    val body: String,
    val timestampMs: Long,
    val parts: Int,
)

/**
 * Bounded, app-private local log of direct-sent SMS messages (max [MAX_ENTRIES]).
 *
 * `SmsManager` on modern Android does not guarantee that a non-default SMS app's
 * outgoing messages appear immediately (or at all) in `Telephony.Sms.CONTENT_URI`.
 * Recording them here allows subsequent reads/searches to merge companion-sent
 * messages cleanly until unpaired.
 *
 * Never logs phone numbers, contact names, or message bodies.
 */
class SmsSentLog(
    private val storageFile: File?,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    constructor(context: Context) : this(
        storageFile = File(context.applicationContext.filesDir, FILE_NAME),
        maxEntries = MAX_ENTRIES,
    )

    private val lock = Any()
    private val entries = mutableListOf<SmsSentRecord>()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        loadLocked()
    }

    fun record(
        address: String,
        body: String,
        parts: Int,
        threadId: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
    ): SmsSentRecord {
        val trimmedAddress = address.trim()
        val record = SmsSentRecord(
            id = id,
            threadId = threadId?.trim()?.takeIf { it.isNotEmpty() },
            address = trimmedAddress,
            normalizedAddress = normalizePhoneAddress(trimmedAddress),
            body = body,
            timestampMs = timestampMs,
            parts = maxOf(1, parts),
        )
        synchronized(lock) {
            entries.add(record)
            entries.sortBy { it.timestampMs }
            while (entries.size > maxEntries) {
                entries.removeAt(0)
            }
            persistLocked()
        }
        return record
    }

    fun forAddressOrThread(
        threadId: String? = null,
        address: String? = null,
        addresses: Collection<String> = emptyList(),
        sinceMs: Long? = null,
    ): List<SmsSentRecord> {
        val rawThread = threadId?.trim()?.takeIf { it.isNotEmpty() }
        val targetAddress = address?.trim()?.takeIf { it.isNotEmpty() }
        val syntheticAddress = when {
            rawThread?.startsWith("local:") == true ->
                rawThread.removePrefix("local:").trim().takeIf(String::isNotEmpty)
            rawThread?.startsWith("addr:") == true ->
                rawThread.removePrefix("addr:").trim().takeIf(String::isNotEmpty)
            else -> null
        }
        if (targetAddress != null && syntheticAddress != null && !addressesMatch(targetAddress, syntheticAddress)) {
            return emptyList()
        }
        val targetThread = if (syntheticAddress != null) null else rawThread
        val effectiveAddress = targetAddress ?: syntheticAddress
        val knownAddresses = addresses.mapNotNull { it.trim().takeIf(String::isNotEmpty) }

        return synchronized(lock) {
            entries.asSequence()
                .filter { entry ->
                    if (sinceMs != null && entry.timestampMs < sinceMs) return@filter false
                    if (targetThread != null && entry.threadId != null && entry.threadId != targetThread) {
                        return@filter false
                    }
                    when {
                        effectiveAddress != null ->
                            addressesMatch(entry.normalizedAddress, effectiveAddress)
                        targetThread != null ->
                            entry.threadId == targetThread ||
                                knownAddresses.any { addressesMatch(entry.normalizedAddress, it) }
                        knownAddresses.isNotEmpty() ->
                            knownAddresses.any { addressesMatch(entry.normalizedAddress, it) }
                        else -> true
                    }
                }
                .sortedByDescending { it.timestampMs }
                .toList()
        }
    }

    fun search(query: String, address: String? = null): List<SmsSentRecord> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val targetAddress = address?.trim()?.takeIf { it.isNotEmpty() }

        return synchronized(lock) {
            entries.asSequence()
                .filter { entry ->
                    if (targetAddress != null && !addressesMatch(entry.normalizedAddress, targetAddress)) {
                        return@filter false
                    }
                    entry.body.contains(needle, ignoreCase = true)
                }
                .sortedByDescending { it.timestampMs }
                .toList()
        }
    }

    fun all(): List<SmsSentRecord> = synchronized(lock) {
        entries.sortedByDescending { it.timestampMs }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            storageFile?.let { file ->
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
            }
        }
    }

    private fun loadLocked() {
        val file = storageFile ?: return
        if (!file.isFile) return
        val loaded = runCatching {
            json.decodeFromString<List<SmsSentRecord>>(file.readText())
        }.getOrNull() ?: return
        entries.clear()
        entries.addAll(loaded.sortedBy { it.timestampMs }.takeLast(maxEntries))
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val encoded = json.encodeToString(entries.toList())
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(encoded)
            if (!tmp.renameTo(file)) {
                file.writeText(encoded)
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 100
        const val FILE_NAME = "sms_sent_log.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/**
 * Normalizes a phone address for matching across formatting differences.
 * Alphanumeric sender IDs (e.g. bank/service short names) are lowercased;
 * numeric addresses strip punctuation while preserving a leading `+`.
 */
internal fun normalizePhoneAddress(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.any { it.isLetter() }) {
        return trimmed.lowercase(Locale.ROOT)
    }
    val leadingPlus = trimmed.startsWith("+")
    val core = buildString(trimmed.length) {
        for (ch in trimmed) {
            if (ch.isDigit() || ch == '*' || ch == '#') append(ch)
        }
    }
    if (core.isEmpty()) return trimmed
    return if (leadingPlus) "+$core" else core
}

/**
 * Returns true when two phone numbers or sender IDs refer to the same endpoint,
 * accounting for formatting and country-code / trunk-prefix differences without
 * falsely colliding distinct country codes or short local numbers.
 */
internal fun addressesMatch(first: String, second: String): Boolean {
    val a = normalizePhoneAddress(first)
    val b = normalizePhoneAddress(second)
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true

    if (a.any { it.isLetter() } || b.any { it.isLetter() }) {
        return false
    }

    val aIntl = a.startsWith("+")
    val bIntl = b.startsWith("+")
    // Two explicit E.164 international numbers with different prefixes/digits never match.
    if (aIntl && bIntl) return false

    val digitsA = a.filter { it.isDigit() }
    val digitsB = b.filter { it.isDigit() }
    if (digitsA.isEmpty() || digitsB.isEmpty()) return false
    if (digitsA == digitsB) return true

    // Require at least 10 digits on the shorter side before suffix-matching
    // so 7-digit local numbers never collide across different area codes.
    val minLen = minOf(digitsA.length, digitsB.length)
    if (minLen >= 10 && (digitsA.endsWith(digitsB) || digitsB.endsWith(digitsA))) {
        return true
    }

    // Handle domestic trunk '0' vs international country code (e.g., 09012345678 vs +819012345678).
    if (aIntl && !bIntl && digitsB.startsWith("0") && digitsB.length >= 10) {
        val trimmedB = digitsB.trimStart('0')
        if (trimmedB.length >= 9 && digitsA.endsWith(trimmedB)) return true
    }
    if (bIntl && !aIntl && digitsA.startsWith("0") && digitsA.length >= 10) {
        val trimmedA = digitsA.trimStart('0')
        if (trimmedA.length >= 9 && digitsB.endsWith(trimmedA)) return true
    }

    return false
}
