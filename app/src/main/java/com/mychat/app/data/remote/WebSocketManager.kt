package com.mychat.app.data.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.mychat.app.model.ChatListItem
import com.mychat.app.model.ChatMessage
import com.mychat.app.model.CommunityItem
import com.mychat.app.model.MediaAttachment
import com.mychat.app.model.Reaction
import com.mychat.app.model.StatusItem
import com.mychat.app.model.User
import com.mychat.app.model.UserSettings
import com.mychat.app.model.WsMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.*
import java.util.concurrent.TimeUnit

data class TypingEvent(val fromUserId: String, val isTyping: Boolean)
data class PresenceEvent(val userId: String, val isOnline: Boolean, val lastSeen: String?)
data class ReceiptEvent(val messageId: String, val deliveredAt: String?, val readAt: String?)
data class ChatListEvent(val chats: List<ChatListItem>)
data class SettingsEvent(val settings: UserSettings)
data class EditEvent(val messageId: String, val body: String, val editedAt: String?)
data class DeleteEvent(val messageId: String)
data class IncomingMessageEvent(val message: ChatMessage, val requestId: String? = null)
data class HistoryEvent(
    val userId: String,
    val messages: List<ChatMessage>,
    val hasMore: Boolean,
    val beforeId: Long?,
    val afterId: Long?,
    val requestId: String? = null
)
data class ReactionEvent(val messageId: String, val reactions: List<Reaction>)
data class PinEvent(val messageId: String, val pinnedAt: String?)
data class ProfileEvent(val user: User, val isSelf: Boolean, val dpForbidden: Boolean = false)
data class StatusListEvent(val statuses: List<StatusItem>)
data class ConversationClearedEvent(val userId: String)
data class BlockEvent(val userId: String, val blocked: Boolean)
data class WsErrorEvent(val requestId: String?, val error: String)
data class CommunityListEvent(val communities: List<CommunityItem>, val isDiscover: Boolean)
data class BlockedListEvent(val users: List<User>)

class WebSocketManager {

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    private var lastUrl: String? = null
    private var lastToken: String? = null
    @Volatile
    private var isAppVisible: Boolean = true

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _syncReadyEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val syncReadyEvents: SharedFlow<String> = _syncReadyEvents.asSharedFlow()

    private val _incomingMessages = MutableSharedFlow<IncomingMessageEvent>(extraBufferCapacity = 64)
    val incomingMessages: SharedFlow<IncomingMessageEvent> = _incomingMessages.asSharedFlow()

    private val _historyEvents = MutableSharedFlow<HistoryEvent>(extraBufferCapacity = 16)
    val historyEvents: SharedFlow<HistoryEvent> = _historyEvents.asSharedFlow()

    private val _typingEvents = MutableSharedFlow<TypingEvent>(extraBufferCapacity = 32)
    val typingEvents: SharedFlow<TypingEvent> = _typingEvents.asSharedFlow()

    private val _presenceEvents = MutableSharedFlow<PresenceEvent>(extraBufferCapacity = 32)
    val presenceEvents: SharedFlow<PresenceEvent> = _presenceEvents.asSharedFlow()

    private val _receiptEvents = MutableSharedFlow<ReceiptEvent>(extraBufferCapacity = 32)
    val receiptEvents: SharedFlow<ReceiptEvent> = _receiptEvents.asSharedFlow()

    private val _chatListEvents = MutableSharedFlow<ChatListEvent>(extraBufferCapacity = 8)
    val chatListEvents: SharedFlow<ChatListEvent> = _chatListEvents.asSharedFlow()

    private val _settingsEvents = MutableSharedFlow<SettingsEvent>(extraBufferCapacity = 4)
    val settingsEvents: SharedFlow<SettingsEvent> = _settingsEvents.asSharedFlow()

    private val _editEvents = MutableSharedFlow<EditEvent>(extraBufferCapacity = 32)
    val editEvents: SharedFlow<EditEvent> = _editEvents.asSharedFlow()

    private val _deleteEvents = MutableSharedFlow<DeleteEvent>(extraBufferCapacity = 32)
    val deleteEvents: SharedFlow<DeleteEvent> = _deleteEvents.asSharedFlow()

