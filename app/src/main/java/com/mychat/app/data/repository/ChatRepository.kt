package com.mychat.app.data.repository

import com.mychat.app.data.local.TokenManager
import com.mychat.app.data.remote.ApiService
import com.mychat.app.data.remote.GitHubBackendUrlService
import com.mychat.app.data.remote.PresenceEvent
import com.mychat.app.data.remote.WebSocketManager
import com.mychat.app.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.util.concurrent.TimeUnit

class ChatRepository(private val tokenManager: TokenManager) {

    companion object {
        const val GITHUB_OWNER = "RaunakPratap"
        const val GITHUB_REPO = "chat.app"
        const val GITHUB_BRANCH = "main"
        const val GITHUB_BACKEND_URL_RAW =
            "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/backend-url.txt"
    }

    val webSocketManager = WebSocketManager()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var currentBaseUrl: String = "http://10.0.2.2:8000/"
    private var apiService: ApiService? = null

    // --- State flows ---
    private val _messagesState = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val messagesState: StateFlow<Map<String, List<ChatMessage>>> = _messagesState.asStateFlow()

    private val _presenceState = MutableStateFlow<Map<String, PresenceEvent>>(emptyMap())
    val presenceState: StateFlow<Map<String, PresenceEvent>> = _presenceState.asStateFlow()

    private val _typingState = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val typingState: StateFlow<Map<String, Boolean>> = _typingState.asStateFlow()

    private val _chatListState = MutableStateFlow<List<ChatListItem>>(emptyList())
    val chatListState: StateFlow<List<ChatListItem>> = _chatListState.asStateFlow()

    private val _settingsState = MutableStateFlow<UserSettings>(UserSettings())
    val settingsState: StateFlow<UserSettings> = _settingsState.asStateFlow()

    private val _statusList = MutableStateFlow<List<StatusItem>>(emptyList())
    val statusList: StateFlow<List<StatusItem>> = _statusList.asStateFlow()

    private val _myUser = MutableStateFlow<User?>(null)
    val myUser: StateFlow<User?> = _myUser.asStateFlow()

    private val _hasMoreState = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val hasMoreState: StateFlow<Map<String, Boolean>> = _hasMoreState.asStateFlow()

    private val _userProfiles = MutableStateFlow<Map<String, User>>(emptyMap())
    val userProfiles: StateFlow<Map<String, User>> = _userProfiles.asStateFlow()

    private val _myCommunities = MutableStateFlow<List<CommunityItem>>(emptyList())
    val myCommunities: StateFlow<List<CommunityItem>> = _myCommunities.asStateFlow()

    private val _discoverCommunities = MutableStateFlow<List<CommunityItem>>(emptyList())
    val discoverCommunities: StateFlow<List<CommunityItem>> = _discoverCommunities.asStateFlow()

    private val _blockedUsers = MutableStateFlow<List<User>>(emptyList())
    val blockedUsers: StateFlow<List<User>> = _blockedUsers.asStateFlow()

    private val gson = com.google.gson.Gson()

    @Volatile
    private var activeChatUserId: String? = null

    fun setActiveChat(userId: String?) {
        activeChatUserId = userId
    }

    fun getCurrentBaseUrl(): String = currentBaseUrl

    suspend fun getAuthToken(): String? = tokenManager.tokenFlow.firstOrNull()

    fun resolveMediaUrl(raw: String?): String? {
        val v = raw?.trim()
        if (v.isNullOrBlank()) return null
        if (v.startsWith("http://", ignoreCase = true) ||
            v.startsWith("https://", ignoreCase = true) ||
            v.startsWith("data:", ignoreCase = true)
        ) return v
        val base = currentBaseUrl.trimEnd('/')
        return if (v.startsWith("/")) "$base$v" else "$base/$v"
    }

    private fun normalizeUser(u: User): User = u.copy(dp = resolveMediaUrl(u.dp))

    private fun normalizeChatItem(c: ChatListItem): ChatListItem = c.copy(dp = resolveMediaUrl(c.dp))

    private fun normalizeMessage(m: ChatMessage): ChatMessage {
        val normMedia = m.media?.let { it.copy(url = resolveMediaUrl(it.url) ?: it.url) }
        return m.copy(media = normMedia, mediaUrl = resolveMediaUrl(m.mediaUrl))
    }

    private fun normalizeStatus(s: StatusItem): StatusItem {
        val normMedia = s.media?.let { it.copy(url = resolveMediaUrl(it.url) ?: it.url) }
        val normViewers = s.viewers.map { it.copy(dp = resolveMediaUrl(it.dp)) }
        return s.copy(dp = resolveMediaUrl(s.dp), media = normMedia, viewers = normViewers)
    }

    private suspend fun persistCachedSettings(s: UserSettings) {
        try {
            tokenManager.saveCachedSettingsJson(gson.toJson(s))
        } catch (_: Exception) {}
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", "MyChat-Android/1.0")
                .build()
            chain.proceed(req)
        }
        .build()

