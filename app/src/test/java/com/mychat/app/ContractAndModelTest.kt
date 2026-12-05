package com.mychat.app

import com.google.gson.Gson
import com.mychat.app.model.ChatListItem
import com.mychat.app.model.ChatMessage
import com.mychat.app.model.CommunityItem
import com.mychat.app.model.SessionsResponse
import com.mychat.app.model.User
import com.mychat.app.model.UserSettings
import com.mychat.app.ui.screens.settings.SettingsCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractAndModelTest {

    private val gson = Gson()

    @Test
    fun chatListItem_parsesServerReceiptAndDpFields() {
        val json = """
            {
              "id": "42",
              "phone": "9999999999",
              "name": "Alice",
              "dp": "https://example.com/api/dp?id=42",
              "last_seen": "2026-12-05T10:00:00.000Z",
              "online": true,
              "conversation_id": 7,
              "last_message": "Hey",
              "last_message_at": "2026-12-05T10:01:00.000Z",
              "last_message_sender_id": "1",
              "last_delivered_at": "2026-12-05T10:01:01.000Z",
              "last_read_at": "2026-12-05T10:01:05.000Z",
              "unread_count": 0,
              "muted": true,
              "blocked": false
            }
        """.trimIndent()

        val item = gson.fromJson(json, ChatListItem::class.java)
        assertEquals("42", item.id)
        assertEquals("https://example.com/api/dp?id=42", item.dp)
        assertEquals("2026-12-05T10:01:01.000Z", item.lastDeliveredAt)
        assertEquals("2026-12-05T10:01:05.000Z", item.lastReadAt)
        assertTrue(item.online)
        assertTrue(item.muted)
        assertFalse(item.blocked)
    }

    @Test
    fun chatMessage_defaultsToSentStatus() {
        val msg = ChatMessage(
            id = "10",
            senderId = "1",
            receiverId = "2",
            text = "Hello"
        )
        assertEquals("sent", msg.sendStatus)
    }

    @Test
    fun userAndSessionsAndCommunity_deserializeCleanly() {
        val user = gson.fromJson("""{"id":"5","phone":"123","name":"Bob","dp":"/api/dp?id=5","online":true}""", User::class.java)
        assertEquals("Bob", user.displayName)
        assertEquals("/api/dp?id=5", user.dp)
        assertTrue(user.isOnline)

        val community = gson.fromJson("""{"id":3,"owner_id":5,"name":"Devs","description":"Hi","member_count":12,"joined":true}""", CommunityItem::class.java)
        assertEquals(3L, community.id)
        assertEquals(12, community.memberCount)
        assertTrue(community.joined)

        val sessions = gson.fromJson("""{"ok":true,"sessions":[{"created_at":"2026-12-05","expires_at":"2027-01-04","user_agent":"MyChat-Android/1.0","current":true}]}""", SessionsResponse::class.java)
        assertTrue(sessions.ok)
        assertEquals(1, sessions.sessions.size)
        assertTrue(sessions.sessions[0].current)
    }

    @Test
    fun userSettings_essentialDefaultsAreOnAndSavedOffChoicesPersist() {
        val defaults = UserSettings()
        assertTrue(defaults.notifications)
        assertTrue(defaults.readReceipts)
        assertTrue(defaults.notificationPreview)
        assertTrue(defaults.notificationVibrate)
        assertTrue(defaults.typingIndicator)
        assertTrue(defaults.enterToSend)
        assertTrue(defaults.autoDownloadMedia)
        assertEquals("medium", defaults.fontSize)
        assertEquals("comfortable", defaults.messageDensity)

        val customJson = """
            {
              "notifications": false,
              "read_receipts": false,
              "notification_preview": false,
              "notification_vibrate": false,
              "typing_indicator": false,
              "enter_to_send": false,
              "auto_download_media": false,
              "font_size": "large",
              "message_density": "spacious",
              "compact_bubbles": true,
              "glass_ui": false
            }
        """.trimIndent()
        val parsed = gson.fromJson(customJson, UserSettings::class.java)
        assertFalse(parsed.notifications)
        assertFalse(parsed.readReceipts)
        assertFalse(parsed.notificationPreview)
        assertFalse(parsed.notificationVibrate)
        assertFalse(parsed.typingIndicator)
        assertFalse(parsed.enterToSend)
        assertFalse(parsed.autoDownloadMedia)
        assertEquals("large", parsed.fontSize)
        assertEquals("spacious", parsed.messageDensity)
        assertTrue(parsed.compactBubbles)
        assertFalse(parsed.glassUi)
    }

    @Test
    fun settingsCategories_coverAllSevenSections() {
        val titles = SettingsCategory.entries.map { it.title }
        assertEquals(
            listOf(
                "Account",
                "Privacy & Security",
                "Notifications",
                "Chats & Media",
                "Appearance",
                "Storage",
                "About"
            ),
            titles
        )
    }
}
