package dev.grey.quire.data

/** An EPUB found in a watched folder. */
data class SourceFile(val uri: String, val name: String, val modifiedAt: Long, val size: Long)

data class SyncPlan(val added: List<SourceFile>, val updated: List<Pair<Book, SourceFile>>, val removed: List<Book>)

fun isEpub(name: String, mime: String?) = mime == "application/epub+zip" || name.endsWith(".epub", ignoreCase = true)

/** Matches a folder scan against the books imported from that folder. A failed scan ([files] null) changes nothing. */
fun planSync(files: List<SourceFile>?, books: List<Book>): SyncPlan {
    if (files == null) return SyncPlan(emptyList(), emptyList(), emptyList())
    val bySource = books.associateBy { it.sourceUri }
    val found = files.mapTo(HashSet()) { it.uri }
    return SyncPlan(
        added = files.filter { it.uri !in bySource },
        updated = files.mapNotNull { file ->
            bySource[file.uri]?.takeIf { it.sourceModifiedAt != file.modifiedAt || it.sourceSize != file.size }?.let { it to file }
        },
        removed = books.filter { it.sourceUri !in found },
    )
}

/**
 * Carries this book's identity, title and reading state over to a re-imported [fresh] copy. Progress is
 * rescaled by size since updated books usually only gain chapters, and a position past the new last
 * chapter moves to its start. The reader clamps block indices when it opens the chapter.
 */
fun Book.updatedFrom(fresh: Book, oldBytes: Long, newBytes: Long): Book {
    val last = fresh.chapterCount - 1
    val clamped = chapterIndex > last
    return fresh.copy(
        id = id,
        title = title,
        chapterIndex = chapterIndex.coerceAtMost(last),
        blockIndex = if (clamped) 0 else blockIndex,
        scrollOffset = if (clamped) 0 else scrollOffset,
        progress = if (newBytes > 0) (progress * oldBytes / newBytes).coerceIn(0f, 1f) else 0f,
        addedAt = addedAt,
        lastReadAt = lastReadAt,
    )
}
