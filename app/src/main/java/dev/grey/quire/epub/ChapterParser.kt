package dev.grey.quire.epub

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.InputStream

sealed interface ReaderBlock {
    data class ChapterHeader(val chapterIndex: Int, val title: String?) : ReaderBlock
    data class Heading(val level: Int, val text: AnnotatedString) : ReaderBlock
    data class Paragraph(val text: AnnotatedString) : ReaderBlock
    data class BlockQuote(val text: AnnotatedString) : ReaderBlock
    data object Divider : ReaderBlock
    data class Image(val path: String, val alt: String?, val aspectRatio: Float? = null) : ReaderBlock
}

/** Parsed chapter content. [anchors] maps element ids to block indexes for fragment links. */
class ParsedChapter(val index: Int, val blocks: List<ReaderBlock>, val anchors: Map<String, Int>)

const val LINK_TAG = "href"

private val blockTags = setOf(
    "p", "div", "li", "dt", "dd", "blockquote", "pre", "section", "article", "header", "footer", "aside",
    "figure", "figcaption", "table", "tr", "td", "th", "caption", "ul", "ol", "dl", "body", "center",
    "address", "nav", "main", "h1", "h2", "h3", "h4", "h5", "h6", "hr",
)
private val skippedTags = setOf("head", "script", "style", "title", "noscript")

private val bold = SpanStyle(fontWeight = FontWeight.Bold)
private val italic = SpanStyle(fontStyle = FontStyle.Italic)
private val LinkColor = Color(0xFF6060E4)

private fun inlineStyle(tag: String, css: String?): SpanStyle? {
    val style = when (tag) {
        "b", "strong" -> bold
        "i", "em", "cite", "dfn", "var" -> italic
        "u", "ins" -> SpanStyle(textDecoration = TextDecoration.Underline)
        "s", "strike", "del" -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        "code", "tt", "kbd", "samp", "pre" -> SpanStyle(fontFamily = FontFamily.Monospace)
        "sup" -> SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)
        "sub" -> SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em)
        "a" -> SpanStyle(color = LinkColor)
        else -> null
    }
    if (css == null) return style
    val compact = css.replace(" ", "").lowercase()
    var merged = style
    if ("font-style:italic" in compact) merged = merged?.merge(italic) ?: italic
    if ("font-weight:bold" in compact || Regex("font-weight:[6-9]00").containsMatchIn(compact)) merged = merged?.merge(bold) ?: bold
    return merged
}

private class Frame(val tag: String, val style: SpanStyle?, val link: String?)

/**
 * Streams one XHTML spine item into reader blocks. Malformed markup ends parsing gracefully
 * with whatever was read so far.
 */
