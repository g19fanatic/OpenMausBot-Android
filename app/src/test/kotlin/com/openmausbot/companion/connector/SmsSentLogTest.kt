package com.openmausbot.companion.connector

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmsSentLogTest {

    @Test
    fun `evicts oldest entries beyond 100 and persists across reload`() {
        val dir = createTempDirectory("sms-sent-log-test").toFile()
        try {
            val file = File(dir, SmsSentLog.FILE_NAME)
            val log = SmsSentLog(storageFile = file)

            for (i in 1..105) {
                log.record(
                    address = "+1 (555) 000-${i.toString().padStart(4, '0')}",
                    body = "Message #$i",
                    parts = 1,
                    timestampMs = 1_000L * i,
                    id = "rec-$i",
                )
            }

            val all = log.all()
            assertEquals(100, all.size)
            assertEquals("rec-105", all.first().id)
            assertEquals("rec-6", all.last().id)

            // Reload from disk and verify identical bounded contents.
            val reloaded = SmsSentLog(storageFile = file)
            val reloadedAll = reloaded.all()
            assertEquals(100, reloadedAll.size)
            assertEquals("rec-105", reloadedAll.first().id)
            assertEquals("rec-6", reloadedAll.last().id)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `matches by address formatting, threadId, known addresses, and sinceMs`() {
        val log = SmsSentLog(storageFile = null)
        log.record(
            address = "+1 (555) 123-4567",
            body = "Older ping",
            parts = 1,
            threadId = "42",
            timestampMs = 10_000L,
            id = "r1",
        )
        log.record(
            address = "555-123-4567",
            body = "Newer without threadId",
            parts = 2,
            threadId = null,
            timestampMs = 20_000L,
            id = "r2",
        )
        log.record(
            address = "+1 555 999 8888",
            body = "Other recipient",
            parts = 1,
            threadId = "99",
            timestampMs = 30_000L,
            id = "r3",
        )

        val byAddress = log.forAddressOrThread(address = "5551234567")
        assertEquals(listOf("r2", "r1"), byAddress.map { it.id })

        val byThreadWithKnownAddr = log.forAddressOrThread(
            threadId = "42",
            addresses = listOf("+15551234567"),
        )
        assertEquals(listOf("r2", "r1"), byThreadWithKnownAddr.map { it.id })

        val sinceFiltered = log.forAddressOrThread(address = "+15551234567", sinceMs = 15_000L)
        assertEquals(listOf("r2"), sinceFiltered.map { it.id })
    }

    @Test
    fun `search filters case-insensitively by query and optional address`() {
        val log = SmsSentLog(storageFile = null)
        log.record(address = "+15551234567", body = "See you for Dinner!", parts = 1, timestampMs = 1000L, id = "a")
        log.record(address = "+15557654321", body = "dinner plans?", parts = 1, timestampMs = 2000L, id = "b")
        log.record(address = "+15551234567", body = "Lunch tomorrow", parts = 1, timestampMs = 3000L, id = "c")

        assertEquals(listOf("b", "a"), log.search("DINNER").map { it.id })
        assertEquals(listOf("a"), log.search("dinner", address = "555-123-4567").map { it.id })
        assertTrue(log.search("   ").isEmpty())
    }

    @Test
    fun `clear removes all in-memory records and deletes backing file`() {
        val dir = createTempDirectory("sms-sent-log-clear").toFile()
        try {
            val file = File(dir, SmsSentLog.FILE_NAME)
            val log = SmsSentLog(storageFile = file)
            log.record(address = "+15551234567", body = "Secret", parts = 1, timestampMs = 1000L)
            assertTrue(file.isFile)
            assertEquals(1, log.all().size)

            log.clear()
            assertTrue(log.all().isEmpty())
            assertFalse(file.exists())
            assertTrue(SmsSentLog(storageFile = file).all().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `forAddressOrThread handles synthetic local and addr threadIds safely`() {
        val log = SmsSentLog(storageFile = null)
        log.record(address = "+15551234567", body = "Target msg", parts = 1, timestampMs = 1000L, id = "m1")
        log.record(address = "+15559998888", body = "Other msg", parts = 1, timestampMs = 2000L, id = "m2")

        assertEquals(listOf("m1"), log.forAddressOrThread(threadId = "local:+15551234567").map { it.id })
        assertEquals(listOf("m1"), log.forAddressOrThread(threadId = "addr:555-123-4567").map { it.id })
        assertTrue(
            log.forAddressOrThread(threadId = "local:+15551234567", address = "+15559998888").isEmpty(),
            "conflicting synthetic threadId and address must return empty",
        )
    }

    @Test
    fun `addressesMatch rejects distinct international country codes and 7-digit area-code collisions`() {
        assertFalse(addressesMatch("+15551234567", "+4415551234567"))
        assertFalse(addressesMatch("5551234", "+12125551234"))
        assertFalse(addressesMatch("+12125551234", "555-1234"))
        assertTrue(addressesMatch("+1 (555) 123-4567", "5551234567"))
        assertTrue(addressesMatch("+81 90-1234-5678", "090-1234-5678"))
        assertTrue(addressesMatch("555-1234", "5551234"))
    }
}
