package de.schusterimweb.voicechat.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests for PrefsSettingsStore: persistence round-trip via SharedPreferences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("openhab_voice_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `saves and loads all fields correctly`() {
        PrefsSettingsStore(context).save(
            AppSettings(
                serverUrl = "  http://192.168.1.10:8080  ",
                chatMode = ChatMode.HABOT,
                customPath = "/rest/bridge",
                apiToken = "tok",
                username = "user",
                password = "pw",
                ttsEnabled = false,
                sttLanguage = "en-US",
                sttEngine = SttEngine.OFFLINE,
                conversationId = "conv-1",
                appTheme = AppTheme.BLUE,
            )
        )
        val s = PrefsSettingsStore(context).settings.value
        assertEquals("http://192.168.1.10:8080", s.serverUrl)
        assertEquals(ChatMode.HABOT, s.chatMode)
        assertEquals("/rest/bridge", s.customPath)
        assertEquals("tok", s.apiToken)
        assertEquals("user", s.username)
        assertEquals("pw", s.password)
        assertEquals(false, s.ttsEnabled)
        assertEquals("en-US", s.sttLanguage)
        assertEquals("conv-1", s.conversationId)
        assertEquals(AppTheme.BLUE, s.appTheme)
    }

    @Test
    fun `empty prefs return defaults`() {
        val s = PrefsSettingsStore(context).settings.value
        assertEquals("", s.serverUrl)
        assertEquals(ChatMode.OPENHAB5_CHAT, s.chatMode)
        assertEquals(true, s.ttsEnabled)
        assertEquals("de-DE", s.sttLanguage)
        assertEquals("", s.conversationId)
        assertEquals(AppTheme.OPENHAB, s.appTheme)
    }

    @Test
    fun `invalid ChatMode in prefs falls back to OPENHAB5_CHAT`() {
        context.getSharedPreferences("openhab_voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("chat_mode", "GIBTS_NICHT").commit()
        val s = PrefsSettingsStore(context).settings.value
        assertEquals(ChatMode.OPENHAB5_CHAT, s.chatMode)
    }

    @Test
    fun `invalid AppTheme in prefs falls back to OPENHAB`() {
        context.getSharedPreferences("openhab_voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("app_theme", "GIBTS_NICHT").commit()
        val s = PrefsSettingsStore(context).settings.value
        assertEquals(AppTheme.OPENHAB, s.appTheme)
    }
}
