package dev.grey.quire.epub

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipFile

private val factory: XmlPullParserFactory = XmlPullParserFactory.newInstance()

// XHTML files often use HTML entities without a parsed DTD.
private val htmlEntities = mapOf(
    "nbsp" to "\u00a0", "shy" to "\u00ad", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009",
    "zwnj" to "\u200c", "zwj" to "\u200d", "ndash" to "–", "mdash" to "—", "hellip" to "…",
    "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“", "rdquo" to "”",
    "bdquo" to "„", "laquo" to "«", "raquo" to "»", "lsaquo" to "‹", "rsaquo" to "›",
    "bull" to "•", "middot" to "·", "dagger" to "†", "Dagger" to "‡", "prime" to "′",
    "Prime" to "″", "copy" to "©", "reg" to "®", "trade" to "™", "sect" to "§",
    "para" to "¶", "deg" to "°", "plusmn" to "±", "times" to "×", "divide" to "÷",
    "frac12" to "½", "frac14" to "¼", "frac34" to "¾", "iexcl" to "¡", "iquest" to "¿",
    "cent" to "¢", "pound" to "£", "euro" to "€", "yen" to "¥", "larr" to "←",
    "rarr" to "→", "uarr" to "↑", "darr" to "↓", "hearts" to "♥", "loz" to "◊",
    "agrave" to "à", "aacute" to "á", "acirc" to "â", "auml" to "ä", "ccedil" to "ç",
    "egrave" to "è", "eacute" to "é", "ecirc" to "ê", "euml" to "ë", "iacute" to "í",
    "icirc" to "î", "iuml" to "ï", "ntilde" to "ñ", "oacute" to "ó", "ocirc" to "ô",
    "ouml" to "ö", "uacute" to "ú", "ugrave" to "ù", "ucirc" to "û", "uuml" to "ü",
    "szlig" to "ß", "Eacute" to "É", "Agrave" to "À", "Ccedil" to "Ç", "aelig" to "æ",
    "oelig" to "œ", "oslash" to "ø", "aring" to "å",
)

fun xmlParser(input: InputStream): XmlPullParser = factory.newPullParser().apply {
    runCatching { setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
    setInput(input, null)
    htmlEntities.forEach { (name, text) -> runCatching { defineEntityReplacementText(name, text) } }
}

/** Tag or attribute name without its namespace prefix, lowercased. */
val XmlPullParser.tag: String get() = name.substringAfterLast(':').lowercase()

fun XmlPullParser.attr(localName: String): String? {
    for (i in 0 until attributeCount) {
        if (getAttributeName(i).substringAfterLast(':').equals(localName, ignoreCase = true)) return getAttributeValue(i)
    }
    return null
}

/** Resolves [href] against the directory of [base], dropping any fragment and URL encoding. */
fun resolvePath(base: String, href: String): String {
    val path = runCatching { URLDecoder.decode(href.substringBefore('#').replace("+", "%2B"), "UTF-8") }
        .getOrDefault(href.substringBefore('#'))
    if (path.startsWith('/')) return normalize(path.trimStart('/'))
    return normalize(base.substringBeforeLast('/', "").let { if (it.isEmpty()) path else "$it/$path" })
}

private fun normalize(path: String): String {
    val parts = ArrayDeque<String>()
    for (part in path.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts.addLast(part)
        }
    }
    return parts.joinToString("/")
}

/** Opens [path], falling back to a case-insensitive match that sloppy EPUBs need. */
fun ZipFile.entryStream(path: String): InputStream? {
    getEntry(path)?.let { return getInputStream(it) }
    val entry = entries().asSequence().firstOrNull { it.name.equals(path, ignoreCase = true) } ?: return null
    return getInputStream(entry)
}
