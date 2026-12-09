package dev.grey.quire.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.grey.quire.data.FONT_LIBRON
import dev.grey.quire.data.FONT_LITERATA
import dev.grey.quire.data.FONT_MONO
import dev.grey.quire.data.FONT_SANS
import dev.grey.quire.data.FONT_SERIF
import dev.grey.quire.data.ReaderSettings
import dev.grey.quire.data.SettingsStore
import dev.grey.quire.data.StatusItem
import dev.grey.quire.data.ThemePreset
import dev.grey.quire.data.parseHex
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsSheet(store: SettingsStore, settings: ReaderSettings, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val update = { s: ReaderSettings -> scope.launch { store.update(s) }; Unit }
    var fonts by remember { mutableStateOf(store.customFonts()) }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            store.importFont(uri)?.let {
                fonts = store.customFonts()
                store.update(settings.copy(font = it))
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Label("Theme")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemePreset.entries.forEach { preset ->
                    FilterChip(
                        selected = settings.theme == preset && settings.customBackground.isEmpty() && settings.customText.isEmpty(),
                        onClick = { update(settings.copy(theme = preset, customBackground = "", customText = "")) },
                        label = { Text(preset.label) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HexField("Background", settings.customBackground, Modifier.weight(1f)) { update(settings.copy(customBackground = it)) }
                HexField("Text", settings.customText, Modifier.weight(1f)) { update(settings.copy(customText = it)) }
            }

            Label("Font")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (listOf(FONT_LIBRON to "Libron", FONT_LITERATA to "Literata", FONT_SERIF to "Serif", FONT_SANS to "Sans", FONT_MONO to "Mono") + fonts.map { it to it.substringBeforeLast('.') })
                    .forEach { (font, label) ->
                        FilterChip(selected = settings.font == font, onClick = { update(settings.copy(font = font)) }, label = { Text(label) })
                    }
                FilterChip(selected = false, onClick = { fontPicker.launch(arrayOf("font/*", "application/x-font-ttf", "application/vnd.ms-opentype", "application/octet-stream")) }, label = { Text("Import") })
            }

            Setting("Size", "${settings.fontSize.roundToInt()}", settings.fontSize, 12f..36f, 23) { update(settings.copy(fontSize = it)) }
            Setting("Line height", "%.2f".format(settings.lineHeight), settings.lineHeight, 1f..2.4f, 27) { update(settings.copy(lineHeight = it)) }
            Setting("Margins", "${settings.margin.roundToInt()}", settings.margin, 12f..64f, 12) { update(settings.copy(margin = it)) }
            Setting("Paragraph spacing", "${settings.paragraphSpacing.roundToInt()}", settings.paragraphSpacing, 4f..36f, 15) {
                update(settings.copy(paragraphSpacing = it))
            }

            Label("Alignment")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false to "Left", true to "Justified").forEach { (justify, label) ->
                    FilterChip(selected = settings.justify == justify, onClick = { update(settings.copy(justify = justify)) }, label = { Text(label) })
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Status bar", Modifier.weight(1f))
                Switch(settings.statusBar, { update(settings.copy(statusBar = it)) })
            }
            if (settings.statusBar) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusItem.entries.forEach { item ->
                        val selected = item in settings.statusItems
                        FilterChip(
                            selected = selected,
                            onClick = { update(settings.copy(statusItems = if (selected) settings.statusItems - item else settings.statusItems + item)) },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun HexField(label: String, value: String, modifier: Modifier, onValid: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    OutlinedTextField(
        text,
        {
            text = it
            if (it.isEmpty() || parseHex(it) != null) onValid(it)
        },
        modifier,
        label = { Text(label) },
        placeholder = { Text("#RRGGBB") },
        singleLine = true,
        isError = text.isNotEmpty() && parseHex(text) == null,
    )
}

@Composable
private fun Setting(label: String, value: String, current: Float, range: ClosedFloatingPointRange<Float>, steps: Int, onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(label, Modifier.weight(1f))
            Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(current, onChange, valueRange = range, steps = steps)
    }
}
