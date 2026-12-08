package ru.insolent.castoms.ig.chat

import android.app.Application
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.insolent.castoms.ig.crypto.EncryptedPayload
import ru.insolent.castoms.ig.crypto.KeyStorage
import ru.insolent.castoms.ig.crypto.MediaAttachment
import ru.insolent.castoms.ig.crypto.MediaCrypto
import ru.insolent.castoms.ig.crypto.MessageContent
import ru.insolent.castoms.ig.crypto.SimpleCryptoManager
import ru.insolent.castoms.ig.database.AttachmentEntity
import ru.insolent.castoms.ig.database.MessageEntity
import ru.insolent.castoms.ig.database.MessageStatus
import ru.insolent.castoms.ig.database.MessageWithAttachments
import ru.insolent.castoms.ig.network.DevicePayload
import ru.insolent.castoms.ig.network.NetworkClient
import ru.insolent.castoms.ig.network.SocketManager
import ru.insolent.castoms.ig.workers.MediaUploadWorker
import ru.insolent.castoms.ig.utils.GroupManager
import ru.insolent.castoms.ig.utils.ImageHelper
import ru.insolent.castoms.ig.utils.MessageManager
import ru.insolent.castoms.ig.utils.MessageSyncer
import ru.insolent.castoms.ig.utils.SessionManager
import ru.insolent.castoms.ig.utils.VideoHelper
import java.io.File
import java.util.UUID

/**
 * ViewModel чата с libsodium шифрованием (X25519 + XSalsa20-Poly1305).
 * Совместимо с веб-версией.
 */
