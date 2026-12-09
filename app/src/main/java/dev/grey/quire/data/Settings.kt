package dev.grey.quire.data

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.Color
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

enum class ThemePreset(val label: String, val background: Color, val text: Color) {
    Dark("Dark", Color(0xFF1E1E1E), Color(0xFFDADADA)),
    Black("Black", Color.Black, Color.White),
    Sepia("Sepia", Color(0xFFF4ECD8), Color(0xFF5B4636)),
    Light("Light", Color.White, Color(0xFF1A1A1A)),
}

const val FONT_LIBRON = "libron"
const val FONT_LITERATA = "literata"
const val FONT_SERIF = "serif"
const val FONT_SANS = "sans"
const val FONT_MONO = "mono"

enum class StatusItem(val label: String) {
    Progress("Progress"),
    ChapterTime("Chapter time"),
    BookTime("Book time"),
}

data class ReaderSettings(
    val theme: ThemePreset = ThemePreset.Black,
    val customBackground: String = "",
    val customText: String = "",
    /** [FONT_LIBRON], [FONT_LITERATA], [FONT_SERIF], [FONT_SANS], [FONT_MONO] or an imported font file name. */
    val font: String = FONT_LIBRON,
    val fontSize: Float = 18f,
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
    private val store = PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("settings") }
    val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }

    private object Keys {
        val theme = stringPreferencesKey("theme")
        val customBackground = stringPreferencesKey("custom_background")
        val customText = stringPreferencesKey("custom_text")
        val font = stringPreferencesKey("font")
        val fontSize = floatPreferencesKey("font_size")
        val lineHeight = floatPreferencesKey("line_height")
        val margin = floatPreferencesKey("margin")
        val paragraphSpacing = floatPreferencesKey("paragraph_spacing")
        val justify = booleanPreferencesKey("justify")
        val statusBar = booleanPreferencesKey("status_bar")
        val statusItems = stringSetPreferencesKey("status_items")
        val folders = stringSetPreferencesKey("watched_folders")
    }

    /** Tree URIs of watched book folders. */
    val folders = store.data.map { it[Keys.folders].orEmpty() }

    suspend fun setFolders(update: (Set<String>) -> Set<String>) {
        store.edit { it[Keys.folders] = update(it[Keys.folders].orEmpty()) }
    }

    val settings = store.data.map { p ->
        val d = ReaderSettings()
        ReaderSettings(
            theme = ThemePreset.entries.firstOrNull { it.name == p[Keys.theme] } ?: d.theme,
            customBackground = p[Keys.customBackground] ?: d.customBackground,
            customText = p[Keys.customText] ?: d.customText,
            font = p[Keys.font]?.takeIf { it in builtInFonts || File(fontsDir, it).exists() } ?: d.font,
            fontSize = p[Keys.fontSize] ?: d.fontSize,
            lineHeight = p[Keys.lineHeight] ?: d.lineHeight,
            margin = p[Keys.margin] ?: d.margin,
            paragraphSpacing = p[Keys.paragraphSpacing] ?: d.paragraphSpacing,
            justify = p[Keys.justify] ?: d.justify,
            statusBar = p[Keys.statusBar] ?: d.statusBar,
            statusItems = p[Keys.statusItems]?.let { names -> StatusItem.entries.filter { it.name in names }.toSet() } ?: d.statusItems,
        )
    }

    suspend fun update(s: ReaderSettings) {
        store.edit { p ->
            p[Keys.theme] = s.theme.name
            p[Keys.customBackground] = s.customBackground
            p[Keys.customText] = s.customText
            p[Keys.font] = s.font
            p[Keys.fontSize] = s.fontSize
            p[Keys.lineHeight] = s.lineHeight
            p[Keys.margin] = s.margin
            p[Keys.paragraphSpacing] = s.paragraphSpacing
            p[Keys.justify] = s.justify
            p[Keys.statusBar] = s.statusBar
            p[Keys.statusItems] = s.statusItems.map { it.name }.toSet()
        }
    }

    fun customFonts(): List<String> = fontsDir.list()?.sorted().orEmpty()

    fun typeface(name: String): Typeface? = Typeface.Builder(File(fontsDir, name)).build()

    /** Copies a font into app storage and returns its name, or null when Android cannot load it. */
    suspend fun importFont(uri: Uri): String? = withContext(Dispatchers.IO) {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.replace('/', '_') ?: "font-${System.currentTimeMillis()}.ttf"
        val file = File(fontsDir, name)
        context.contentResolver.openInputStream(uri)?.use { input -> file.outputStream().use(input::copyTo) }
        if (file.exists() && typeface(name) != null) name else null.also { file.delete() }
    }

    private companion object {
        val builtInFonts = setOf(FONT_LIBRON, FONT_LITERATA, FONT_SERIF, FONT_SANS, FONT_MONO)
    }
}