    init {
        scope.launch {
            try {
                val cachedJson = tokenManager.cachedSettingsJsonFlow.firstOrNull()
                if (!cachedJson.isNullOrBlank()) {
                    gson.fromJson(cachedJson, UserSettings::class.java)?.let {
                        _settingsState.value = it
                    }
                }
            } catch (_: Exception) {}
        }

        webSocketManager.onUrlRefreshNeeded = {
            resolveBaseUrl()
        }

        // Active background sync: checks GitHub for tunnel/backend URL changes and auto-reconnects
        scope.launch {
            while (isActive) {
                delay(10000)
                try {
                    checkAndApplyBackendUrlUpdate()
                } catch (_: Exception) {}
            }
        }

        scope.launch {
            webSocketManager.syncReadyEvents.collect {
                fetchChats()
                val activeId = activeChatUserId
                if (!activeId.isNullOrBlank()) {
                    val lastConfirmedId = _messagesState.value[activeId]
                        ?.lastOrNull { !it.id.startsWith("pending_") && it.id.toLongOrNull() != null }
                        ?.id?.toLongOrNull()
                    if (lastConfirmedId != null) {
                        webSocketManager.requestHistory(activeId, afterId = lastConfirmedId, limit = 100)
                    } else {
                        webSocketManager.requestHistory(activeId, limit = 40)
                    }
                    webSocketManager.subscribePresence(activeId)
                    if (webSocketManager.isVisible()) {
                        webSocketManager.markChatRead(activeId)
                    }
                }
            }
        }

        scope.launch {
            webSocketManager.historyEvents.collect { evt ->
                val myId = tokenManager.userIdFlow.firstOrNull() ?: ""
                val processed = evt.messages.map { m ->
                    normalizeMessage(m).copy(
                        isMine = m.senderId == myId,
                        timestamp = parseIsoToMillis(m.createdAt) ?: m.timestamp,
                        sendStatus = "sent"
                    )
                }
                val current = _messagesState.value.toMutableMap()
                val existing = current[evt.userId] ?: emptyList()
                val pendingOnly = existing.filter { it.id.startsWith("pending_") }
                val mergedConfirmed = when {
                    evt.beforeId != null -> {
                        val confirmed = existing.filter { !it.id.startsWith("pending_") }
                        (processed + confirmed).distinctBy { it.id }
                    }
                    evt.afterId != null -> {
                        val confirmed = existing.filter { !it.id.startsWith("pending_") }
                        (confirmed + processed).distinctBy { it.id }
                    }
                    else -> processed
                }
                current[evt.userId] = (mergedConfirmed + pendingOnly).sortedBy { it.timestamp }
                _messagesState.value = current

                if (evt.afterId == null) {
                    val hm = _hasMoreState.value.toMutableMap()
                    hm[evt.userId] = evt.hasMore
                    _hasMoreState.value = hm
                }
            }
        }

        scope.launch {
            webSocketManager.incomingMessages.collect { evt ->
                val msg = evt.message
                val myId = tokenManager.userIdFlow.firstOrNull() ?: ""
                val isMine = msg.senderId == myId || msg.isMine
                val peerId = if (isMine) msg.receiverId else msg.senderId
                if (peerId.isNotBlank()) {
                    addMessageToState(
                        peerId,
                        normalizeMessage(msg).copy(
                            isMine = isMine,
                            timestamp = parseIsoToMillis(msg.createdAt) ?: msg.timestamp,
                            sendStatus = "sent",
                            clientRequestId = evt.requestId
                        )
                    )
                }
                // Instant delivery receipt ACK back to server
                if (!isMine && msg.id.isNotBlank() && !msg.id.startsWith("pending_")) {
                    webSocketManager.sendDeliveredAck(msg.id)
                }
            }
        }
        scope.launch {
            webSocketManager.errorEvents.collect { evt ->
                val reqId = evt.requestId ?: return@collect
                markPendingMessageFailed(reqId, evt.error)
            }
        }
        scope.launch {
            webSocketManager.presenceEvents.collect { evt ->
                val current = _presenceState.value.toMutableMap()
                current[evt.userId] = evt
                _presenceState.value = current
            }
        }
        scope.launch {
            webSocketManager.typingEvents.collect { evt ->
                val current = _typingState.value.toMutableMap()
                current[evt.fromUserId] = evt.isTyping
                _typingState.value = current
            }
        }
        scope.launch {
            webSocketManager.receiptEvents.collect { evt ->
                updateReceiptInState(evt.messageId, evt.deliveredAt, evt.readAt)
            }
        }
        scope.launch {
            webSocketManager.editEvents.collect { evt ->
                updateMessageEditInState(evt.messageId, evt.body, evt.editedAt)
            }
        }
        scope.launch {
            webSocketManager.deleteEvents.collect { evt ->
                removeMessageFromState(evt.messageId)
            }
        }
        scope.launch {
            webSocketManager.reactionEvents.collect { evt ->
                updateMessageReactionsInState(evt.messageId, evt.reactions)
            }
        }
        scope.launch {
            webSocketManager.pinEvents.collect { evt ->
                updateMessagePinInState(evt.messageId, evt.pinnedAt)
            }
        }
        scope.launch {
            webSocketManager.profileEvents.collect { evt ->
                val normUser = normalizeUser(evt.user)
                if (evt.isSelf) {
                    _myUser.value = normUser
                } else {
                    val profiles = _userProfiles.value.toMutableMap()
                    val u = if (evt.dpForbidden) normUser.copy(dp = null) else normUser
                    profiles[u.id] = u
                    _userProfiles.value = profiles
                    _chatListState.value = _chatListState.value.map { item ->
                        if (item.id == u.id) {
                            item.copy(
                                name = u.name ?: item.name,
                                dp = if (evt.dpForbidden) null else (u.dp ?: item.dp)
                            )
                        } else item
                    }
                }
            }
        }
        scope.launch {
            webSocketManager.statusEvents.collect { evt ->
                _statusList.value = evt.statuses.map { normalizeStatus(it) }
            }
        }
        scope.launch {
            webSocketManager.clearedEvents.collect { evt ->
                val msgs = _messagesState.value.toMutableMap()
                msgs.remove(evt.userId)
                _messagesState.value = msgs
                _chatListState.value = _chatListState.value.map { item ->
                    if (item.id == evt.userId) item.copy(lastMessage = null, lastMessageAt = null, unreadCount = 0)
                    else item
                }
            }
        }
        scope.launch {
            webSocketManager.blockEvents.collect { evt ->
                _chatListState.value = _chatListState.value.map { item ->
                    if (item.id == evt.userId) item.copy(blocked = evt.blocked) else item
                }
            }
        }
        scope.launch {
            webSocketManager.communityEvents.collect { evt ->
                if (evt.isDiscover) _discoverCommunities.value = evt.communities
                else _myCommunities.value = evt.communities
            }
        }
        scope.launch {
            webSocketManager.blockedListEvents.collect { evt ->
                _blockedUsers.value = evt.users.map { normalizeUser(it) }
            }
        }
        scope.launch {
            webSocketManager.chatListEvents.collect { evt ->
                val normChats = evt.chats.map { normalizeChatItem(it) }
                _chatListState.value = normChats
                val profiles = _userProfiles.value.toMutableMap()
                normChats.forEach { c ->
                    profiles[c.id] = User(
                        id = c.id,
                        phone = c.phone,
                        name = c.name,
                        dp = c.dp,
                        lastSeen = c.lastSeen,
                        isOnline = c.online
                    )
                }
                _userProfiles.value = profiles
            }
        }
        scope.launch {
            webSocketManager.settingsEvents.collect { evt ->
                _settingsState.value = evt.settings
                persistCachedSettings(evt.settings)
            }
        }
    }

