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

enum class StatusItem(val label: String) {
    Progress("Progress"),
    ChapterTime("Chapter time"),
    BookTime("Book time"),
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
    val statusBar: Boolean = false,
    val statusItems: Set<StatusItem> = setOf(StatusItem.Progress, StatusItem.ChapterTime),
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

class SettingsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _folders = MutableStateFlow(prefs.getStringSet("watched_folders", null).orEmpty().toSet())

    /** Tree URIs of watched book folders. */
    val folders = _folders.asStateFlow()

    fun setFolders(change: (Set<String>) -> Set<String>) = synchronized(this) {
        _folders.value = change(_folders.value).also { prefs.edit { putStringSet("watched_folders", it) } }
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
            statusBar = getBoolean("status_bar", d.statusBar),
            statusItems = getStringSet("status_items", null)?.let { names -> StatusItem.entries.filter { it.name in names }.toSet() } ?: d.statusItems,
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
            putBoolean("status_bar", s.statusBar)
            putStringSet("status_items", s.statusItems.mapTo(mutableSetOf()) { it.name })
        }
    }
}

