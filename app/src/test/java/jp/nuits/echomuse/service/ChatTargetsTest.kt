package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.UUID

class ChatTargetsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mainAtFirstThenPersistMultipleChatsWithoutChangingAnActiveCall() = runBlocking {
        val dir = temp.newFolder()
        val empty = requireNotNull(ChatTargets.load(dir, "owner"))
        assertNull(empty.threadId)
        val ids = mutableListOf<String>()
        val send: suspend (String, String) -> Unit = { message, id ->
            assertEquals(ChatTargets.FIRST_MESSAGE, message)
            assertEquals(id, UUID.fromString(id).toString())
            ids.add(id)
        }
        val living = empty.create(" Living Room ", true, "vm", send = send)
        val food = living.create("Cooking", false, "vm", send = send)
        assertEquals(2, ids.distinct().size)
        assertEquals("Living Room", food.selected)
        assertEquals(ids[0], food.threadId)
        val next = food.select("Cooking")
        assertEquals(ids[0], living.threadId)
        assertEquals(ids[1], next.threadId)
        next.save(dir, "owner")
        assertEquals(next, ChatTargets.load(dir, "owner"))
        assertEquals(ChatTargets(), ChatTargets.load(dir, "other"))
        next.select(ChatTargets.MAIN).save(dir, "owner")
        val restored = requireNotNull(ChatTargets.load(dir, "owner"))
        assertNull(restored.threadId)
        assertEquals(ids[0], restored.select("Living Room").threadId)
    }

    @Test fun refuseInvalidDuplicateOrForeignNamesBeforeSending() = runBlocking {
        val existing = ChatTargets().create("Cooking", true, "vm") { _, _ -> }
        for (name in listOf(" ", "Main", "MAIN", "Main Chat", " Cooking ", "a\nb", "x".repeat(33))) {
            val error = runCatching { existing.create(name, true, "vm") { _, _ -> fail() } }.exceptionOrNull()
            assertTrue(error is CommandFailure)
        }
        val changed = runCatching { existing.create("Other", true, "other") { _, _ -> fail() } }.exceptionOrNull()
        assertTrue(changed is CommandFailure)
        assertThrows(CommandFailure::class.java) { existing.select("Missing") }
        assertEquals("Cooking", existing.selected)
    }

    @Test fun localizedMainNamesNormalizeToMainAndStayReserved() = runBlocking {
        val extraMainNames = setOf("Primary", "Primary Chat")
        val existing = ChatTargets().create("Cooking", true, "vm") { _, _ -> }
        for (name in listOf("main", " Main ", "Primary", " Primary Chat ")) {
            assertEquals(ChatTargets.MAIN, existing.select(name, extraMainNames).selected)
        }
        assertThrows(CommandFailure::class.java) { existing.select("Primary") }
        val reserved = runCatching {
            existing.create("Primary", true, "vm", reservedNames = extraMainNames) { _, _ -> fail() }
        }.exceptionOrNull()
        assertEquals("invalid_name", (reserved as CommandFailure).code)

        val dir = temp.newFolder()
        existing.copy(selected = "Primary").save(dir, "owner")
        assertNull(ChatTargets.load(dir, "owner"))
        val restored = requireNotNull(ChatTargets.load(dir, "owner", extraMainNames))
        assertEquals(ChatTargets.MAIN, restored.selected)
        assertEquals(existing.threads, restored.threads)
    }

    @Test fun createSendsTheGivenFirstMessage() = runBlocking {
        var sent = ""
        ChatTargets().create("Cooking", true, "vm", firstMessage = "Hello") { message, _ -> sent = message }
        assertEquals("Hello", sent)
    }

    @Test fun failedPostIsNotRetriedOrSelected() = runBlocking {
        var sends = 0
        val before = ChatTargets()
        val failure = runCatching {
            before.create("Cooking", true, "vm") { _, _ ->
                sends++
                throw IOException()
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, sends)
        assertEquals(ChatTargets(), before)
    }

    @Test fun corruptedSelectionIsNotMain() {
        val dir = temp.newFolder()
        val file = File(dir, "call-chats.json")
        for (data in listOf("{", "{}", """{"owner":"owner","vm":"v","selected":"lost","threads":{}}""",
            """{"owner":"owner","vm":"v","selected":"lost","threads":{"lost":""}}""")) {
            file.writeText(data)
            assertNull(ChatTargets.load(dir, "owner"))
        }
    }
    @Test fun reservedNamesAndStoredDestinationsAreLocaleIndependent() = runBlocking {
        val english = setOf("Main", "Main Chat")
        val japanese = setOf("メイン", "メインチャット")
        val dir = temp.newFolder()
        for (name in english + japanese) {
            val failure = runCatching {
                ChatTargets().create(name, true, "vm", reservedNames = english) { _, _ -> fail() }
            }.exceptionOrNull()
            assertEquals("invalid_name", (failure as CommandFailure).code)
        }
        val saved = ChatTargets("メイン", mapOf("メイン" to java.util.UUID.randomUUID().toString()), "vm")
        saved.save(dir, "owner")
        for (names in listOf(english, japanese)) {
            val restored = requireNotNull(ChatTargets.load(dir, "owner", names))
            assertEquals(saved.threadId, restored.select("メイン", names).threadId)
            assertNull(restored.select(ChatTargets.MAIN, names).threadId)
        }
    }
}
