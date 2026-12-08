package ru.insolent.castoms.ig.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import ru.insolent.castoms.ig.ChatActivity
import ru.insolent.castoms.ig.R
import ru.insolent.castoms.ig.crypto.EncryptedPayload
import ru.insolent.castoms.ig.crypto.KeyStorage
import ru.insolent.castoms.ig.crypto.MessageContent
import ru.insolent.castoms.ig.crypto.SimpleCryptoManager
import ru.insolent.castoms.ig.database.MessageStatus
import ru.insolent.castoms.ig.network.NetworkClient
import ru.insolent.castoms.ig.network.SocketManager
import ru.insolent.castoms.ig.utils.MessageManager
import ru.insolent.castoms.ig.utils.MessageSyncer
import ru.insolent.castoms.ig.utils.SessionManager

/**
 * Сервис приёма сообщений с libsodium дешифрованием.
 */
class MessageReceiverService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val TAG = "MessageReceiverService"
    private val NOTIFICATION_CHANNEL_ID = "chat_push_channel"

    private lateinit var messageManager: MessageManager
    private lateinit var sessionManager: SessionManager
    private lateinit var simpleCrypto: SimpleCryptoManager
    private lateinit var keyStorage: KeyStorage

    private var myId: String = ""
    private val downloadingFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var globalSyncJob: kotlinx.coroutines.Job? = null

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): MessageReceiverService = this@MessageReceiverService
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        sessionManager = SessionManager(applicationContext)
        myId = sessionManager.getUserId() ?: ""
        messageManager = MessageManager(applicationContext)
        simpleCrypto = SimpleCryptoManager()
        keyStorage = KeyStorage(applicationContext)

        Log.d(TAG, "Service created")

        // Глобальная синхронизация при старте
        syncAllChats()

        SocketManager.onConnected = {
            syncAllChats()
        }

        // Входящие личные сообщения
        SocketManager.onMessageReceived = { from, fromDeviceId, payload, messageId, timestamp ->
            serviceScope.launch { handleIncomingMessage(from, fromDeviceId, payload, messageId, timestamp) }
        }

        // Групповые сообщения
        SocketManager.onGroupMessage = { groupId, from, fromDeviceId, payload, messageId, timestamp ->
            serviceScope.launch { handleGroupMessage(groupId, from, fromDeviceId, payload, messageId, timestamp) }
        }

        // Системные сообщения
        SocketManager.onSystemMessage = { groupId, messageId, text, timestamp ->
            serviceScope.launch { handleSystemMessage(groupId, messageId, text, timestamp) }
        }

        // Статусы доставки/прочтения
        SocketManager.onMessageDelivered = { messageId, deliveredBy ->
            serviceScope.launch {
                val chatId = messageManager.getChatIdByMessageId(messageId)
                if (chatId != null) {
                    messageManager.updateMessageStatus(chatId, messageId, MessageStatus.DELIVERED)
                }
            }
        }

        SocketManager.onMessageRead = { messageId, readBy ->
            serviceScope.launch {
                val chatId = messageManager.getChatIdByMessageId(messageId)
                if (chatId != null) {
                    messageManager.updateMessageStatus(chatId, messageId, MessageStatus.READ)
                }
            }
        }

        // Действия (edit/delete)
        SocketManager.onMessageAction = { from, fromDeviceId, payload, targetMessageId ->
            serviceScope.launch {
                try {
                    val actionContent = decryptLibSodium(payload.data, from, fromDeviceId)
                    if (targetMessageId != null && actionContent.action != null) {
                        when (actionContent.action) {
                            "edit" -> messageManager.updateMessageText(targetMessageId, actionContent.text)
                            "delete" -> messageManager.deleteMessage(targetMessageId)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to process message_action", e)
                }
            }
        }
    }

    /**
     * Дешифрование libsodium сообщения.
     * Используем наш preKey private + identity key отправителя.
     */
    private suspend fun decryptLibSodium(encryptedData: String, fromUserId: String, fromDeviceId: String): MessageContent {
        // Получаем identity key отправителя
        val resp = NetworkClient.apiService.getIdentityKey(fromUserId, fromDeviceId)
        val theirIdentityKeyB64 = resp.body()?.identityKey
            ?: throw IllegalStateException("Sender identity key not found")
        val theirIdentityKey = Base64.decode(theirIdentityKeyB64, Base64.NO_WRAP)

        // Наш preKey private
        val myPreKeyPrivate = keyStorage.getPreKeyPrivate(1)

        // Shared secret
        val sharedSecret = simpleCrypto.computeSharedSecret(myPreKeyPrivate, theirIdentityKey)

        // ЛОГ: проверь, что ключи правильные
        Log.d("Decrypt", "theirIdentityKey: ${theirIdentityKeyB64.take(20)}...")
        Log.d("Decrypt", "myPreKeyPrivate: ${Base64.encodeToString(myPreKeyPrivate, Base64.NO_WRAP).take(20)}...")
        Log.d("Decrypt", "sharedSecret: ${Base64.encodeToString(sharedSecret, Base64.NO_WRAP).take(20)}...")
        Log.d("Decrypt", "encryptedData: ${encryptedData.take(50)}...")

        // Дешифруем
        val plaintext = simpleCrypto.decrypt(sharedSecret, encryptedData)
        Log.d("Decrypt", "plaintext: ${plaintext.take(50)}...")

        return MessageContent.fromJson(plaintext)
    }

    private suspend fun handleIncomingMessage(from: String, fromDeviceId: String, payload: EncryptedPayload, messageId: String, timestamp: Long) {
        try {
            val messageContent = decryptLibSodium(payload.data, from, fromDeviceId)
            val attachments = messageContent.attachments

            val messageType = when {
                attachments?.any { it.mediaType.startsWith("audio") } == true -> "audio"
                attachments?.any { it.mediaType == "image/gif" } == true -> "gif"
                attachments?.any { it.mediaType.startsWith("video") } == true -> "video"
                !attachments.isNullOrEmpty() -> "image"
                else -> "text"
            }

            try {
                messageManager.saveIncomingMessage(
                    chatId = from, senderId = from, content = messageContent.text,
                    timestamp = timestamp, messageId = messageId, messageType = messageType,
                    attachments = attachments
                )
            } catch (e: Exception) {
                Log.d(TAG, "Duplicate message, skip: $messageId")
                return
            }

            // Скачивание медиа
            attachments?.forEach { attachment ->
                val fileId = attachment.fileId
                if (!downloadingFiles.add(fileId)) return@forEach
                serviceScope.launch {
                    try {
                        val localPath = messageManager.downloadAndDecryptMedia(
                            context = this@MessageReceiverService, fileId = fileId,
                            encryptedKeyBase64 = attachment.encryptedKey, mediaType = attachment.mediaType ?: "image/jpeg",
                            fileName = attachment.fileName ?: "file", messageId = messageId,
                            expectedFileSize = attachment.fileSize ?: 0L,
                            onProgress = { progress ->
                                serviceScope.launch {
                                    try {
                                        messageManager.updateAttachmentDownloadProgress(messageId, fileId, progress)
                                    } catch (_: Exception) {}
                                }
                            }
                        )
                        if (localPath != null) {
                            messageManager.updateAttachmentLocalPath(messageId, fileId, localPath)
                            NetworkClient.apiService.deleteMedia(fileId)
                        }
                    } finally {
                        downloadingFiles.remove(fileId)
                    }
                }
            }

            SocketManager.sendDeliveryReceipt(from, messageId)

            // Уведомление
            if (ChatActivity.currentOpenChatId != from) {
                val text = when {
                    messageContent.text.isNotEmpty() -> messageContent.text
                    messageType == "audio" -> "🎙️ Голосовое сообщение"
                    messageType == "video" -> "🎥 Видео"
                    messageType == "image" -> "📷 Фото"
                    else -> "Новое сообщение"
                }
                val contact = messageManager.getContactById(from)
                showNewMessageNotification(messageId, contact, text, from)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to process message", e)
        }
    }

    private suspend fun handleGroupMessage(groupId: String, from: String, fromDeviceId: String, payload: EncryptedPayload, messageId: String, timestamp: Long) {
        try {
            val messageContent = decryptLibSodium(payload.data, from, fromDeviceId)
            val attachments = messageContent.attachments

            val messageType = when {
                attachments?.any { it.mediaType.startsWith("audio") } == true -> "audio"
                attachments?.any { it.mediaType == "image/gif" } == true -> "gif"
                attachments?.any { it.mediaType.startsWith("video") } == true -> "video"
                !attachments.isNullOrEmpty() -> "image"
                else -> "text"
            }

            try {
                messageManager.saveIncomingMessage(
                    chatId = groupId, senderId = from, content = messageContent.text,
                    timestamp = timestamp, messageId = messageId, messageType = messageType,
                    attachments = attachments,
                    senderName = resolveSenderName(from)
                )
            } catch (e: Exception) {
                Log.d(TAG, "Duplicate group message, skip: $messageId")
                return
            }

            // Медиа — аналогично личным
            attachments?.forEach { attachment ->
                // ... (тот же код скачивания)
            }

            // Уведомление
            if (ChatActivity.currentOpenChatId != groupId) {
                val sender = messageManager.getContactById(from)
                val senderName = (sender as? ru.insolent.castoms.ig.database.ContactEntity)?.displayName ?: "Участник"
                val group = messageManager.getContactById(groupId)
                val groupName = (group as? ru.insolent.castoms.ig.database.ContactEntity)?.displayName ?: "Группа"
                val text = "$senderName: ${messageContent.text}"
                showNewMessageNotification(messageId, group, text, groupId)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to process group message", e)
        }
    }

    private suspend fun handleSystemMessage(groupId: String, messageId: String, text: String, timestamp: Long) {
        try {
            messageManager.saveIncomingMessage(
                chatId = groupId, senderId = "system", content = text,
                timestamp = timestamp, messageId = messageId,
                messageType = "system", attachments = null
            )
        } catch (e: Exception) {
            Log.d(TAG, "Duplicate system message, skip")
        }
    }

    private suspend fun resolveSenderName(userId: String): String? {
        val c = messageManager.getContactById(userId) as? ru.insolent.castoms.ig.database.ContactEntity
        return c?.displayName ?: c?.username
    }

    private fun syncAllChats() {
        if (myId.isEmpty()) return
        if (globalSyncJob?.isActive == true) return

        globalSyncJob = serviceScope.launch {
            try {
                val chatsResp = NetworkClient.apiService.getMyChats()
                if (!chatsResp.isSuccessful) return@launch

                val chatIds = chatsResp.body()!!.filter { it != myId }
                for (chatId in chatIds) {
                    try {
                        MessageSyncer.syncChat(
                            context = applicationContext,
                            cryptoManager = null, // libsodium не использует cryptoManager
                            messageManager = messageManager,
                            chatId = chatId,
                            myId = myId,
                            showNotification = true,
                            onNewMessage = { messageId, from, content, messageType ->
                                // Уведомления при догоне
                            },
                            downloadingFiles = downloadingFiles
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Sync failed for $chatId", e)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Global sync failed", e)
            }
        }
    }

    private fun showNewMessageNotification(messageId: String, contact: Any?, messageText: String, senderId: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, "Сообщения", NotificationManager.IMPORTANCE_HIGH)
            notificationManager.createNotificationChannel(channel)
        }

        val intent = Intent(this, ChatActivity::class.java).apply {
            putExtra("EXTRA_CONTACT_ID", senderId)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, messageId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val senderName = when (contact) {
            is ru.insolent.castoms.ig.database.ContactEntity -> contact.displayName ?: contact.username ?: "Собеседник"
            else -> "Новое сообщение"
        }

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(senderName)
            .setContentText(messageText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(messageId.hashCode(), notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        SocketManager.onMessageReceived = null
        SocketManager.onMessageDelivered = null
        SocketManager.onMessageRead = null
        SocketManager.onMessageAction = null
        SocketManager.onConnected = null
        SocketManager.onGroupMessage = null
        SocketManager.onSystemMessage = null
    }
}
