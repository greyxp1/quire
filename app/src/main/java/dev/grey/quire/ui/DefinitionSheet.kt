package dev.grey.quire.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import dev.grey.quire.QuireApp
import dev.grey.quire.dictionary.Definition
import dev.grey.quire.dictionary.SenseGroup
import dev.grey.quire.dictionary.normalizeWord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SHOWN_SENSES = 3
private const val SHOWN_SYNONYMS = 5

@Composable
fun DefinitionSheet(word: String, app: QuireApp, onAskAi: () -> Unit, onDismiss: () -> Unit) {
    val definition by produceState<Definition?>(null, word) {
        value = runCatching { withContext(Dispatchers.IO) { app.dictionary.lookup(word) } }.getOrElse { Definition(word, emptyList()) }
    }
    val headword = normalizeWord(word).ifEmpty { word }
    // An inflection with a single base form names it once in the heading instead of on every group.
    val base = definition?.groups?.map { it.lemma }?.distinct()?.singleOrNull()?.takeIf { it != headword }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Sheet(onDismiss) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (base != null) "$headword → $base" else headword, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onAskAi) { Text("Ask AI") }
            }
            val groups = definition?.groups ?: return@Column
            if (groups.isEmpty()) Text("No definition found", color = muted)
            groups.forEach { Group(it, if (base == null && it.lemma != headword) it.lemma else null) }
        }
    }
}

@Composable
private fun Group(group: SenseGroup, lemma: String?) {
    var expanded by remember(group) { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            if (lemma != null) "${group.pos.name} ($lemma)" else group.pos.name,
            style = MaterialTheme.typography.labelLarge,
            color = muted,
        )
        val shown = if (expanded) group.senses else group.senses.take(SHOWN_SENSES)
        shown.forEachIndexed { i, sense ->
            Row {
                Text("${i + 1}", Modifier.width(24.dp), color = muted)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(sense.definition, style = MaterialTheme.typography.bodyLarge)
                    sense.example?.let {
                        Text("“$it”", style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic, color = muted)
                    }
                    if (sense.synonyms.isNotEmpty()) {
                        Text(
                            "Similar: ${sense.synonyms.take(SHOWN_SYNONYMS).joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = muted,
                        )
                    }
                }
            }
        }
        if (!expanded && group.senses.size > SHOWN_SENSES) {
            TextButton({ expanded = true }, Modifier.padding(start = 12.dp)) { Text("${group.senses.size - SHOWN_SENSES} more") }
        }
    }
}