    // ---- Backend URL Resolution ----
    suspend fun resolveBaseUrl(): String = withContext(Dispatchers.IO) {
        val fetchedUrl = fetchUrlFromGitHub()
        var targetUrl = if (!fetchedUrl.isNullOrBlank()) {
            fetchedUrl.trim()
        } else {
            val savedUrl = tokenManager.serverUrlFlow.firstOrNull()
            if (!savedUrl.isNullOrBlank()) savedUrl.trim() else "http://10.0.2.2:8000"
        }
        if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
            targetUrl = "https://$targetUrl"
        }
        val formatted = if (!targetUrl.endsWith("/")) "$targetUrl/" else targetUrl
        currentBaseUrl = formatted
        initApiService(formatted)
        try { tokenManager.saveServerUrl(formatted) } catch (_: Exception) {}
        formatted
    }

    private fun initApiService(baseUrl: String) {
        val retrofit = Retrofit.Builder()
            .baseUrl(baseUrl)
            .addConverterFactory(GsonConverterFactory.create())
            .client(okHttpClient)
            .build()
        apiService = retrofit.create(ApiService::class.java)
    }

    private suspend fun fetchUrlFromGitHub(): String? {
        val noCacheClient = okHttpClient.newBuilder()
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", "MyChat-Android/1.0")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()
                chain.proceed(req)
            }
            .build()

        // 1. Try GitHub REST API first (direct JSON, bypasses Fastly 5-minute CDN cache)
        try {
            val apiUrl = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/backend-url.txt?ts=${System.currentTimeMillis()}"
            val retrofit = Retrofit.Builder()
                .baseUrl("https://api.github.com/")
                .addConverterFactory(GsonConverterFactory.create())
                .client(noCacheClient)
                .build()
            val service = retrofit.create(GitHubBackendUrlService::class.java)
            val resp = service.fetchBackendUrlApi(apiUrl)
            if (resp.isSuccessful && resp.body()?.content != null) {
                val b64 = resp.body()!!.content!!.replace("\n", "").replace("\r", "").trim()
                val decoded = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)).trim()
                val clean = cleanTargetUrl(decoded)
                if (!clean.isNullOrBlank()) return clean
            }
        } catch (_: Exception) {}

        // 2. Fallback to raw.githubusercontent.com
        return try {
            val cacheBustingUrl = "$GITHUB_BACKEND_URL_RAW?ts=${System.currentTimeMillis()}"
            val retrofit = Retrofit.Builder()
                .baseUrl("https://raw.githubusercontent.com/")
                .addConverterFactory(ScalarsConverterFactory.create())
                .client(noCacheClient)
                .build()
            val service = retrofit.create(GitHubBackendUrlService::class.java)
            val rawResult = service.fetchBackendUrl(cacheBustingUrl).trim()
            cleanTargetUrl(rawResult)
        } catch (e: Exception) {
            null
        }
    }

    private fun cleanTargetUrl(raw: String): String? {
        val cleanUrl = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.contains("trycloudflare.com") || it.startsWith("http://") || it.startsWith("https://") }
            ?: raw.trim()
        return if (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) cleanUrl
        else if (cleanUrl.isNotBlank()) "https://$cleanUrl"
        else null
    }

    // ---- Auth ----
    suspend fun login(phone: String, password: String): AuthResponse = withContext(Dispatchers.IO) {
        resolveBaseUrl()
        try {
            val res = apiService?.login(AuthRequest(phone = phone, password = password))
            if (res != null && res.isSuccessful && res.body() != null) {
                val body = res.body()!!
                if (body.ok && body.token != null && body.user != null) {
                    tokenManager.saveSession(body.token, body.user.id, body.user.phone)
                    _myUser.value = normalizeUser(body.user)
                    webSocketManager.connect(currentBaseUrl, body.token)
                }
                body
            } else {
                val errorMsg = parseErrorMessage(res?.errorBody()?.string()) ?: "Login failed"
                AuthResponse(ok = false, error = errorMsg)
            }
        } catch (e: Exception) {
            AuthResponse(ok = false, error = e.localizedMessage ?: "Connection error")
        }
    }

    suspend fun register(phone: String, password: String, name: String): AuthResponse =
        withContext(Dispatchers.IO) {
            resolveBaseUrl()
            try {
                val res = apiService?.register(AuthRequest(phone = phone, password = password, name = name))
                if (res != null && res.isSuccessful && res.body() != null) {
                    val body = res.body()!!
                    if (body.ok && body.token != null && body.user != null) {
                        tokenManager.saveSession(body.token, body.user.id, body.user.phone)
                        _myUser.value = normalizeUser(body.user)
                        webSocketManager.connect(currentBaseUrl, body.token)
                    }
                    body
                } else {
                    val errorMsg = parseErrorMessage(res?.errorBody()?.string()) ?: "Registration failed"
                    AuthResponse(ok = false, error = errorMsg)
                }
            } catch (e: Exception) {
                AuthResponse(ok = false, error = e.localizedMessage ?: "Connection error")
            }
        }

    suspend fun forgotDevice(phone: String, token: String, newPass: String): GenericResponse =
        withContext(Dispatchers.IO) {
            resolveBaseUrl()
            try {
                val res = apiService?.forgotDevice(
                    ForgotDeviceRequest(phone = phone, deviceRecoveryToken = token, newPassword = newPass)
                )
                if (res != null && res.isSuccessful && res.body() != null) res.body()!!
                else GenericResponse(ok = false, error = "Password recovery failed")
            } catch (e: Exception) {
                GenericResponse(ok = false, error = e.localizedMessage ?: "Connection error")
            }
        }

    suspend fun logout() {
        try {
            val t = tokenManager.tokenFlow.firstOrNull()
            if (!t.isNullOrBlank()) {
                apiService?.logout("Bearer $t")
            }
        } catch (_: Exception) {}
        tokenManager.clearSession()
        webSocketManager.disconnect()
        _chatListState.value = emptyList()
        _messagesState.value = emptyMap()
        _myUser.value = null
        _settingsState.value = UserSettings()
    }

    // ---- Me ----
    suspend fun fetchMe(): User? = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext null
        try {
            val res = apiService?.getMe("Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.user?.let { normalizeUser(it) }?.also { _myUser.value = it }
            } else null
        } catch (_: Exception) { null }
    }

    // ---- Chat List ----
    suspend fun fetchChats(): List<ChatListItem> = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext emptyList()
        try {
            val res = apiService?.getChats("Bearer $t")
            if (res?.isSuccessful == true) {
                val chats = (res.body()?.chats ?: emptyList()).map { normalizeChatItem(it) }
                _chatListState.value = chats
                val profiles = _userProfiles.value.toMutableMap()
                chats.forEach { c ->
                    profiles[c.id] = User(
                        id = c.id,
                        phone = c.phone,
                        name = c.name,
                        dp = c.dp,
                        lastSeen = c.lastSeen,
                        isOnline = c.online
                    )
                }
                _userProfiles.value = profiles
                chats
            } else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    // ---- Messages ----
    suspend fun fetchMessages(userId: String, before: Long? = null): List<ChatMessage> =
        withContext(Dispatchers.IO) {
            val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext emptyList()
            val myId = tokenManager.userIdFlow.firstOrNull() ?: ""
            try {
                val res = apiService?.getMessages(userId, before, 40, "Bearer $t")
                if (res?.isSuccessful == true) {
                    val body = res.body()
                    val msgs = body?.messages ?: emptyList()
                    val processed = msgs.map { m ->
                        normalizeMessage(m).copy(
                            isMine = m.senderId == myId,
                            timestamp = parseIsoToMillis(m.createdAt) ?: m.timestamp,
                            sendStatus = "sent"
                        )
                    }
                    val current = _messagesState.value.toMutableMap()
                    val existing = current[userId] ?: emptyList()
                    val pendingOnly = existing.filter { it.id.startsWith("pending_") }
                    val mergedConfirmed = if (before == null) {
                        processed
                    } else {
                        val confirmed = existing.filter { !it.id.startsWith("pending_") }
                        (processed + confirmed).distinctBy { it.id }
                    }
                    current[userId] = (mergedConfirmed + pendingOnly).sortedBy { it.timestamp }
                    _messagesState.value = current

                    val hm = _hasMoreState.value.toMutableMap()
                    hm[userId] = body?.hasMore ?: (msgs.size >= 40)
                    _hasMoreState.value = hm
                    processed
                } else {
                    webSocketManager.requestHistory(userId, beforeId = before, limit = 40)
                    emptyList()
                }
            } catch (_: Exception) {
                webSocketManager.requestHistory(userId, beforeId = before, limit = 40)
                emptyList()
            }
        }

    fun sendMessage(receiverId: String, text: String, myId: String, replyToId: Long? = null) {
        if (text.isBlank()) return
        val reqId = "req_${java.util.UUID.randomUUID()}"
        val wsSent = webSocketManager.sendMessage(receiverId, text, replyToId, requestId = reqId)
        val newMsg = ChatMessage(
            id = "pending_$reqId",
            senderId = myId,
            receiverId = receiverId,
            text = text,
            timestamp = System.currentTimeMillis(),
            isMine = true,
            replyToId = replyToId,
            sendStatus = if (wsSent) "sending" else "failed",
            clientRequestId = reqId,
            errorMessage = if (wsSent) null else "Offline — tap to retry"
        )
        addMessageToState(receiverId, newMsg)
        if (wsSent) {
            scheduleSendTimeout(reqId)
        }
    }

    fun retryMessage(chatUserId: String, messageId: String) {
        val current = _messagesState.value[chatUserId] ?: return
        val msg = current.firstOrNull { it.id == messageId } ?: return
        val reqId = msg.clientRequestId ?: "req_${java.util.UUID.randomUUID()}"
        val wsSent = webSocketManager.sendMessage(
            receiverId = chatUserId,
            text = msg.text,
            replyToId = msg.replyToId,
            mediaId = msg.media?.id,
            requestId = reqId
        )
        val updated = current.map {
            if (it.id == messageId) {
                it.copy(
                    sendStatus = if (wsSent) "sending" else "failed",
                    clientRequestId = reqId,
                    errorMessage = if (wsSent) null else "Offline — tap to retry"
                )
            } else it
        }
        val map = _messagesState.value.toMutableMap()
        map[chatUserId] = updated
        _messagesState.value = map
        if (wsSent) {
            scheduleSendTimeout(reqId)
        }
    }

    private fun scheduleSendTimeout(reqId: String) {
        scope.launch {
            delay(12000)
            val stillSending = _messagesState.value.values.flatten().any {
                it.clientRequestId == reqId && it.sendStatus == "sending"
            }
            if (stillSending) {
                markPendingMessageFailed(reqId, "Timed out — tap to retry")
            }
        }
    }

    fun markChatAsRead(targetUserId: String) {
        if (webSocketManager.isVisible()) {
            webSocketManager.markChatRead(targetUserId)
        }
        webSocketManager.subscribePresence(targetUserId)
    }

    fun sendTyping(receiverId: String, isTyping: Boolean) {
        if (isTyping && !_settingsState.value.typingIndicator) return
        webSocketManager.sendTyping(receiverId, isTyping)
    }

    // ---- Message Actions (Edit, Delete, React, Clear) ----
    suspend fun editMessage(chatUserId: String, messageId: String, newText: String): Boolean = withContext(Dispatchers.IO) {
        val current = _messagesState.value.toMutableMap()
        val list = current[chatUserId]?.map { msg ->
            if (msg.id == messageId) {
                val nowStr = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                msg.copy(text = newText, editedAt = nowStr)
            } else msg
        } ?: return@withContext false
        current[chatUserId] = list
        _messagesState.value = current
        webSocketManager.sendEdit(messageId, newText)
        true
    }

    suspend fun deleteMessage(chatUserId: String, messageId: String, deleteForAll: Boolean): Boolean = withContext(Dispatchers.IO) {
        val current = _messagesState.value.toMutableMap()
        if (deleteForAll) {
            val list = current[chatUserId]?.map { msg ->
                if (msg.id == messageId) msg.copy(text = "🗑️ This message was deleted", editedAt = "deleted")
                else msg
            } ?: return@withContext false
            current[chatUserId] = list
        } else {
            val list = current[chatUserId]?.filter { it.id != messageId } ?: return@withContext false
            current[chatUserId] = list
        }
        _messagesState.value = current
        webSocketManager.sendDelete(messageId, deleteForAll)
        true
    }

    suspend fun reactToMessage(messageId: String, emoji: String): Boolean = withContext(Dispatchers.IO) {
        if (webSocketManager.isConnected.value && webSocketManager.sendReaction(messageId, emoji)) {
            return@withContext true
        }
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.sendReaction(
                mapOf("message_id" to (messageId.toLongOrNull() ?: messageId), "emoji" to emoji),
                "Bearer $t"
            )
            res?.isSuccessful == true
        } catch (_: Exception) { false }
    }

    fun pinMessage(messageId: String, pinned: Boolean): Boolean {
        return webSocketManager.sendPin(messageId, pinned)
    }

    fun muteChat(userId: String, durationHours: Int): Boolean {
        return webSocketManager.sendMuteChat(userId, durationHours)
    }

    fun forwardMessage(messageId: String, receiverIds: List<String>): Boolean {
        return webSocketManager.sendForward(messageId, receiverIds)
    }

    // ---- Clear Chat & Emergency Panic Wipe ----
    suspend fun clearChat(chatUserId: String): Boolean = withContext(Dispatchers.IO) {
        val currentMsgs = _messagesState.value.toMutableMap()
        currentMsgs.remove(chatUserId)
        _messagesState.value = currentMsgs

        // Update last message in chat list
        val currentChats = _chatListState.value.map { item ->
            if (item.id == chatUserId) item.copy(lastMessage = null, lastMessageAt = null, unreadCount = 0)
            else item
        }
        _chatListState.value = currentChats

        webSocketManager.sendClearChat(chatUserId)
        true
    }

    suspend fun panicWipeChats(
        mode: String, // "current", "selected", "all"
        currentChatUserId: String? = null,
        selectedUserIds: Set<String> = emptySet()
    ): Int = withContext(Dispatchers.IO) {
        var wipedCount = 0
        when (mode) {
            "current" -> {
                if (!currentChatUserId.isNullOrBlank()) {
                    clearChat(currentChatUserId)
                    wipedCount = 1
                }
            }
            "selected" -> {
                selectedUserIds.forEach { uid ->
                    clearChat(uid)
                    wipedCount++
                }
            }
            "all" -> {
                val allChatIds = _chatListState.value.map { it.id }.toSet() + _messagesState.value.keys
                allChatIds.forEach { uid ->
                    webSocketManager.sendClearChat(uid)
                }
                _messagesState.value = emptyMap()
                _chatListState.value = _chatListState.value.map {
                    it.copy(lastMessage = null, lastMessageAt = null, unreadCount = 0)
                }
                wipedCount = allChatIds.size.coerceAtLeast(1)
            }
        }
        wipedCount
    }

    // ---- Settings ----
    suspend fun fetchSettings(): UserSettings? = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext null
        try {
            val res = apiService?.getSettings("Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.settings?.also {
                    _settingsState.value = it
                    persistCachedSettings(it)
                }
            } else null
        } catch (_: Exception) { null }
    }

    suspend fun updateSettings(key: String, value: Any): Boolean = withContext(Dispatchers.IO) {
        val current = _settingsState.value
        val updatedMap = when (key) {
            "read_receipts" -> current.copy(readReceipts = value as? Boolean ?: true)
            "typing_indicator" -> current.copy(typingIndicator = value as? Boolean ?: true)
            "notifications" -> current.copy(notifications = value as? Boolean ?: true)
            "notification_preview" -> current.copy(notificationPreview = value as? Boolean ?: true)
            "notification_vibrate" -> current.copy(notificationVibrate = value as? Boolean ?: true)
            "enter_to_send" -> current.copy(enterToSend = value as? Boolean ?: true)
            "animations" -> current.copy(animations = value as? Boolean ?: true)
            "last_seen_visibility" -> current.copy(lastSeenVisibility = value as? String ?: "everyone")
            "dp_visibility" -> current.copy(dpVisibility = value as? String ?: "everyone")
            "online_visibility" -> current.copy(onlineVisibility = value as? String ?: "everyone")
            "status_visibility" -> current.copy(statusVisibility = value as? String ?: "everyone")
            "theme" -> current.copy(theme = value as? String ?: "system")
            "wallpaper" -> current.copy(wallpaper = value as? String ?: "classic")
            "compact_bubbles" -> current.copy(compactBubbles = value as? Boolean ?: false)
            "glass_ui" -> current.copy(glassUi = value as? Boolean ?: true)
            "message_density" -> current.copy(messageDensity = value as? String ?: "comfortable")
            "font_size" -> current.copy(fontSize = value as? String ?: "medium")
            "auto_download_media" -> current.copy(autoDownloadMedia = value as? Boolean ?: true)
            else -> current
        }
        _settingsState.value = updatedMap
        persistCachedSettings(updatedMap)

        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.updateSettings(mapOf(key to value), "Bearer $t")
            if (res?.isSuccessful == true && res.body()?.settings != null) {
                val saved = res.body()!!.settings!!
                _settingsState.value = saved
                persistCachedSettings(saved)
            }
            res?.isSuccessful == true
        } catch (_: Exception) { false }
    }

    suspend fun updateDisplayName(newName: String): Boolean = withContext(Dispatchers.IO) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return@withContext false
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.updateProfile(mapOf("name" to trimmed), "Bearer $t")
            if (res?.isSuccessful == true && res.body()?.ok == true) {
                res.body()?.user?.let { _myUser.value = normalizeUser(it) } ?: run {
                    _myUser.value = _myUser.value?.copy(name = trimmed)
                }
                true
            } else false
        } catch (_: Exception) { false }
    }

    suspend fun sendMediaMessage(
        receiverId: String,
        fileBytes: ByteArray,
        fileName: String,
        mimeType: String,
        myId: String,
        caption: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val reqId = "req_${java.util.UUID.randomUUID()}"
        val placeholderText = caption.ifBlank { "📎 $fileName" }
        val pendingMsg = ChatMessage(
            id = "pending_$reqId",
            senderId = myId,
            receiverId = receiverId,
            text = placeholderText,
            timestamp = System.currentTimeMillis(),
            isMine = true,
            sendStatus = "sending",
            clientRequestId = reqId
        )
        addMessageToState(receiverId, pendingMsg)

        val t = tokenManager.tokenFlow.firstOrNull()
        if (t.isNullOrBlank()) {
            markPendingMessageFailed(reqId, "Not signed in")
            return@withContext false
        }
        try {
            val reqBody = fileBytes.toRequestBody(mimeType.toMediaTypeOrNull())
            val part = okhttp3.MultipartBody.Part.createFormData("file", fileName, reqBody)
            val toBody = receiverId.toRequestBody("text/plain".toMediaTypeOrNull())
            val res = apiService?.uploadMedia(part, toBody, "Bearer $t")
            if (res?.isSuccessful == true && res.body()?.ok == true) {
                val mediaId = res.body()?.id
                val wsSent = webSocketManager.sendMessage(receiverId, caption, mediaId = mediaId, requestId = reqId)
                if (!wsSent) {
                    markPendingMessageFailed(reqId, "Offline — media message not sent")
                    false
                } else {
                    scheduleSendTimeout(reqId)
                    true
                }
            } else {
                markPendingMessageFailed(reqId, "Media upload failed")
                false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            markPendingMessageFailed(reqId, "Media upload failed")
            false
        }
    }

    suspend fun blockUser(targetUserId: String): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.blockUser(mapOf("user_id" to (targetUserId.toLongOrNull() ?: targetUserId)), "Bearer $t")
            val ok = res?.isSuccessful == true
            if (ok) {
                _chatListState.value = _chatListState.value.map {
                    if (it.id == targetUserId) it.copy(blocked = true) else it
                }
            }
            ok
        } catch (_: Exception) { false }
    }

    suspend fun unblockUser(targetUserId: String): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.unblockUser(mapOf("user_id" to (targetUserId.toLongOrNull() ?: targetUserId)), "Bearer $t")
            val ok = res?.isSuccessful == true
            if (ok) {
                _chatListState.value = _chatListState.value.map {
                    if (it.id == targetUserId) it.copy(blocked = false) else it
                }
            }
            ok
        } catch (_: Exception) { false }
    }

    fun refreshBlockedUsers() {
        webSocketManager.requestBlockedList()
    }

    suspend fun registerTrustedRecoveryDevice(): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext Pair(false, "Not signed in")
        try {
            val res = apiService?.registerRecoveryDevice("Bearer $t")
            val body = res?.body()
            if (res?.isSuccessful == true && body?.ok == true && !body.deviceRecoveryToken.isNullOrBlank()) {
                Pair(true, body.deviceRecoveryToken)
            } else {
                Pair(false, body?.error ?: "Could not register recovery device")
            }
        } catch (e: Exception) {
            Pair(false, e.localizedMessage ?: "Connection error")
        }
    }

    // ---- Status ----
    suspend fun fetchStatuses(): List<StatusItem> = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext emptyList()
        try {
            val res = apiService?.getStatuses("Bearer $t")
            if (res?.isSuccessful == true) {
                val statuses = (res.body()?.statuses ?: emptyList()).map { normalizeStatus(it) }
                _statusList.value = statuses
                statuses
            } else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    suspend fun postStatus(body: String): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.postStatus(mapOf("body" to body), "Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.statuses?.let { list -> _statusList.value = list.map { normalizeStatus(it) } }
                true
            } else false
        } catch (_: Exception) { false }
    }

    suspend fun likeStatus(statusId: Long, liked: Boolean): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.likeStatus(mapOf("status_id" to statusId, "liked" to liked), "Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.statuses?.let { list -> _statusList.value = list.map { normalizeStatus(it) } }
                true
            } else false
        } catch (_: Exception) { false }
    }

    suspend fun viewStatus(statusId: Long): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.viewStatus(mapOf("status_id" to statusId), "Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.statuses?.let { list -> _statusList.value = list.map { normalizeStatus(it) } }
                true
            } else false
        } catch (_: Exception) { false }
    }

    suspend fun deleteStatus(statusId: Long): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.deleteStatus(mapOf("status_id" to statusId), "Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.statuses?.let { list -> _statusList.value = list.map { normalizeStatus(it) } }
                true
            } else false
        } catch (_: Exception) { false }
    }

    // ---- Account & Security ----
    suspend fun changePassword(currentPassword: String, newPassword: String): Pair<Boolean, String?> =
        withContext(Dispatchers.IO) {
            val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext Pair(false, "Not signed in")
            try {
                val res = apiService?.changePassword(
                    mapOf("current_password" to currentPassword, "new_password" to newPassword),
                    "Bearer $t"
                )
                if (res?.isSuccessful == true && res.body()?.ok == true) {
                    Pair(true, null)
                } else {
                    Pair(false, parseErrorMessage(res?.errorBody()?.string()) ?: res?.body()?.error ?: "Failed to update password")
                }
            } catch (e: Exception) {
                Pair(false, e.localizedMessage ?: "Connection error")
            }
        }

    suspend fun fetchSessions(): List<SessionInfo> = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext emptyList()
        try {
            val res = apiService?.getSessions("Bearer $t")
            if (res?.isSuccessful == true) res.body()?.sessions ?: emptyList() else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    suspend fun revokeOtherSessions(): Boolean = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext false
        try {
            val res = apiService?.revokeOtherSessions("Bearer $t")
            res?.isSuccessful == true
        } catch (_: Exception) { false }
    }

    suspend fun deleteAccount(password: String): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext Pair(false, "Not signed in")
        try {
            val res = apiService?.deleteAccount(mapOf("password" to password), "Bearer $t")
            if (res?.isSuccessful == true && res.body()?.ok == true) {
                tokenManager.clearSession()
                webSocketManager.disconnect()
                _chatListState.value = emptyList()
                _messagesState.value = emptyMap()
                _myUser.value = null
                _settingsState.value = UserSettings()
                Pair(true, null)
            } else {
                Pair(false, parseErrorMessage(res?.errorBody()?.string()) ?: res?.body()?.error ?: "Failed to delete account")
            }
        } catch (e: Exception) {
            Pair(false, e.localizedMessage ?: "Connection error")
        }
    }

    suspend fun ackDeliveryViaHttp(messageId: String, backendUrlHint: String? = null) = withContext(Dispatchers.IO) {
        val mid = messageId.toLongOrNull() ?: return@withContext
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext
        val rawBase = backendUrlHint?.takeIf { it.isNotBlank() }
            ?: tokenManager.serverUrlFlow.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: currentBaseUrl
        val cleanBase = rawBase.trimEnd('/')
        try {
            val jsonBody = "{\"message_id\":$mid}".toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
            val req = okhttp3.Request.Builder()
                .url("$cleanBase/__realtime/receipt")
                .header("Authorization", "Bearer $t")
                .post(jsonBody)
                .build()
            okHttpClient.newCall(req).execute().use { /* fire-and-forget ACK */ }
        } catch (_: Exception) {}
    }

    // ---- Search ----
    suspend fun searchUsers(query: String): List<User> = withContext(Dispatchers.IO) {
        resolveBaseUrl()
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext emptyList()
        val myId = tokenManager.userIdFlow.firstOrNull() ?: ""
        try {
            val res = apiService?.searchUsers(query, "Bearer $t")
            if (res?.isSuccessful == true) {
                res.body()?.users?.filter { it.id != myId }?.distinctBy { it.id }?.map { normalizeUser(it) } ?: emptyList()
            } else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    // ---- FCM Device Registration ----
    suspend fun registerFcmToken(fcmToken: String) = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext
        try {
            apiService?.registerDevice(DeviceRegisterRequest(token = fcmToken), "Bearer $t")
        } catch (_: Exception) {}
    }

    // ---- DP Upload ----
    suspend fun uploadDp(fileBytes: ByteArray, fileName: String): String? = withContext(Dispatchers.IO) {
        val t = tokenManager.tokenFlow.firstOrNull() ?: return@withContext null
        try {
            val reqBody = fileBytes.toRequestBody("image/*".toMediaTypeOrNull())
            val part = okhttp3.MultipartBody.Part.createFormData("file", fileName, reqBody)
            val res = apiService?.uploadDp(part, "Bearer $t")
            if (res?.isSuccessful == true && res.body()?.ok == true) {
                val newDp = resolveMediaUrl(res.body()?.dp)
                if (newDp != null) {
                    _myUser.value = _myUser.value?.copy(dp = newDp)
                }
                newDp
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    // ---- Helpers ----
    fun addMessageToState(chatUserId: String, message: ChatMessage) {
        val current = _messagesState.value.toMutableMap()
        val list = current[chatUserId]?.toMutableList() ?: mutableListOf()

        // If this is a confirmed server message (not pending) from me, replace matching pending message
        val pendingIndex = if (!message.id.startsWith("pending_") && message.isMine) {
            val byReq = if (!message.clientRequestId.isNullOrBlank()) {
                list.indexOfFirst { it.id.startsWith("pending_") && it.clientRequestId == message.clientRequestId }
            } else -1
            if (byReq >= 0) byReq
            else list.indexOfFirst { it.id.startsWith("pending_") && it.text == message.text }
        } else -1

        if (pendingIndex >= 0) {
            list[pendingIndex] = message.copy(sendStatus = "sent", errorMessage = null)
        } else {
            val existingIndex = list.indexOfFirst { it.id == message.id }
            if (existingIndex >= 0) {
                list[existingIndex] = message
            } else {
                list.add(message)
            }
        }
        current[chatUserId] = list.sortedBy { it.timestamp }
        _messagesState.value = current
    }

    private fun markPendingMessageFailed(reqId: String, errorMsg: String) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            val updated = list.map { msg ->
                if (msg.id.startsWith("pending_") && msg.clientRequestId == reqId) {
                    changed = true
                    msg.copy(sendStatus = "failed", errorMessage = errorMsg)
                } else msg
            }
            if (changed) {
                current[chatId] = updated
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    private fun updateMessageReactionsInState(messageId: String, reactions: List<Reaction>) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            val updated = list.map { msg ->
                if (msg.id == messageId) {
                    changed = true
                    msg.copy(reactions = reactions)
                } else msg
            }
            if (changed) {
                current[chatId] = updated
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    private fun updateMessagePinInState(messageId: String, pinnedAt: String?) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            val updated = list.map { msg ->
                if (msg.id == messageId) {
                    changed = true
                    msg.copy(pinnedAt = pinnedAt)
                } else msg
            }
            if (changed) {
                current[chatId] = updated
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    private fun updateReceiptInState(messageId: String, deliveredAt: String?, readAt: String?) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            val updatedList = list.map { msg ->
                if (msg.id == messageId) {
                    changed = true
                    msg.copy(
                        deliveredAt = deliveredAt ?: msg.deliveredAt,
                        readAt = readAt ?: msg.readAt
                    )
                } else msg
            }
            if (changed) {
                current[chatId] = updatedList
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    private fun updateMessageEditInState(messageId: String, newBody: String, editedAt: String?) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            val updatedList = list.map { msg ->
                if (msg.id == messageId) {
                    changed = true
                    val timeStr = editedAt ?: java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                    msg.copy(text = newBody, editedAt = timeStr)
                } else msg
            }
            if (changed) {
                current[chatId] = updatedList
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    private fun removeMessageFromState(messageId: String) {
        val current = _messagesState.value.toMutableMap()
        var changed = false
        for ((chatId, list) in current) {
            if (list.any { it.id == messageId }) {
                current[chatId] = list.filter { it.id != messageId }
                changed = true
                break
            }
        }
        if (changed) _messagesState.value = current
    }

    suspend fun checkAndApplyBackendUrlUpdate(): Boolean = withContext(Dispatchers.IO) {
        val fetched = fetchUrlFromGitHub() ?: return@withContext false
        val clean = if (!fetched.startsWith("http://") && !fetched.startsWith("https://")) "https://$fetched" else fetched
        val formatted = if (!clean.endsWith("/")) "$clean/" else clean
        val urlChanged = formatted != currentBaseUrl && formatted.isNotBlank()
        val isDisconnected = !webSocketManager.isConnected.value
        if ((urlChanged || isDisconnected) && formatted.isNotBlank()) {
            currentBaseUrl = formatted
            initApiService(formatted)
            tokenManager.saveServerUrl(formatted)
            val token = tokenManager.tokenFlow.firstOrNull()
            if (!token.isNullOrBlank()) {
                webSocketManager.connect(formatted, token)
                if (urlChanged) {
                    fetchMe()
                    fetchChats()
                }
            }
            true
        } else false
    }

    private fun parseErrorMessage(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return try {
            val gson = com.google.gson.Gson()
            val obj = gson.fromJson(json, Map::class.java)
            obj["error"] as? String
        } catch (_: Exception) { null }
    }

    private fun parseIsoToMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            if (iso.endsWith("Z") || iso.contains("+")) {
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            sdf.parse(iso.substringBefore(".").substringBefore("Z"))?.time
        } catch (_: Exception) { null }
    }
}
