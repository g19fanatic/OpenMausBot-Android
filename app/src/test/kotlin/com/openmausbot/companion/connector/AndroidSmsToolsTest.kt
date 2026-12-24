package com.openmausbot.companion.connector

import java.io.Reader
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class AndroidSmsToolsTest {

    private class FakeDataSource(
        var threadsMessages: List<SmsMessageRecord> = emptyList(),
        var listMessagesResult: List<SmsMessageRecord> = emptyList(),
        var searchMessagesResult: List<SmsMessageRecord> = emptyList(),
    ) : SmsProviderDataSource {
        override suspend fun readRecentForThreads(
            sinceMs: Long?,
            maxSmsRows: Int,
            maxMmsRows: Int,
            threadLimit: Int,
        ): List<SmsMessageRecord> = threadsMessages.filter { sinceMs == null || it.timestampMs >= sinceMs }

        override suspend fun listMessages(
            threadId: String?,
            address: String?,
            sinceMs: Long?,
            limit: Int,
        ): List<SmsMessageRecord> = listMessagesResult
            .filter { threadId == null || it.threadId == threadId }
            .filter { address == null || it.addresses.any { a -> addressesMatch(a, address) } }
            .filter { sinceMs == null || it.timestampMs >= sinceMs }
            .sortedByDescending { it.timestampMs }
            .take(limit)

        override suspend fun searchMessages(
            query: String,
            address: String?,
            limit: Int,
        ): List<SmsMessageRecord> = searchMessagesResult
            .filter { it.body.contains(query, ignoreCase = true) }
            .filter { address == null || it.addresses.any { a -> addressesMatch(a, address) } }
            .sortedByDescending { it.timestampMs }
            .take(limit)
    }

    private class FakeContacts(
        private val namesByNumber: Map<String, String> = emptyMap(),
        private val entries: List<Pair<String, String>> = emptyList(),
    ) : SmsContactDirectory {
        var lookupCalls = 0
        var resolveCalls = 0

        override suspend fun lookupDisplayName(phoneNumber: String): String? {
            lookupCalls++
            return namesByNumber.entries.firstOrNull { addressesMatch(it.key, phoneNumber) }?.value
        }

        override suspend fun findNumbersByName(nameQuery: String): List<Pair<String, String>> {
            resolveCalls++
            return entries.filter { (name, _) -> name.contains(nameQuery, ignoreCase = true) }
        }
    }

    @Test
    fun `phone normalization and matching handle international and formatted numbers`() {
        assertEquals("+15551234567", normalizePhoneAddress(" +1 (555) 123-4567 "))
        assertEquals("5551234567", normalizePhoneAddress("555.123-4567"))
        assertEquals("amex", normalizePhoneAddress(" AMEX "))

        assertTrue(addressesMatch("+1 (555) 123-4567", "5551234567"))
        assertTrue(addressesMatch("+81 90-1234-5678", "090-1234-5678"))
        assertTrue(addressesMatch("AMEX", "amex"))
        assertFalse(addressesMatch("212-555-1234", "917-555-1234"))
        assertFalse(addressesMatch("AMEX", "5551234567"))
        assertFalse(addressesMatch("+15551234567", "+4415551234567"))
        assertFalse(addressesMatch("5551234", "+12125551234"))
    }

    @Test
    fun `phone number validation accepts dot-separated and dialable formats and rejects names or invalid chars`() {
        assertTrue(AndroidSmsTools.isValidPhoneNumber("+1 (555) 123-4567"))
        assertTrue(AndroidSmsTools.isValidPhoneNumber("555.123.4567"))
        assertTrue(AndroidSmsTools.isValidPhoneNumber("*67 555-0100#"))
        assertFalse(AndroidSmsTools.isValidPhoneNumber("Alice"))
        assertFalse(AndroidSmsTools.isValidPhoneNumber("   "))
        assertFalse(AndroidSmsTools.isValidPhoneNumber("---"))
        assertFalse(AndroidSmsTools.isValidPhoneNumber("+1555;drop"))
    }

    @Test
    fun `MMS timestamp converts seconds to millis and leaves millis intact`() {
        assertEquals(1_700_000_000_000L, AndroidSmsTools.mmsTimestampToMillis(1_700_000_000L))
        assertEquals(1_700_000_000_123L, AndroidSmsTools.mmsTimestampToMillis(1_700_000_000_123L))
        assertEquals(0L, AndroidSmsTools.mmsTimestampToMillis(0L))
    }

    @Test
    fun `buildAttachmentMeta extracts non-text metadata and skips plain text and SMIL with charset params`() {
        assertNull(AndroidSmsTools.buildAttachmentMeta("1", "text/plain", "a.txt", null, null, 10))
        assertNull(AndroidSmsTools.buildAttachmentMeta("1b", "TEXT/PLAIN; charset=utf-8", "a.txt", null, null, 10))
        assertNull(AndroidSmsTools.buildAttachmentMeta("2", "application/smil", "smil.xml", null, null, 20))
        assertNull(AndroidSmsTools.buildAttachmentMeta("2b", "application/smil; charset=utf-8", "smil.xml", null, null, 20))
        assertTrue(AndroidSmsTools.isPlainTextContentType("text/plain; charset=utf-8"))
        assertTrue(AndroidSmsTools.isSmilContentType("APPLICATION/SMIL"))

        val img = AndroidSmsTools.buildAttachmentMeta(
            partId = "3",
            contentType = "image/jpeg",
            name = null,
            filename = "photo.jpg",
            contentLocation = "fallback.jpg",
            sizeBytes = 42_000L,
        )
        assertNotNull(img)
        assertEquals("3", img.partId)
        assertEquals("image/jpeg", img.contentType)
        assertEquals("photo.jpg", img.name)
        assertEquals(42_000L, img.sizeBytes)
    }

    @Test
    fun `readCappedChars loops across multi-chunk streams and respects maxChars`() {
        val source = "Hello, world! This is a chunked MMS plain text stream."
        val chunkedReader = object : Reader() {
            private var pos = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                if (pos >= source.length) return -1
                val step = minOf(3, len, source.length - pos)
                for (i in 0 until step) {
                    cbuf[off + i] = source[pos + i]
                }
                pos += step
                return step
            }
            override fun close() = Unit
        }

        assertEquals(source, AndroidSmsTools.readCappedChars(chunkedReader, 200))

        val cappedReader = object : Reader() {
            private var pos = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                if (pos >= source.length) return -1
                val step = minOf(2, len, source.length - pos)
                for (i in 0 until step) {
                    cbuf[off + i] = source[pos + i]
                }
                pos += step
                return step
            }
            override fun close() = Unit
        }
        assertEquals("Hello, wor", AndroidSmsTools.readCappedChars(cappedReader, 10))
    }

    @Test
    fun `LIKE escaping handles wildcards and backslashes for SMS search`() {
        assertEquals("%50\\% off\\_deal\\\\1%", AndroidDeviceTools.likeContainsPattern("50% off_deal\\1"))
    }

    @Test
    fun `threadId handles synthetic local and addr prefixes without leaking inbox and rejects invalid strings`() = runTest {
        val log = SmsSentLog(storageFile = null)
        log.record(address = "+15551234567", body = "Direct local msg", parts = 1, timestampMs = 2_000L, id = "loc-1")
        log.record(address = "+15559998888", body = "Unrelated local", parts = 1, timestampMs = 3_000L, id = "loc-2")

        val dataSource = FakeDataSource(
            listMessagesResult = listOf(
                SmsMessageRecord(
                    id = "sms:1",
                    threadId = "10",
                    kind = "sms",
                    direction = "incoming",
                    address = "+15551234567",
                    body = "Reply from Alice",
                    timestampMs = 4_000L,
                ),
                SmsMessageRecord(
                    id = "sms:2",
                    threadId = "99",
                    kind = "sms",
                    direction = "incoming",
                    address = "+15559998888",
                    body = "Secret message in another thread",
                    timestampMs = 5_000L,
                ),
            ),
        )
        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { false },
            smsSentLog = log,
            dataSource = dataSource,
            contactDirectory = FakeContacts(),
            directSmsSender = { _, _ -> 1 },
            draftSmsLauncher = { _, _ -> },
            zoneProvider = { ZoneOffset.UTC },
        )

        val localRes = tools.phoneListMessages(buildJsonObject { put("threadId", "local:+15551234567") })
        val localIds = localRes["messages"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("sms:1", "local:loc-1"), localIds)

        val addrRes = tools.phoneListMessages(buildJsonObject { put("threadId", "addr:+15551234567") })
        val addrIds = addrRes["messages"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("sms:1", "local:loc-1"), addrIds)

        assertFailsWith<IllegalArgumentException> {
            tools.phoneListMessages(buildJsonObject { put("threadId", "not-a-valid-thread") })
        }
        assertFailsWith<IllegalArgumentException> {
            tools.phoneListMessages(buildJsonObject { put("threadId", "local:") })
        }
    }

    @Test
    fun `mergeThreads deduplicates formatted addresses preferring E164 and merges SmsSentLog`() = runTest {
        val provider = listOf(
            SmsMessageRecord(
                id = "sms:1",
                threadId = "42",
                kind = "sms",
                direction = "incoming",
                address = "555-123-4567",
                addresses = listOf("555-123-4567"),
                body = "First",
                timestampMs = 1_000L,
            ),
            SmsMessageRecord(
                id = "sms:2",
                threadId = "42",
                kind = "sms",
                direction = "outgoing",
                address = "+15551234567",
                addresses = listOf("+15551234567"),
                body = "Second",
                timestampMs = 2_000L,
            ),
        )
        val sent = listOf(
            SmsSentRecord(
                id = "s1",
                threadId = null,
                address = "5551234567",
                normalizedAddress = "5551234567",
                body = "Companion follow-up",
                timestampMs = 60_000L,
                parts = 1,
            ),
        )

        val result = AndroidSmsTools.mergeThreads(
            providerMessages = provider,
            sentRecords = sent,
            limit = 20,
            contactResolver = { null },
            zone = ZoneOffset.UTC,
        )
        val threads = result["threads"]!!.jsonArray
        assertEquals(1, threads.size, "sent log entry must merge into single existing thread")
        val thread = threads.single().jsonObject
        assertEquals("42", thread["threadId"]?.jsonPrimitive?.content)
        assertEquals(listOf("+15551234567"), thread["addresses"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(3, thread["messageCount"]?.jsonPrimitive?.intOrNull)
        assertEquals("Companion follow-up", thread["snippet"]?.jsonPrimitive?.content)
    }

    @Test
    fun `mergeThreads enforces JSON byte budget and sets truncated true`() = runTest {
        val provider = (1..25).map { i ->
            SmsMessageRecord(
                id = "mms:$i",
                threadId = "$i",
                kind = "mms",
                direction = "incoming",
                address = "+1555000${i.toString().padStart(4, '0')}",
                addresses = (1..8).map { j -> "+1555${i.toString().padStart(3, '0')}${j.toString().padStart(4, '0')}" },
                body = "Group snippet ".repeat(15),
                timestampMs = 1_700_000_000_000L + i * 1_000L,
            )
        }
        val capped = AndroidSmsTools.mergeThreads(
            providerMessages = provider,
            sentRecords = emptyList(),
            limit = 25,
            contactResolver = { null },
            zone = ZoneOffset.UTC,
            maxResponseBytes = 2_000,
        )
        assertTrue(capped["truncated"]?.jsonPrimitive?.booleanOrNull == true)
        val bytes = capped.toString().toByteArray(Charsets.UTF_8).size
        assertTrue(bytes <= 2_100, "thread payload ($bytes B) must stay within byte budget")
        assertTrue(capped["threads"]!!.jsonArray.size in 1..10)
    }

    @Test
    fun `least-privilege contact enrichment only queries Contacts when enabled and granted`() = runTest {
        val dataSource = FakeDataSource(
            threadsMessages = listOf(
                SmsMessageRecord(
                    id = "sms:1",
                    threadId = "10",
                    kind = "sms",
                    direction = "incoming",
                    address = "+15551234567",
                    body = "Hi there",
                    timestampMs = 1_700_000_000_000L,
                    read = false,
                ),
            ),
            listMessagesResult = listOf(
                SmsMessageRecord(
                    id = "sms:1",
                    threadId = "10",
                    kind = "sms",
                    direction = "incoming",
                    address = "+15551234567",
                    body = "Hi there",
                    timestampMs = 1_700_000_000_000L,
                    read = false,
                ),
            ),
        )
        val contacts = FakeContacts(namesByNumber = mapOf("+15551234567" to "Alice"))
        var contactsAllowed = false
        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { contactsAllowed },
            smsSentLog = SmsSentLog(storageFile = null),
            dataSource = dataSource,
            contactDirectory = contacts,
            directSmsSender = { _, _ -> 1 },
            draftSmsLauncher = { _, _ -> },
            zoneProvider = { ZoneOffset.UTC },
        )

        val threadsDisabled = tools.phoneListMessageThreads(buildJsonObject {})
        assertEquals(0, contacts.lookupCalls, "must never query Contacts when disabled")
        val firstThreadDisabled = threadsDisabled["threads"]!!.jsonArray.first().jsonObject
        assertNull(firstThreadDisabled["contactNames"])

        val msgsDisabled = tools.phoneListMessages(buildJsonObject { put("threadId", "10") })
        assertEquals(0, contacts.lookupCalls)
        assertNull(msgsDisabled["messages"]!!.jsonArray.first().jsonObject["contactName"])

        contactsAllowed = true
        val threadsEnabled = tools.phoneListMessageThreads(buildJsonObject {})
        assertEquals(1, contacts.lookupCalls)
        val firstThreadEnabled = threadsEnabled["threads"]!!.jsonArray.first().jsonObject
        assertEquals("Alice", firstThreadEnabled["contactNames"]!!.jsonArray.first().jsonPrimitive.content)

        val msgsEnabled = tools.phoneListMessages(buildJsonObject { put("threadId", "10") })
        assertEquals("Alice", msgsEnabled["messages"]!!.jsonArray.first().jsonObject["contactName"]?.jsonPrimitive?.content)
    }

    @Test
    fun `merges SmsSentLog with companion_sent source and deduplicates within 10s window`() = runTest {
        val log = SmsSentLog(storageFile = null)
        log.record(
            address = "555-123-4567",
            body = "On my way",
            parts = 1,
            timestampMs = 1_700_000_005_000L,
            id = "dup-1",
        )
        log.record(
            address = "+1 (555) 123-4567",
            body = "Running 5 mins late",
            parts = 1,
            timestampMs = 1_700_000_060_000L,
            id = "unique-2",
        )

        val dataSource = FakeDataSource(
            listMessagesResult = listOf(
                SmsMessageRecord(
                    id = "sms:100",
                    threadId = "42",
                    kind = "sms",
                    direction = "outgoing",
                    address = "+15551234567",
                    body = "On my way",
                    timestampMs = 1_700_000_000_000L,
                    read = true,
                ),
                SmsMessageRecord(
                    id = "mms:200",
                    threadId = "42",
                    kind = "mms",
                    direction = "incoming",
                    address = "+15551234567",
                    body = "See photo",
                    timestampMs = 1_700_000_030_000L,
                    read = true,
                    attachments = listOf(
                        SmsAttachmentMeta(partId = "7", contentType = "image/png", name = "map.png", sizeBytes = 12345L),
                    ),
                ),
            ),
        )
        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { false },
            smsSentLog = log,
            dataSource = dataSource,
            contactDirectory = FakeContacts(),
            directSmsSender = { _, _ -> 1 },
            draftSmsLauncher = { _, _ -> },
            zoneProvider = { ZoneOffset.UTC },
        )

        val result = tools.phoneListMessages(buildJsonObject { put("threadId", "42") })
        val messages = result["messages"]!!.jsonArray
        assertEquals(3, messages.size, "duplicate sent-log entry must be deduped")
        assertEquals("local:unique-2", messages[0].jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals("companion_sent", messages[0].jsonObject["source"]?.jsonPrimitive?.content)
        assertEquals("mms:200", messages[1].jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals("image/png", messages[1].jsonObject["attachments"]!!.jsonArray[0].jsonObject["contentType"]?.jsonPrimitive?.content)
        assertEquals("sms:100", messages[2].jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals("provider", messages[2].jsonObject["source"]?.jsonPrimitive?.content)
    }

    @Test
    fun `enforces per-body 4000 char cap and total JSON byte budget with truncated flag`() = runTest {
        val hugeBody = "x".repeat(5_000)
        val (capped, wasTruncated) = AndroidSmsTools.truncateBody(hugeBody)
        assertEquals(4_000, capped.length)
        assertTrue(wasTruncated)

        val manyMessages = (1..20).map { i ->
            SmsMessageRecord(
                id = "sms:$i",
                threadId = "1",
                kind = "sms",
                direction = "incoming",
                address = "+15550000001",
                body = "a".repeat(2_000),
                timestampMs = 1_700_000_000_000L + i * 1_000L,
            )
        }
        val cappedJson = AndroidSmsTools.mergeMessages(
            providerMessages = manyMessages,
            sentRecords = emptyList(),
            limit = 20,
            contactResolver = { null },
            zone = ZoneOffset.UTC,
            maxResponseBytes = 6_000,
        )
        assertTrue(cappedJson["truncated"]?.jsonPrimitive?.booleanOrNull == true)
        val serializedBytes = cappedJson.toString().toByteArray(Charsets.UTF_8).size
        assertTrue(serializedBytes <= 6_200, "serialized payload ($serializedBytes B) should respect byte budget")
        assertTrue(cappedJson["messages"]!!.jsonArray.size in 1..3)
    }

    @Test
    fun `ambiguous contact names fail closed instead of silently picking the first match`() = runTest {
        val contacts = FakeContacts(
            entries = listOf(
                "Alex Jones" to "+15551110001",
                "Alex Smith" to "+15551110002",
                "Bob" to "+15552220001",
                "Bob" to "+15552220002",
                "Unique Pat" to "+1 (555) 333-0001",
                "Unique Pat" to "555.333.0001",
            ),
        )
        var sendCount = 0
        var lastDestination: String? = null
        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { true },
            smsSentLog = SmsSentLog(storageFile = null),
            dataSource = FakeDataSource(),
            contactDirectory = contacts,
            directSmsSender = { dest, _ ->
                sendCount++
                lastDestination = dest
                1
            },
            draftSmsLauncher = { _, _ -> },
            zoneProvider = { ZoneOffset.UTC },
        )

        // Ambiguous partial match
        val partialErr = assertFailsWith<IllegalArgumentException> {
            tools.phoneSendSms(buildJsonObject { put("to", "Alex"); put("text", "Hi") })
        }
        assertEquals(AndroidSmsTools.AMBIGUOUS_RECIPIENT_ERROR, partialErr.message)
        assertEquals(0, sendCount)

        // Ambiguous exact-name match with two distinct phone numbers
        val exactMultiErr = assertFailsWith<IllegalArgumentException> {
            tools.phoneSendSms(buildJsonObject { put("to", "Bob"); put("text", "Hi") })
        }
        assertEquals(AndroidSmsTools.AMBIGUOUS_RECIPIENT_ERROR, exactMultiErr.message)
        assertEquals(0, sendCount)

        // Unambiguous single contact whose number appears twice with different formatting
        val okRes = tools.phoneSendSms(buildJsonObject { put("to", "Unique Pat"); put("text", "Hi") })
        assertTrue(okRes["sent"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals(1, sendCount)
        assertEquals("+15553330001", lastDestination)
    }

    @Test
    fun `phoneSendSms strips formatting separators before handing destination to SmsManager`() = runTest {
        var sentDest: String? = null
        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { false },
            smsSentLog = SmsSentLog(storageFile = null),
            dataSource = FakeDataSource(),
            contactDirectory = FakeContacts(),
            directSmsSender = { dest, _ ->
                sentDest = dest
                1
            },
            draftSmsLauncher = { _, _ -> },
            zoneProvider = { ZoneOffset.UTC },
        )

        val res = tools.phoneSendSms(
            buildJsonObject {
                put("to", "555.123.4567")
                put("text", "Test dot number")
            },
        )
        assertTrue(res["sent"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals("5551234567", sentDest)
        assertEquals("5551234567", res["to"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `phoneSendSms sends via sender, records in SmsSentLog, and triggers notification callback`() = runTest {
        val log = SmsSentLog(storageFile = null)
        var sentTo: String? = null
        var sentBody: String? = null
        var notifiedRecipient: String? = null
        var notifiedSnippet: String? = null
        val contacts = FakeContacts(
            namesByNumber = mapOf("+15551234567" to "Alice"),
            entries = listOf("Alice" to "+15551234567"),
        )

        val tools = AndroidSmsTools(
            smsReadGranted = { true },
            smsSendGranted = { true },
            canResolveContacts = { true },
            smsSentLog = log,
            dataSource = FakeDataSource(),
            contactDirectory = contacts,
            directSmsSender = { dest, text ->
                sentTo = dest
                sentBody = text
                2
            },
            draftSmsLauncher = { _, _ -> },
            onDirectSmsSent = { recipient, snippet ->
                notifiedRecipient = recipient
                notifiedSnippet = snippet
            },
            clock = { 1_700_000_000_000L },
            zoneProvider = { ZoneOffset.UTC },
        )

        val result = tools.phoneSendSms(
            buildJsonObject {
                put("to", "Alice")
                put("text", "Hello Alice, arriving soon!")
            },
        )

        assertTrue(result["sent"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals("direct", result["mode"]?.jsonPrimitive?.contentOrNull)
        assertEquals(2, result["parts"]?.jsonPrimitive?.intOrNull)
        assertEquals("+15551234567", result["to"]?.jsonPrimitive?.contentOrNull)
        assertEquals("2023-11-14T22:13:20Z", result["sentAt"]?.jsonPrimitive?.contentOrNull)
        assertNotNull(result["localRecordId"]?.jsonPrimitive?.contentOrNull)

        assertEquals("+15551234567", sentTo)
        assertEquals("Hello Alice, arriving soon!", sentBody)
        assertEquals(1, log.all().size)
        assertEquals("Alice", notifiedRecipient)
        assertEquals("Hello Alice, arriving soon!", notifiedSnippet)
    }

    @Test
    fun `phoneSendMessage drafts via launcher and blocks name resolution when contacts disabled`() = runTest {
        var openedTo: String? = null
        var openedBody: String? = null
        val contacts = FakeContacts(entries = listOf("Alice" to "+15551234567"))

        val tools = AndroidSmsTools(
            smsReadGranted = { false },
            smsSendGranted = { false },
            canResolveContacts = { false },
            smsSentLog = SmsSentLog(storageFile = null),
            dataSource = FakeDataSource(),
            contactDirectory = contacts,
            directSmsSender = { _, _ -> 1 },
            draftSmsLauncher = { to, text ->
                openedTo = to
                openedBody = text
            },
        )

        assertFailsWith<IllegalArgumentException> {
            tools.phoneSendMessage(
                buildJsonObject {
                    put("to", "Alice")
                    put("text", "Hi")
                },
            )
        }
        assertEquals(0, contacts.resolveCalls)

        val res = tools.phoneSendMessage(
            buildJsonObject {
                put("to", "+1 555-123-4567")
                put("text", "Draft message")
            },
        )
        assertTrue(res["opened"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals("draft", res["mode"]?.jsonPrimitive?.contentOrNull)
        assertEquals("+15551234567", openedTo)
        assertEquals("Draft message", openedBody)
    }

    @Test
    fun `missing SMS permissions throw SecurityException`() = runTest {
        val tools = AndroidSmsTools(
            smsReadGranted = { false },
            smsSendGranted = { false },
            canResolveContacts = { false },
            smsSentLog = SmsSentLog(storageFile = null),
            dataSource = FakeDataSource(),
            contactDirectory = FakeContacts(),
            directSmsSender = { _, _ -> 1 },
            draftSmsLauncher = { _, _ -> },
        )

        assertFailsWith<SecurityException> { tools.phoneListMessageThreads(buildJsonObject {}) }
        assertFailsWith<SecurityException> { tools.phoneListMessages(buildJsonObject {}) }
        assertFailsWith<SecurityException> { tools.phoneSearchMessages(buildJsonObject { put("query", "hi") }) }
        assertFailsWith<SecurityException> {
            tools.phoneSendSms(buildJsonObject { put("to", "+15551234567"); put("text", "hi") })
        }
    }
}
