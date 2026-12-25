package jp.nuits.echomuse.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.R
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.sendChat
import java.io.IOException
import java.io.File

internal class ChatController(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val matchesOwner: (String) -> Boolean,
    private val activeSession: () -> LinkSession?,
    private val storeDir: () -> File?,
    private val mainChatNames: () -> Set<String>,
    private val s: (Int, String) -> String,
) {
    private val chatEdit = Mutex()

    fun chatsFor(owner: String, session: LinkSession?): ChatTargets {
        val state = _state.value
        if (owner.isEmpty() || state.pairedOwnerKey != owner || !matchesOwner(owner)) {
            throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
        }
        if (session != null && (activeSession() !== session || !session.isReadyAndOpen)) {
            throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
        }
        return state.chats ?: throw CommandFailure("invalid_chats", s(R.string.chat_error_invalid_chats, "Could not load chat destination settings."))
    }

    private inline fun localizedChatErrors(block: () -> ChatTargets): ChatTargets = try {
        block()
    } catch (e: CommandFailure) {
        throw when (e.code) {
            "unknown_chat" -> CommandFailure(e.code, s(R.string.chat_error_unknown, "That chat destination is not registered on this device."))
            "invalid_name" -> CommandFailure(e.code, s(R.string.chat_error_invalid_name, "Enter a name other than Main (1–32 characters)."))
            "duplicate_chat" -> CommandFailure(e.code, s(R.string.chat_error_duplicate, "A chat destination with that name already exists."))
            "vm_changed" -> CommandFailure(e.code, s(R.string.chat_error_vm_changed, "The connected Muse has changed."))
            else -> e
        }
    }

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession?,
    ): ChatTargets = withContext(Dispatchers.IO) {
        if (!chatEdit.tryLock()) throw CommandFailure("busy", s(R.string.chat_error_busy, "A chat destination change is already in progress."))
        try {
            val current = chatsFor(owner, session)
            val dir = storeDir() ?: throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
            val next = if (action == ChatAction.SELECT) {
                localizedChatErrors { current.select(name, mainChatNames()) }
            } else {
                if (session == null) throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
                localizedChatErrors {
                    current.create(
                        name = name,
                        switch = action == ChatAction.CREATE_AND_SELECT,
                        vm = session.vmId,
                        firstMessage = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE),
                        reservedNames = mainChatNames(),
                    ) { message, id ->
                        try {
                            session.sendChat(message, sessionId = id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            throw CommandFailure("create_unconfirmed", s(R.string.chat_error_create_unconfirmed, "Could not confirm creation. Please check in Muse."))
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            chatsFor(owner, session)
            if (next != current) {
                try {
                    next.save(dir, owner)
                } catch (_: IOException) {
                    throw CommandFailure("storage_error", s(R.string.chat_error_storage, "Could not save the chat destination on this device."))
                }
                _state.update { if (it.pairedOwnerKey == owner) it.copy(chats = next) else it }
            }
            next
        } finally {
            chatEdit.unlock()
        }
    }
}
