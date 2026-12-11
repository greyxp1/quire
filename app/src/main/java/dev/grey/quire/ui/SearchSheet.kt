package dev.grey.quire.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private const val SEARCH_LIMIT = 200

@Composable
fun SearchSheet(
    controller: ReaderController,
    current: Position,
    onSelect: (SearchHit) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var upToHere by remember { mutableStateOf(true) }
    var searching by remember { mutableStateOf(false) }
    val results = remember { mutableStateListOf<SearchHit>() }
    val focus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(150)
        runCatching { focus.requestFocus() }
    }
    LaunchedEffect(query, upToHere) {
        results.clear()
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(200)
        try {
            controller.search(trimmed, if (upToHere) current.chapter else null, SEARCH_LIMIT).collect { results += it }
        } finally {
            searching = false
        }
    }

    Sheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f).imePadding().padding(bottom = 16.dp)) {
            Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    placeholder = { Text("Search in book") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    trailingIcon = if (query.isNotEmpty()) {
                        { TextButton(onClick = { query = "" }) { Text("Clear") } }
                    } else null,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(selected = upToHere, onClick = { upToHere = true }, label = { Text("Up to here") })
                    FilterChip(selected = !upToHere, onClick = { upToHere = false }, label = { Text("Whole book") })
                    if (query.trim().length >= 2 && (!searching || results.isNotEmpty())) {
                        Text(
                            if (results.size >= SEARCH_LIMIT) "$SEARCH_LIMIT+" else "${results.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
            if (searching) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp).height(2.dp))
            } else {
                HorizontalDivider(Modifier.padding(top = 8.dp))
            }
            if (!searching && query.trim().length >= 2 && results.isEmpty()) {
                Text(
                    "No matches",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    itemsIndexed(results, key = { i, h -> "${h.chapter}:${h.block}:$i" }) { _, hit ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelect(hit)
                                    onDismiss()
                                }
                                .padding(horizontal = 24.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                hit.chapterTitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                snippet(hit),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun snippet(hit: SearchHit) = buildAnnotatedString {
    val start = (hit.matchStart - 45).coerceAtLeast(0)
    val end = (hit.matchEnd + 95).coerceAtMost(hit.text.length)
    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < hit.text.length) "…" else ""
    val slice = hit.text.substring(start, end)
    append(prefix)
    append(slice)
    append(suffix)
    val hlStart = prefix.length + (hit.matchStart - start)
    val hlEnd = hlStart + (hit.matchEnd - hit.matchStart)
    addStyle(SpanStyle(fontWeight = FontWeight.Bold), hlStart, hlEnd)
}
