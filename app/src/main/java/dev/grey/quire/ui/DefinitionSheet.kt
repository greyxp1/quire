package dev.grey.quire.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import dev.grey.quire.QuireApp
import dev.grey.quire.dictionary.Definition
import dev.grey.quire.dictionary.OnlineSenseGroup
import dev.grey.quire.dictionary.Sense
import dev.grey.quire.dictionary.lookupThumbnail
import dev.grey.quire.dictionary.lookupWiktionary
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
    val lookupTerm = base ?: headword
    val thumbnail by produceState<Bitmap?>(null, lookupTerm) {
        value = withContext(Dispatchers.IO) { lookupThumbnail(lookupTerm) }
    }
    val online by produceState<List<OnlineSenseGroup>?>(null, definition, headword) {
        val local = definition ?: return@produceState
        if (local.groups.isNotEmpty()) {
            value = emptyList()
        } else {
            value = withContext(Dispatchers.IO) { lookupWiktionary(headword) }
        }
    }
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
            AnimatedVisibility(
                visible = thumbnail != null,
                enter = expandVertically(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(220)),
            ) {
                thumbnail?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = lookupTerm,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
            val groups = definition?.groups ?: return@Column
            if (groups.isNotEmpty()) {
                groups.forEach {
                    SenseSection(
                        heading = if (base == null && it.lemma != headword) "${it.pos.name} (${it.lemma})" else it.pos.name,
                        senses = it.senses,
                    )
                }
            } else {
                when (val wiki = online) {
                    null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Checking Wiktionary…", color = muted)
                    }
                    emptyList<OnlineSenseGroup>() -> Text("No definition found", color = muted)
                    else -> wiki.forEach { SenseSection(it.pos, it.senses) }
                }
            }
        }
    }
}

@Composable
private fun SenseSection(heading: String, senses: List<Sense>) {
    var expanded by remember(heading, senses) { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(heading, style = MaterialTheme.typography.labelLarge, color = muted)
        val shown = if (expanded) senses else senses.take(SHOWN_SENSES)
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
        if (!expanded && senses.size > SHOWN_SENSES) {
            TextButton({ expanded = true }, Modifier.padding(start = 12.dp)) { Text("${senses.size - SHOWN_SENSES} more") }
        }
    }
}
