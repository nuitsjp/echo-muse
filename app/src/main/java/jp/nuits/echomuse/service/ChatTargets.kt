package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal enum class ChatAction { SELECT, CREATE, CREATE_AND_SELECT }

/** The label is local. Only the generated ID is used as a Muse thread ID. */
data class ChatTargets(
    val selected: String = MAIN,
    val threads: Map<String, String> = emptyMap(),
    val vmId: String = "",
) {
    val threadId: String? get() = if (selected == MAIN) null else threads.getValue(selected)

    fun select(name: String, extraMainNames: Set<String> = emptySet()): ChatTargets {
        val key = name.trim()
        // Existing user labels take priority even if the display language changes.
        if (key !in threads && (isMain(key) || key in extraMainNames)) return copy(selected = MAIN)
        if (key !in threads) {
            throw CommandFailure("unknown_chat", "Chat destination is not registered on this device")
        }
        return copy(selected = key)
    }

    internal suspend fun create(
        name: String,
        switch: Boolean,
        vm: String,
        firstMessage: String = FIRST_MESSAGE,
        reservedNames: Set<String> = emptySet(),
        send: suspend (String, String) -> Unit,
    ): ChatTargets {
        val key = name.trim()
        if (!validName(key) || isMain(key) || key in reservedNames) {
            throw CommandFailure("invalid_name", "Enter a name other than Main (1-32 characters)")
        }
        if (key in threads) throw CommandFailure("duplicate_chat", "A chat destination with that name already exists")
        if (threads.isNotEmpty() && vm != vmId) throw CommandFailure("vm_changed", "The connected Muse has changed")
        val id = UUID.randomUUID().toString()
        // Never forward dictated labels or previous conversations as a prompt.
        send(firstMessage, id)
        return ChatTargets(if (switch) key else selected, threads + (key to id), vm)
    }

    internal fun save(dir: File, owner: String) {
        val data = JSONObject().put("owner", owner).put("selected", selected)
            .put("vm", vmId).put("threads", JSONObject(threads))
        val temp = File.createTempFile("chats-", ".tmp", dir)
        try {
            temp.outputStream().use {
                it.write(data.toString().encodeToByteArray())
                it.fd.sync()
            }
            Files.move(temp.toPath(), File(dir, FILE).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val MAIN = "Main"
        const val FIRST_MESSAGE = "This chat will be used for Echo Muse conversations."
        private const val FILE = "call-chats.json"

        private fun isMain(name: String) = name.equals(MAIN, ignoreCase = true) ||
            name.equals("Main Chat", ignoreCase = true) || name == "メイン" || name == "メインチャット"

        private fun validName(name: String) = name.isNotBlank() && name.length <= 32 &&
            !name.equals(MAIN, ignoreCase = true) && !name.equals("Main Chat", ignoreCase = true) &&
            name.none { it.isISOControl() }

        /** A damaged selection must never silently route a call to main. */
        internal fun load(dir: File?, owner: String, extraMainNames: Set<String> = emptySet()): ChatTargets? {
            if (owner.isEmpty()) return ChatTargets()
            if (dir == null) return null
            val file = File(dir, FILE)
            if (!file.exists()) return ChatTargets()
            return try {
                val data = JSONObject(file.readText())
                val savedOwner = data.get("owner") as String
                require(savedOwner.isNotBlank())
                if (savedOwner != owner) return ChatTargets()
                val saved = data.getJSONObject("threads")
                val threads = saved.keys().asSequence().associateWith { name ->
                    require(validName(name))
                    (saved.get(name) as String).also { require(UUID.fromString(it).toString() == it) }
                }
                val vm = data.get("vm") as String
                require(threads.isEmpty() || vm.isNotBlank())
                ChatTargets(threads = threads, vmId = vm).select(data.get("selected") as String, extraMainNames)
            } catch (_: Exception) {
                null
            }
        }
    }
}