    private val _reactionEvents = MutableSharedFlow<ReactionEvent>(extraBufferCapacity = 32)
    val reactionEvents: SharedFlow<ReactionEvent> = _reactionEvents.asSharedFlow()

    private val _pinEvents = MutableSharedFlow<PinEvent>(extraBufferCapacity = 16)
    val pinEvents: SharedFlow<PinEvent> = _pinEvents.asSharedFlow()

    private val _profileEvents = MutableSharedFlow<ProfileEvent>(extraBufferCapacity = 16)
    val profileEvents: SharedFlow<ProfileEvent> = _profileEvents.asSharedFlow()

    private val _statusEvents = MutableSharedFlow<StatusListEvent>(extraBufferCapacity = 8)
    val statusEvents: SharedFlow<StatusListEvent> = _statusEvents.asSharedFlow()

    private val _clearedEvents = MutableSharedFlow<ConversationClearedEvent>(extraBufferCapacity = 8)
    val clearedEvents: SharedFlow<ConversationClearedEvent> = _clearedEvents.asSharedFlow()

    private val _blockEvents = MutableSharedFlow<BlockEvent>(extraBufferCapacity = 8)
    val blockEvents: SharedFlow<BlockEvent> = _blockEvents.asSharedFlow()

    private val _errorEvents = MutableSharedFlow<WsErrorEvent>(extraBufferCapacity = 16)
    val errorEvents: SharedFlow<WsErrorEvent> = _errorEvents.asSharedFlow()

    private val _communityEvents = MutableSharedFlow<CommunityListEvent>(extraBufferCapacity = 8)
    val communityEvents: SharedFlow<CommunityListEvent> = _communityEvents.asSharedFlow()

    private val _blockedListEvents = MutableSharedFlow<BlockedListEvent>(extraBufferCapacity = 8)
    val blockedListEvents: SharedFlow<BlockedListEvent> = _blockedListEvents.asSharedFlow()

    var onUrlRefreshNeeded: (suspend () -> String?)? = null

