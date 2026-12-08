package dev.grey.quire.epub

import org.xmlpull.v1.XmlPullParser
import java.util.zip.ZipFile

data class SpineItem(val href: String, val byteSize: Long)

data class TocItem(val title: String, val depth: Int, val chapterIndex: Int, val fragment: String?)

class EpubPackage(
    val title: String?,
    val author: String?,
    val coverHref: String?,
    val spine: List<SpineItem>,
    val toc: List<TocItem>,
) {
    /** The first TOC title pointing at each spine item. */
    fun chapterTitles(): Array<String?> {
        val titles = arrayOfNulls<String>(spine.size)
        toc.forEach { if (titles[it.chapterIndex] == null) titles[it.chapterIndex] = it.title }
        return titles
    }
}

private class ManifestItem(val href: String, val mediaType: String, val properties: String)

/** Reads only the container, OPF and TOC documents, never chapter content. */
fun readPackage(zip: ZipFile): EpubPackage {
    val opfPath = zip.entryStream("META-INF/container.xml")?.use { stream ->
        val p = xmlParser(stream)
        var path: String? = null
        while (path == null && p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG && p.tag == "rootfile") path = p.attr("full-path")
        }
        path
    } ?: zip.entries().asSequence().firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }?.name
    ?: error("Not an EPUB: no package document")

    var title: String? = null
    var author: String? = null
    var coverId: String? = null
    var tocId: String? = null
    val manifest = HashMap<String, ManifestItem>()
    val spineIds = ArrayList<String>()

    zip.entryStream(opfPath)?.use { stream ->
        val p = xmlParser(stream)
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType != XmlPullParser.START_TAG) continue
            when (p.tag) {
                "title" -> if (title == null) title = p.nextText().trim().ifEmpty { null }
                "creator" -> if (author == null) author = p.nextText().trim().ifEmpty { null }
                "meta" -> if (p.attr("name") == "cover") coverId = p.attr("content")
                "item" -> {
                    val id = p.attr("id") ?: continue
                    val href = p.attr("href") ?: continue
                    manifest[id] = ManifestItem(resolvePath(opfPath, href), p.attr("media-type").orEmpty(), p.attr("properties").orEmpty())
                }
                "spine" -> tocId = p.attr("toc")
                "itemref" -> p.attr("idref")?.let(spineIds::add)
            }
        }
    } ?: error("Missing package document $opfPath")

    val spine = spineIds.mapNotNull { manifest[it] }.map { item ->
        SpineItem(item.href, zip.getEntry(item.href)?.size?.takeIf { it >= 0 } ?: 0L)
    }
    val spineIndex = HashMap<String, Int>().apply { spine.forEachIndexed { i, item -> putIfAbsent(item.href, i) } }

    val images = manifest.values.filter { it.mediaType.startsWith("image/") }
    val cover = images.firstOrNull { "cover-image" in it.properties.split(' ') }
        ?: coverId?.let(manifest::get)?.takeIf { it.mediaType.startsWith("image/") }
        ?: images.firstOrNull { "cover" in it.href.substringAfterLast('/').lowercase() }

    val nav = manifest.values.firstOrNull { "nav" in it.properties.split(' ') }
    val ncx = tocId?.let(manifest::get) ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
    val toc = nav?.let { runCatching { readNav(zip, it.href, spineIndex) }.getOrNull() }?.takeIf { it.isNotEmpty() }
        ?: ncx?.let { runCatching { readNcx(zip, it.href, spineIndex) }.getOrNull() }
        ?: emptyList()

    return EpubPackage(title, author, cover?.href, spine, toc)
}

private fun tocItem(title: String, depth: Int, base: String, href: String?, spineIndex: Map<String, Int>): TocItem? {
    if (href == null || title.isBlank()) return null
    val path = if (href.startsWith('#')) base else resolvePath(base, href)
    val index = spineIndex[path] ?: return null
    return TocItem(title.trim().replace(Regex("\\s+"), " "), depth, index, href.substringAfter('#', "").ifEmpty { null })
}

private fun readNav(zip: ZipFile, path: String, spineIndex: Map<String, Int>): List<TocItem> {
    val items = ArrayList<TocItem>()
    zip.entryStream(path)?.use { stream ->
        val p = xmlParser(stream)
        var inToc = false
        var listDepth = 0
        var href: String? = null
        val text = StringBuilder()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.tag) {
                    "nav" -> if (items.isEmpty() && p.attr("type")?.contains("toc") != false) inToc = true
                    "ol", "ul" -> if (inToc) listDepth++
                    "a" -> if (inToc) {
                        href = p.attr("href")
                        text.clear()
                    }
                }
                XmlPullParser.TEXT -> if (inToc) text.append(p.text)
                XmlPullParser.END_TAG -> when (p.tag) {
                    "nav" -> {
                        if (inToc && items.isNotEmpty()) break
                        inToc = false
                    }
                    "ol", "ul" -> if (inToc) listDepth--
                    "a" -> if (inToc) {
                        tocItem(text.toString(), (listDepth - 1).coerceAtLeast(0), path, href, spineIndex)?.let(items::add)
                        href = null
                        text.clear()
                    }
                }
            }
        }
    }
    return items
}

private fun readNcx(zip: ZipFile, path: String, spineIndex: Map<String, Int>): List<TocItem> {
    val items = ArrayList<TocItem>()
    zip.entryStream(path)?.use { stream ->
        val p = xmlParser(stream)
        var depth = -1
        var label: String? = null
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.tag) {
                    "navpoint" -> {
                        depth++
                        label = null
                    }
                    "text" -> if (label == null && depth >= 0) label = p.nextText()
                    "content" -> if (depth >= 0) {
                        tocItem(label.orEmpty(), depth, path, p.attr("src"), spineIndex)?.let(items::add)
                    }
                }
                XmlPullParser.END_TAG -> if (p.tag == "navpoint") depth--
            }
        }
    }
    return items
}