@OptIn(FlowPreview::class)
class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val context = app.applicationContext
    private val sessionManager = SessionManager(context)
    private val messageManager = MessageManager(context)
    private val simpleCrypto = SimpleCryptoManager()
    private val keyStorage = KeyStorage(context)
    private val groupManager = GroupManager(context)

    val myId: String = sessionManager.getUserId() ?: ""

    private var chatId: String = ""
    private var contactName: String = ""
    private var isGroup = false

    private val _sessionReady = MutableStateFlow(false)
    val sessionReady: StateFlow<Boolean> = _sessionReady

    private val _peerOnline = MutableStateFlow<Boolean?>(null)
    val peerOnline: StateFlow<Boolean?> = _peerOnline

    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping

    private val groupTypingIds = mutableSetOf<String>()
    private val groupTypingJobs = mutableMapOf<String, kotlinx.coroutines.Job>()
    private val _groupTypingNames = MutableStateFlow<List<String>>(emptyList())
    val groupTypingNames: StateFlow<List<String>> = _groupTypingNames

    val messages: Flow<List<MessageWithAttachments>> by lazy {
        messageManager.observeChatHistoryWithAttachments(chatId)
    }

    private var typingStartSent = false
    private var typingStopJob: kotlinx.coroutines.Job? = null

    fun setup(chatId: String, contactName: String, isGroup: Boolean = false) {
        this.chatId = chatId
        this.contactName = contactName
        this.isGroup = isGroup
    }

    // ==================== Шифрование libsodium ====================

    /**
     * Шифрует контент для устройства получателя.
     * Используем preKey получателя + наш identity private key.
     */
    private suspend fun encryptForDevice(content: MessageContent, targetUserId: String, device: ru.insolent.castoms.ig.network.DeviceKeysBundle): DevicePayload {
        // Получаем preKey получателя (one-time public key)
        val theirPreKey = Base64.decode(device.preKey, Base64.NO_WRAP)

        // Наш identity private key
        val myIdentityPrivate = keyStorage.getIdentityPrivate()

        // Shared secret = X25519(ourIdentityPrivate, theirPreKey)
        val sharedSecret = simpleCrypto.computeSharedSecret(myIdentityPrivate, theirPreKey)

        // Шифруем
        val plaintext = content.toJson()
        val encrypted = simpleCrypto.encrypt(sharedSecret, plaintext)

        return DevicePayload(
            deviceId = deviceIdToInt(device.deviceId),
            type = 1, // libsodium
            data = encrypted
        )
    }

    fun deviceIdToInt(deviceId: String): Int {
        deviceId.toIntOrNull()?.let { return it }
        var hash = 0
        for (c in deviceId) {
            hash = (hash * 31 + c.code) and 0x7FFFFFFF
        }
        return hash % 16383 + 1
    }

    /**
     * Шифрует для всех устройств пользователя (личный чат)
     */
    private suspend fun encryptForUser(content: MessageContent, targetUserId: String): List<DevicePayload> {
        val resp = NetworkClient.apiService.getKeysBundle(targetUserId)
        val devices = resp.body()?.devices ?: throw IllegalStateException("Keys not found for $targetUserId")

        Log.d("ChatViewModel", "Devices for $targetUserId: ${devices.map { "${it.deviceId} -> ${deviceIdToInt(it.deviceId)}" }}")

        return devices.map { device ->
            val payload = encryptForDevice(content, targetUserId, device)
            // ПРОВЕРЬ: здесь deviceId должен быть ХЭШ от device.deviceId
            DevicePayload(
                deviceId = deviceIdToInt(device.deviceId), // ← должно быть 7187 для веба
                type = 1,
                data = payload.data
            )
        }
    }

    /**
     * Шифрует для всех участников группы
     */
    private suspend fun encryptForGroup(content: MessageContent): List<ru.insolent.castoms.ig.network.GroupDevicePayload> {
        val members = groupManager.getMembers(chatId).filter { it.userId != myId }
        val out = mutableListOf<ru.insolent.castoms.ig.network.GroupDevicePayload>()

        for (m in members) {
            val resp = NetworkClient.apiService.getKeysBundle(m.userId)
            val devices = resp.body()?.devices ?: continue

            for (d in devices) {
                val payload = encryptForDevice(content, m.userId, d)
                out.add(ru.insolent.castoms.ig.network.GroupDevicePayload(
                    userId = m.userId,
                    deviceId = payload.deviceId,
                    type = payload.type,
                    data = payload.data
                ))
            }
        }
        return out
    }

    // ==================== Отправка ====================

    suspend fun sendText(
        text: String,
        replyToMessageId: String? = null,
        replyToSenderName: String? = null,
        replyToContent: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val content = MessageContent(
                text = text,
                replyToMessageId = replyToMessageId,
                replyToSenderName = replyToSenderName,
                replyToContent = replyToContent
            )

            // Шифруем для получателя(ей)
            val payloads: List<DevicePayload> = if (isGroup) {
                // Для группы шифруем отдельно для каждого участника
                emptyList() // групповые payloads ниже
            } else {
                encryptForUser(content, chatId)
            }

            val groupPayloads: List<ru.insolent.castoms.ig.network.GroupDevicePayload> = if (isGroup) {
                encryptForGroup(content)
            } else {
                emptyList()
            }

            // Сохраняем контейнер для ретрая
            val container = if (isGroup) {
                Gson().toJson(mapOf("payloads" to groupPayloads))
            } else {
                Gson().toJson(mapOf("payloads" to payloads))
            }

            val messageId = messageManager.saveOutgoingMessage(
                chatId = chatId, content = text, myId = myId,
                encryptedPayload = EncryptedPayload(type = -1, data = container),
                status = MessageStatus.SENDING,
                replyToMessageId = replyToMessageId,
                replyToSenderName = replyToSenderName,
                replyToContent = replyToContent
            )

            val sent = if (isGroup) {
                SocketManager.sendGroupMessage(chatId, groupPayloads, messageId, "text")
            } else {
                SocketManager.sendEncryptedMessage(chatId, payloads, messageId, "text")
            }
            messageManager.updateStatus(chatId, messageId, if (sent) MessageStatus.SENT else MessageStatus.FAILED)
            sent
        } catch (e: Exception) {
            Log.e(TAG, "sendText failed", e)
            false
        }
    }

    // Остальные методы (sendMedia, sendVoiceMessage, deleteMessage и т.д.) — аналогично
    // с использованием encryptForUser/encryptForGroup вместо Signal Protocol

    // ==================== Сессия и статусы ====================

    fun initSession() {
        viewModelScope.launch {
            try {
                if (isGroup) {
                    groupManager.getMembers(chatId)
                    _sessionReady.value = true
                } else {
                    // Для libsodium не нужна предварительная инициализация сессии
                    // Ключи загружаются при необходимости
                    _sessionReady.value = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "initSession failed", e)
            }
        }
    }

    fun refreshOnlineStatus() {
        if (chatId.isEmpty() || isGroup) return
        viewModelScope.launch {
            try {
                val response = NetworkClient.apiService.getUserStatus(chatId)
                if (response.isSuccessful) _peerOnline.value = response.body()?.isOnline ?: false
            } catch (e: Exception) {
                Log.e(TAG, "refreshOnlineStatus failed", e)
            }
        }
    }

    fun updateContactOnline(isOnline: Boolean) {
        _peerOnline.value = isOnline
        viewModelScope.launch(Dispatchers.IO) {
            try { messageManager.updateContactOnlineStatus(chatId, isOnline) } catch (_: Exception) {}
        }
    }

    fun bindSocket() {
        SocketManager.onUserStatusChanged = { userId, isOnline ->
            if (userId == chatId) _peerOnline.value = isOnline
        }
        SocketManager.onTypingIndicator = { userId, chatIdParam, isTyping ->
            if (userId == chatId && chatIdParam == myId) _peerTyping.value = isTyping
        }
        SocketManager.onGroupTyping = { gId, userId, isTyping ->
            if (gId == chatId) onGroupTyping(userId, isTyping)
        }
    }

    fun unbindSocket() {
        SocketManager.onUserStatusChanged = null
        SocketManager.onTypingIndicator = null
        SocketManager.onGroupTyping = null
        typingStopJob?.cancel()
        groupTypingJobs.values.forEach { it.cancel() }
        groupTypingJobs.clear()
        groupTypingIds.clear()
        _groupTypingNames.value = emptyList()
    }

    fun onUserTyping() {
        if (!SocketManager.isConnected()) return
        if (!typingStartSent) {
            if (isGroup) SocketManager.sendGroupTyping(chatId, true)
            else SocketManager.sendTypingStart(chatId)
            typingStartSent = true
        }
        typingStopJob?.cancel()
        typingStopJob = viewModelScope.launch {
            delay(3000)
            sendTypingStop()
        }
    }

    fun sendTypingStop() {
        if (typingStartSent && SocketManager.isConnected()) {
            if (isGroup) SocketManager.sendGroupTyping(chatId, false)
            else SocketManager.sendTypingStop(chatId)
            typingStartSent = false
        }
        typingStopJob?.cancel()
        typingStopJob = null
    }

    fun onGroupTyping(userId: String, isTyping: Boolean) {
        if (!isGroup || userId == myId) return
        groupTypingJobs.remove(userId)?.cancel()
        if (isTyping) {
            groupTypingIds.add(userId)
            groupTypingJobs[userId] = viewModelScope.launch {
                delay(4000)
                groupTypingJobs.remove(userId)
                groupTypingIds.remove(userId)
                refreshTypingNames()
            }
        } else {
            groupTypingIds.remove(userId)
        }
        refreshTypingNames()
    }

    private fun refreshTypingNames() {
        viewModelScope.launch {
            val members = groupManager.getMembers(chatId)
            val nameMap = members.associate { it.userId to (it.displayName ?: it.username ?: it.userId) }
            _groupTypingNames.value = groupTypingIds.mapNotNull { nameMap[it] ?: it }
        }
    }

    // ==================== Синхронизация ====================

    fun syncNow() {
        if (chatId.isEmpty()) return
        viewModelScope.launch {
            MessageSyncer.syncChat(
                context = context,
                cryptoManager = null, // не используется для libsodium
                messageManager = messageManager,
                chatId = chatId,
                myId = myId,
                showNotification = false
            )
        }
    }

    fun markRead() {
        if (chatId.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val unread = messageManager.getUnreadMessages(chatId)
                for (msg in unread) {
                    messageManager.updateMessageStatus(chatId, msg.messageId, MessageStatus.READ)
                    SocketManager.sendReadReceipt(chatId, msg.messageId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "markRead failed", e)
            }
        }
    }


    // ==================== Методы для ChatActivity ====================

    suspend fun resetAttachmentProgress(messageId: String) = withContext(Dispatchers.IO) {
        try {
            for (att in messageManager.getAttachmentsForMessage(messageId)) {
                messageManager.updateAttachmentDownloadProgress(messageId, att.fileId, 0)
            }
        } catch (_: Exception) {}
    }

    suspend fun downloadAttachment(attachment: ru.insolent.castoms.ig.database.AttachmentEntity): String? =
        withContext(Dispatchers.IO) {
            messageManager.downloadAndDecryptMedia(
                context = context,
                fileId = attachment.fileId,
                encryptedKeyBase64 = attachment.encryptedKey,
                mediaType = attachment.mediaType,
                fileName = attachment.fileName,
                messageId = attachment.messageId,
                expectedFileSize = attachment.fileSize
            )
        }

    suspend fun sendEdit(messageId: String, text: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val actionContent = MessageContent(text = text, action = "edit", targetMessageId = messageId)
            val payloads = encryptForUser(actionContent, chatId)
            SocketManager.sendMessageAction(chatId, payloads, messageId)
            messageManager.updateMessageText(messageId, text)
            true
        } catch (e: Exception) {
            Log.e(TAG, "sendEdit failed", e)
            false
        }
    }

    suspend fun sendMedia(filePaths: List<String>, caption: String = ""): Boolean =
        withContext(Dispatchers.IO) {
            false // TODO: реализовать
        }

    suspend fun sendVoiceMessage(voiceFile: java.io.File): Boolean =
        withContext(Dispatchers.IO) {
            false // TODO: реализовать
        }

    fun resendPending() {
        if (chatId.isEmpty()) return
        viewModelScope.launch {
            messageManager.getPendingMessages(chatId).first().let { pending ->
                for (msg in pending) {
                    try { retryMessage(msg) } catch (e: Exception) {
                        messageManager.updateStatus(chatId, msg.messageId, MessageStatus.FAILED)
                    }
                }
            }
        }
    }

    suspend fun retryMessage(message: MessageEntity) = withContext(Dispatchers.IO) {
        try {
            val container = Gson().fromJson(message.encryptedPayload, Map::class.java)
            val payloadsJson = container["payloads"] as? List<Map<String, Any>> ?: return@withContext
            val isGroupPayload = payloadsJson.firstOrNull()?.containsKey("userId") == true
            val sent = if (isGroupPayload) {
                val groupPayloads = payloadsJson.map {
                    ru.insolent.castoms.ig.network.GroupDevicePayload(
                        it["userId"] as String, (it["deviceId"] as Number).toInt(),
                        (it["type"] as Number).toInt(), it["data"] as String)
                }
                SocketManager.sendGroupMessage(chatId, groupPayloads, message.messageId, "text")
            } else {
                val devicePayloads = payloadsJson.map {
                    DevicePayload((it["deviceId"] as Number).toInt(), (it["type"] as Number).toInt(), it["data"] as String)
                }
                SocketManager.sendEncryptedMessage(chatId, devicePayloads, message.messageId, "text")
            }
            messageManager.updateStatus(chatId, message.messageId, if (sent) MessageStatus.SENT else MessageStatus.FAILED)
        } catch (e: Exception) { Log.e(TAG, "retryMessage failed", e) }
    }

    suspend fun deleteMessage(message: MessageEntity) = withContext(Dispatchers.IO) {
        try {
            if (message.status != MessageStatus.FAILED) {
                val actionContent = MessageContent(action = "delete", targetMessageId = message.messageId)
                val payloads = encryptForUser(actionContent, chatId)
                SocketManager.sendMessageAction(chatId, payloads, message.messageId)
            }
            messageManager.deleteMessage(message.messageId)
        } catch (e: Exception) { Log.e(TAG, "deleteMessage failed", e) }
    }

    suspend fun getMessageById(messageId: String): MessageEntity? =
        withContext(Dispatchers.IO) { messageManager.getMessageById(messageId) }

    companion object {
        private const val TAG = "ChatViewModel"
    }
}