    fun connect(baseUrl: String, token: String) {
        lastUrl = baseUrl
        lastToken = token
        disconnectInternal(clearCredentials = false)

        val cleanBase = baseUrl.trimEnd('/')
        val wsUrl = if (cleanBase.startsWith("https://")) {
            cleanBase.replace("https://", "wss://")
        } else {
            cleanBase.replace("http://", "ws://")
        } + "/ws"

        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .header("X-Access-Token", token)
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _isConnected.value = true
                startHeartbeat()
                webSocket.send(gson.toJson(mapOf("type" to "app:visibility", "visible" to isAppVisible)))
                webSocket.send(gson.toJson(mapOf("type" to "sync")))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val jsonObj = gson.fromJson(text, JsonObject::class.java) ?: return
                    val type = jsonObj.get("type")?.asString ?: ""

                    when (type) {
                        "ready" -> {
                            _isConnected.value = true
                            scope.launch { _syncReadyEvents.emit("ready") }
                        }
                        "pong" -> {
                            _isConnected.value = true
                        }
                        "sync:required" -> {
                            _isConnected.value = true
                            webSocket.send(gson.toJson(mapOf("type" to "sync")))
                            scope.launch { _syncReadyEvents.emit("sync:required") }
                        }
                        "chat:list" -> {
                            val wsMsg = gson.fromJson(text, WsMessage::class.java)
                            val chats = wsMsg.chats ?: emptyList()
                            scope.launch { _chatListEvents.emit(ChatListEvent(chats)) }
                        }
                        "settings" -> {
                            val wsMsg = gson.fromJson(text, WsMessage::class.java)
                            wsMsg.settings?.let { s ->
                                scope.launch { _settingsEvents.emit(SettingsEvent(s)) }
                            }
                        }
                        "history" -> {
                            val uid = jsonObj.get("user_id")?.let { if (!it.isJsonNull) it.asString else "" } ?: ""
                            val hasMore = jsonObj.get("has_more")?.asBoolean ?: false
                            val beforeId = jsonObj.get("before_id")?.let { if (!it.isJsonNull) it.asLong else null }
                            val afterId = jsonObj.get("after_id")?.let { if (!it.isJsonNull) it.asLong else null }
                            val reqId = jsonObj.get("request_id")?.let { if (!it.isJsonNull) it.asString else null }
                            val arr = jsonObj.getAsJsonArray("messages")
                            val msgs = if (arr != null) {
                                arr.mapNotNull { el ->
                                    if (el.isJsonObject) parseMessageObject(el.asJsonObject) else null
                                }
                            } else emptyList()
                            if (uid.isNotBlank()) {
                                scope.launch {
                                    _historyEvents.emit(HistoryEvent(uid, msgs, hasMore, beforeId, afterId, reqId))
                                }
                            }
                        }
                        "chat_message", "message" -> {
                            val msgObj = if (jsonObj.has("message") && jsonObj.get("message").isJsonObject) {
                                jsonObj.getAsJsonObject("message")
                            } else jsonObj
                            val reqId = jsonObj.get("request_id")?.let { if (!it.isJsonNull) it.asString else null }
                            parseMessageObject(msgObj)?.let { msg ->
                                scope.launch { _incomingMessages.emit(IncomingMessageEvent(msg, reqId)) }
                            }
                        }
                        "delivered", "read" -> {
                            val msgId = jsonObj.get("message_id")?.let { if (!it.isJsonNull) it.asString else "" } ?: ""
                            val delAt = jsonObj.get("delivered_at")?.let { if (!it.isJsonNull) it.asString else null }
                            val readAt = jsonObj.get("read_at")?.let { if (!it.isJsonNull) it.asString else null }
                            if (msgId.isNotBlank()) {
                                scope.launch { _receiptEvents.emit(ReceiptEvent(msgId, delAt, readAt)) }
                            }
                        }
                        "message:edited" -> {
                            val msgId = jsonObj.get("message_id")?.asString ?: ""
                            val body = jsonObj.get("body")?.asString ?: ""
                            val editedAt = jsonObj.get("edited_at")?.let { if (!it.isJsonNull) it.asString else null }
                            if (msgId.isNotBlank()) {
                                scope.launch { _editEvents.emit(EditEvent(msgId, body, editedAt)) }
                            }
                        }
                        "message:deleted" -> {
                            val msgId = jsonObj.get("message_id")?.asString ?: ""
                            if (msgId.isNotBlank()) {
                                scope.launch { _deleteEvents.emit(DeleteEvent(msgId)) }
                            }
                        }
                        "message:pinned", "message:pin:done" -> {
                            val msgId = jsonObj.get("message_id")?.asString ?: ""
                            val pinnedAt = jsonObj.get("pinned_at")?.let { if (!it.isJsonNull) it.asString else null }
                            if (msgId.isNotBlank()) {
                                scope.launch { _pinEvents.emit(PinEvent(msgId, pinnedAt)) }
                            }
                        }
                        "reaction:update", "reaction:done" -> {
                            val msgId = jsonObj.get("message_id")?.asString ?: ""
                            val arr = jsonObj.getAsJsonArray("reactions")
                            val list = if (arr != null) {
                                arr.mapNotNull { runCatching { gson.fromJson(it, Reaction::class.java) }.getOrNull() }
                            } else emptyList()
                            if (msgId.isNotBlank()) {
                                scope.launch { _reactionEvents.emit(ReactionEvent(msgId, list)) }
                            }
                        }
                        "typing" -> {
                            val from = jsonObj.get("from")?.asString ?: ""
                            val active = jsonObj.get("active")?.asBoolean ?: false
                            if (from.isNotBlank()) {
                                scope.launch { _typingEvents.emit(TypingEvent(from, active)) }
                            }
                        }
                        "presence" -> {
                            val uid = jsonObj.get("user_id")?.asString ?: ""
                            val online = jsonObj.get("online")?.asBoolean ?: false
                            val lastSeen = jsonObj.get("last_seen")?.let { if (!it.isJsonNull) it.asString else null }
                            if (uid.isNotBlank()) {
                                scope.launch { _presenceEvents.emit(PresenceEvent(uid, online, lastSeen)) }
                            }
                        }
                        "profile", "profile:update" -> {
                            val uObj = jsonObj.get("user")
                            if (uObj != null && uObj.isJsonObject) {
                                val user = gson.fromJson(uObj, User::class.java)
                                val dpForbidden = uObj.asJsonObject.get("dp_forbidden")?.asBoolean ?: false
                                scope.launch { _profileEvents.emit(ProfileEvent(user, type == "profile", dpForbidden)) }
                            }
                        }
                        "status:list", "status:update", "status:done" -> {
                            val arr = jsonObj.getAsJsonArray("statuses")
                            val list = if (arr != null) {
                                arr.mapNotNull { runCatching { gson.fromJson(it, StatusItem::class.java) }.getOrNull() }
                            } else emptyList()
                            scope.launch { _statusEvents.emit(StatusListEvent(list)) }
                        }
                        "conversation:cleared" -> {
                            val uid = jsonObj.get("user_id")?.asString ?: ""
                            if (uid.isNotBlank()) {
                                scope.launch { _clearedEvents.emit(ConversationClearedEvent(uid)) }
                            }
                        }
                        "block" -> {
                            val uid = jsonObj.get("user_id")?.asString ?: ""
                            val blocked = jsonObj.get("blocked")?.asBoolean ?: false
                            if (uid.isNotBlank()) {
                                scope.launch { _blockEvents.emit(BlockEvent(uid, blocked)) }
                            }
                        }
                        "blocked:list" -> {
                            val arr = jsonObj.getAsJsonArray("users")
                            val list = if (arr != null) {
                                arr.mapNotNull { runCatching { gson.fromJson(it, User::class.java) }.getOrNull() }
                            } else emptyList()
                            scope.launch { _blockedListEvents.emit(BlockedListEvent(list)) }
                        }
                        "community:discover", "community:list" -> {
                            val arr = jsonObj.getAsJsonArray("communities")
                            val list = if (arr != null) {
                                arr.mapNotNull { runCatching { gson.fromJson(it, CommunityItem::class.java) }.getOrNull() }
                            } else emptyList()
                            scope.launch { _communityEvents.emit(CommunityListEvent(list, type == "community:discover")) }
                        }
                        "community:done" -> {
                            requestCommunities()
                        }
                        "error" -> {
                            val reqId = jsonObj.get("request_id")?.let { if (!it.isJsonNull) it.asString else null }
                            val err = jsonObj.get("error")?.let { if (!it.isJsonNull) it.asString else "Realtime error" } ?: "Realtime error"
                            scope.launch { _errorEvents.emit(WsErrorEvent(reqId, err)) }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                _isConnected.value = false
                stopHeartbeat()
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _isConnected.value = false
                stopHeartbeat()
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _isConnected.value = false
                stopHeartbeat()
                scheduleReconnect()
            }
        })
    }

    private fun parseMessageObject(msgObj: JsonObject): ChatMessage? {
        val sender = msgObj.get("sender_id")?.let { if (!it.isJsonNull) it.asString else null }
            ?: msgObj.get("senderId")?.let { if (!it.isJsonNull) it.asString else null } ?: ""
        val receiver = msgObj.get("receiver_id")?.let { if (!it.isJsonNull) it.asString else null }
            ?: msgObj.get("receiverId")?.let { if (!it.isJsonNull) it.asString else null } ?: ""
        val body = msgObj.get("body")?.let { if (!it.isJsonNull) it.asString else null }
            ?: msgObj.get("text")?.let { if (!it.isJsonNull) it.asString else null }
            ?: msgObj.get("content")?.let { if (!it.isJsonNull) it.asString else null } ?: ""
        val msgId = msgObj.get("id")?.let { if (!it.isJsonNull) it.asString else null } ?: System.currentTimeMillis().toString()
        val deliveredAt = msgObj.get("delivered_at")?.let { if (!it.isJsonNull) it.asString else null }
        val readAt = msgObj.get("read_at")?.let { if (!it.isJsonNull) it.asString else null }
        val createdAt = msgObj.get("created_at")?.let { if (!it.isJsonNull) it.asString else null }
        val senderName = msgObj.get("sender_name")?.let { if (!it.isJsonNull) it.asString else null }
        val replyToId = msgObj.get("reply_to_id")?.let { if (!it.isJsonNull) it.asLong else null }
        val replySenderName = msgObj.get("reply_sender_name")?.let { if (!it.isJsonNull) it.asString else null }
        val replyBody = msgObj.get("reply_body")?.let { if (!it.isJsonNull) it.asString else null }
        val editedAt = msgObj.get("edited_at")?.let { if (!it.isJsonNull) it.asString else null }
        val forwardedFromId = msgObj.get("forwarded_from_id")?.let { if (!it.isJsonNull) it.asLong else null }
        val pinnedAt = msgObj.get("pinned_at")?.let { if (!it.isJsonNull) it.asString else null }

        // Parse media
        var media: MediaAttachment? = null
        if (msgObj.has("media") && msgObj.get("media").isJsonObject) {
            try {
                media = gson.fromJson(msgObj.getAsJsonObject("media"), MediaAttachment::class.java)
            } catch (_: Exception) {}
        }

        // Parse reactions
        var reactions = emptyList<Reaction>()
        if (msgObj.has("reactions") && msgObj.get("reactions").isJsonArray) {
            try {
                val arr = msgObj.getAsJsonArray("reactions")
                reactions = arr.map { gson.fromJson(it, Reaction::class.java) }
            } catch (_: Exception) {}
        }

        if (body.isNotBlank() || media != null) {
            return ChatMessage(
                id = msgId,
                senderId = sender,
                receiverId = receiver,
                senderName = senderName,
                text = body,
                createdAt = createdAt,
                editedAt = editedAt,
                deliveredAt = deliveredAt,
                readAt = readAt,
                replyToId = replyToId,
                replySenderName = replySenderName,
                replyBody = replyBody,
                forwardedFromId = forwardedFromId,
                pinnedAt = pinnedAt,
                media = media,
                reactions = reactions,
                sendStatus = "sent"
            )
        }
        return null
    }

    fun sendMessage(
        receiverId: String,
        text: String,
        replyToId: Long? = null,
        mediaId: String? = null,
        requestId: String = "msg_${System.currentTimeMillis()}"
    ): Boolean {
        if (!_isConnected.value || webSocket == null) return false
        val payload = mutableMapOf<String, Any>(
            "type" to "message",
            "receiver_id" to (receiverId.toLongOrNull() ?: receiverId),
            "body" to text,
            "request_id" to requestId
        )
        if (replyToId != null) payload["reply_to_id"] = replyToId
        if (mediaId != null) payload["media_id"] = mediaId
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun requestHistory(
        userId: String,
        beforeId: Long? = null,
        afterId: Long? = null,
        limit: Int = 40,
        requestId: String = "hist_${System.currentTimeMillis()}"
    ): Boolean {
        if (!_isConnected.value || webSocket == null) return false
        val payload = mutableMapOf<String, Any>(
            "type" to "history",
            "user_id" to (userId.toLongOrNull() ?: userId),
            "limit" to limit,
            "request_id" to requestId
        )
        if (beforeId != null) payload["before_id"] = beforeId
        if (afterId != null) payload["after_id"] = afterId
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun markChatRead(userId: String): Boolean {
        val payload = mapOf(
            "type" to "chat:mark-read",
            "user_id" to (userId.toLongOrNull() ?: userId)
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun subscribePresence(userId: String): Boolean {
        val payload = mapOf(
            "type" to "presence:subscribe",
            "user_ids" to listOf(userId.toLongOrNull() ?: userId)
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendTyping(receiverId: String, isTyping: Boolean): Boolean {
        val payload = mapOf(
            "type" to "typing",
            "to" to (receiverId.toLongOrNull() ?: receiverId),
            "active" to isTyping
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendVisibility(visible: Boolean): Boolean {
        isAppVisible = visible
        val payload = mapOf("type" to "app:visibility", "visible" to visible)
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun isVisible(): Boolean = isAppVisible

    fun sendEdit(messageId: String, newText: String): Boolean {
        val payload = mapOf(
            "type" to "message:edit",
            "message_id" to (messageId.toLongOrNull() ?: messageId),
            "body" to newText
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendDelete(messageId: String, deleteForAll: Boolean): Boolean {
        val payload = mapOf(
            "type" to "message:delete",
            "message_id" to (messageId.toLongOrNull() ?: messageId),
            "scope" to (if (deleteForAll) "everyone" else "me"),
            "for_all" to deleteForAll
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendDeliveredAck(messageId: String): Boolean {
        val payload = mapOf(
            "type" to "delivered",
            "message_id" to (messageId.toLongOrNull() ?: messageId)
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendClearChat(userId: String): Boolean {
        val payload = mapOf(
            "type" to "clear-chat",
            "user_id" to (userId.toLongOrNull() ?: userId)
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendPin(messageId: String, pinned: Boolean): Boolean {
        val payload = mapOf(
            "type" to "message:pin",
            "message_id" to (messageId.toLongOrNull() ?: messageId),
            "pinned" to pinned
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendMuteChat(userId: String, durationHours: Int): Boolean {
        val payload = mapOf(
            "type" to "chat:mute",
            "user_id" to (userId.toLongOrNull() ?: userId),
            "duration_hours" to durationHours
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendForward(messageId: String, receiverIds: List<String>): Boolean {
        val ids = receiverIds.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return false
        val payload = mapOf(
            "type" to "message:forward",
            "message_id" to (messageId.toLongOrNull() ?: messageId),
            "receiver_ids" to ids
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun sendReaction(messageId: String, emoji: String): Boolean {
        val payload = mapOf(
            "type" to "reaction:set",
            "message_id" to (messageId.toLongOrNull() ?: messageId),
            "emoji" to emoji
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun requestBlockedList(): Boolean {
        return webSocket?.send(gson.toJson(mapOf("type" to "blocked:list"))) ?: false
    }

    fun requestCommunities(): Boolean {
        val ok1 = webSocket?.send(gson.toJson(mapOf("type" to "community:list"))) ?: false
        val ok2 = webSocket?.send(gson.toJson(mapOf("type" to "community:discover"))) ?: false
        return ok1 || ok2
    }

    fun createCommunity(name: String, description: String): Boolean {
        val payload = mapOf(
            "type" to "community:create",
            "name" to name,
            "description" to description
        )
        return webSocket?.send(gson.toJson(payload)) ?: false
    }

    fun joinCommunity(communityId: Long): Boolean {
        return webSocket?.send(gson.toJson(mapOf("type" to "community:join", "community_id" to communityId))) ?: false
    }

    fun leaveCommunity(communityId: Long): Boolean {
        return webSocket?.send(gson.toJson(mapOf("type" to "community:leave", "community_id" to communityId))) ?: false
    }

    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(8000)
                if (_isConnected.value && webSocket != null) {
                    webSocket?.send(
                        gson.toJson(
                            mapOf(
                                "type" to "app:heartbeat",
                                "visible" to isAppVisible,
                                "ts" to System.currentTimeMillis()
                            )
                        )
                    )
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun scheduleReconnect() {
        val token = lastToken ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var delayMs = 2500L
            while (!_isConnected.value && isActive && !lastToken.isNullOrBlank()) {
                delay(delayMs)
                if (_isConnected.value) break
                val freshUrl = try { onUrlRefreshNeeded?.invoke() } catch (_: Exception) { null } ?: lastUrl
                if (!freshUrl.isNullOrBlank()) {
                    connect(freshUrl, token)
                }
                delayMs = (delayMs * 1.5).toLong().coerceAtMost(15000L)
            }
        }
    }

    private fun disconnectInternal(clearCredentials: Boolean = false) {
        stopHeartbeat()
        reconnectJob?.cancel()
        reconnectJob = null
        try { webSocket?.close(1000, "Disconnect") } catch (_: Exception) {}
        webSocket = null
        _isConnected.value = false
        if (clearCredentials) {
            lastUrl = null
            lastToken = null
        }
    }

    fun disconnect() = disconnectInternal(clearCredentials = true)
}