fun parseChapter(input: InputStream, chapterIndex: Int, href: String, title: String?): ParsedChapter {
    val blocks = ArrayList<ReaderBlock>()
    val anchors = HashMap<String, Int>()
    val frames = ArrayList<Frame>()
    var text = AnnotatedString.Builder()
    var pendingSpace = false
    var lastChar = '\n'
    var skipDepth = 0
    var quoteDepth = 0
    var preDepth = 0
    val listCounters = ArrayList<Int>()

    fun flush(heading: Int = 0) {
        if (text.length > 0) {
            val content = text.toAnnotatedString()
            blocks += when {
                heading > 0 -> ReaderBlock.Heading(heading, content)
                quoteDepth > 0 -> ReaderBlock.BlockQuote(content)
                else -> ReaderBlock.Paragraph(content)
            }
            text = AnnotatedString.Builder()
        }
        pendingSpace = false
        lastChar = '\n'
    }

    fun append(raw: String) {
        val run = StringBuilder(raw.length)
        for (c in raw) {
            if (preDepth == 0 && (c == ' ' || c == '\n' || c == '\t' || c == '\r' || c == '\u000C')) {
                pendingSpace = true
                continue
            }
            if (pendingSpace && lastChar != '\n') run.append(' ')
            pendingSpace = false
            run.append(c)
            lastChar = c
        }
        if (run.isEmpty()) return
        var style: SpanStyle? = null
        var link: String? = null
        for (frame in frames) {
            frame.style?.let { style = style?.merge(it) ?: it }
            frame.link?.let { link = it }
        }
        val start = text.length
        text.append(run.toString())
        style?.let { text.addStyle(it, start, text.length) }
        link?.let { text.addStringAnnotation(LINK_TAG, it, start, text.length) }
    }

    val parser = xmlParser(input)
    try {
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.tag
                    if (skipDepth > 0 || tag in skippedTags) {
                        skipDepth++
                        continue
                    }
                    if (tag in blockTags) flush()
                    (parser.attr("id") ?: parser.attr("name").takeIf { tag == "a" })?.let { anchors.putIfAbsent(it, blocks.size) }
                    when (tag) {
                        "blockquote" -> quoteDepth++
                        "pre" -> preDepth++
                        "ul" -> listCounters += -1
                        "ol" -> listCounters += 0
                        "li" -> listCounters.lastIndex.takeIf { it >= 0 }?.let { i ->
                            val n = listCounters[i]
                            if (n >= 0) listCounters[i] = n + 1
                            append(if (n >= 0) "${n + 1}. " else "• ")
                        }
                        "br" -> {
                            if (text.length > 0) text.append('\n')
                            pendingSpace = false
                            lastChar = '\n'
                        }
                        "hr" -> blocks += ReaderBlock.Divider
                        "img", "image" -> {
                            val src = parser.attr("src") ?: parser.attr("href")
                            if (src != null && !src.startsWith("data:")) {
                                flush()
                                blocks += ReaderBlock.Image(resolvePath(href, src), parser.attr("alt")?.ifBlank { null })
                            }
                        }
                    }
                    val link = if (tag == "a") parser.attr("href")?.let { resolveLink(href, it) } else null
                    frames += Frame(tag, inlineStyle(tag, parser.attr("style")), link)
                }
                XmlPullParser.END_TAG -> {
                    if (skipDepth > 0) {
                        skipDepth--
                        continue
                    }
                    val tag = parser.tag
                    // Relaxed parsing can report end tags that were never opened.
                    val open = frames.indexOfLast { it.tag == tag }
                    if (open < 0) continue
                    while (frames.size > open) frames.removeAt(frames.lastIndex)
                    val level = if (tag.length == 2 && tag[0] == 'h') tag[1].digitToIntOrNull() ?: 0 else 0
                    if (tag in blockTags) flush(level)
                    when (tag) {
                        "blockquote" -> quoteDepth--
                        "pre" -> preDepth--
                        "ul", "ol" -> listCounters.removeLastOrNull()
                    }
                }
                XmlPullParser.TEXT -> if (skipDepth == 0) append(parser.text)
            }
        }
    } catch (_: XmlPullParserException) {
    } catch (_: IOException) {
    }
    flush()

    val showTitle = blocks.firstOrNull() !is ReaderBlock.Heading
    blocks.add(0, ReaderBlock.ChapterHeader(chapterIndex, title.takeIf { showTitle }))
    return ParsedChapter(chapterIndex, blocks, anchors.mapValues { it.value + 1 })
}

/** Internal links become "path#fragment" zip paths, external ones stay URLs. */
private fun resolveLink(base: String, href: String): String =
    if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(href)) href
    else (if (href.startsWith('#')) base else resolvePath(base, href)) +
        href.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }

/** Counts words in an XHTML document without building any text. */
fun countWords(input: InputStream): Int {
    var words = 0
    var inWord = false
    var skipDepth = 0
    val parser = xmlParser(input)
    try {
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (skipDepth > 0 || parser.tag in skippedTags) skipDepth++
                    else if (parser.tag in blockTags || parser.tag == "br") inWord = false
                }
                XmlPullParser.END_TAG -> if (skipDepth > 0) skipDepth-- else if (parser.tag in blockTags) inWord = false
                XmlPullParser.TEXT -> if (skipDepth == 0) {
                    for (c in parser.text) {
                        if (c.isWhitespace()) inWord = false
                        else if (!inWord && c.isLetterOrDigit()) {
                            inWord = true
                            words++
                        }
                    }
                }
            }
        }
    } catch (_: XmlPullParserException) {
    } catch (_: IOException) {
    }
    return words
}
