package dev.grey.quire.data

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemePreset(val background: Color, val text: Color) {
    Dark(Color(0xFF1E1E1E), Color(0xFFDADADA)),
    Black(Color.Black, Color.White),
    Sepia(Color(0xFFF4ECD8), Color(0xFF5B4636)),
    Light(Color.White, Color(0xFF1A1A1A)),
}

data class ReaderSettings(
    val theme: ThemePreset = ThemePreset.Black,
    val customBackground: String = "",
    val customText: String = "",
    val fontSize: Float = 16f,
    val lineHeight: Float = 1.5f,
    val margin: Float = 45f,
    val paragraphSpacing: Float = 24f,
    val justify: Boolean = false,
) {
    val background get() = parseHex(customBackground) ?: theme.background
    val text get() = parseHex(customText) ?: theme.text
}

fun parseHex(value: String): Color? {
    val hex = value.trim().removePrefix("#")
    if (hex.length != 6 && hex.length != 8) return null
    val argb = hex.toLongOrNull(16) ?: return null
    return Color(if (hex.length == 6) argb or 0xFF000000 else argb)
}

/** A signed in Quire server session. */
data class ServerAccount(val url: String, val token: String, val user: String, val isAdmin: Boolean)

class SettingsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _folders = MutableStateFlow(prefs.getStringSet("watched_folders", null).orEmpty().toSet())

    /** Tree URIs of watched book folders. */
    val folders = _folders.asStateFlow()

    fun setFolders(change: (Set<String>) -> Set<String>) = synchronized(this) {
        _folders.value = change(_folders.value).also { prefs.edit { putStringSet("watched_folders", it) } }
    }

    private val _server = MutableStateFlow(
        prefs.getString("server_url", null)?.let {
            ServerAccount(it, prefs.getString("server_token", null).orEmpty(), prefs.getString("server_user", null).orEmpty(), prefs.getBoolean("server_is_admin", false))
        },
    )

    /** The signed in Quire server, or null. */
    val server = _server.asStateFlow()

    fun setServer(account: ServerAccount?) {
        _server.value = account
        prefs.edit {
            if (account == null) {
                remove("server_url")
                remove("server_token")
                remove("server_user")
                remove("server_is_admin")
            } else {
                putString("server_url", account.url)
                putString("server_token", account.token)
                putString("server_user", account.user)
                putBoolean("server_is_admin", account.isAdmin)
            }
        }
    }

    private val _settings = MutableStateFlow(with(prefs) {
        val d = ReaderSettings()
        ReaderSettings(
            theme = ThemePreset.entries.firstOrNull { it.name == getString("theme", null) } ?: d.theme,
            customBackground = getString("custom_background", null) ?: d.customBackground,
            customText = getString("custom_text", null) ?: d.customText,
            fontSize = getFloat("font_size", d.fontSize),
            lineHeight = getFloat("line_height", d.lineHeight),
            margin = getFloat("margin", d.margin),
            paragraphSpacing = getFloat("paragraph_spacing", d.paragraphSpacing),
            justify = getBoolean("justify", d.justify),
        )
    })
    val settings = _settings.asStateFlow()

    fun update(s: ReaderSettings) {
        _settings.value = s
        prefs.edit {
            putString("theme", s.theme.name)
            putString("custom_background", s.customBackground)
            putString("custom_text", s.customText)
            putFloat("font_size", s.fontSize)
            putFloat("line_height", s.lineHeight)
            putFloat("margin", s.margin)
            putFloat("paragraph_spacing", s.paragraphSpacing)
            putBoolean("justify", s.justify)
        }
    }
}

