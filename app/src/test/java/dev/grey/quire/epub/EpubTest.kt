package dev.grey.quire.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EpubTest {
    private val chapters = 3000

    private fun chapter(i: Int) = """
        <?xml version="1.0" encoding="utf-8"?>
        <!DOCTYPE html>
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>x</title><style>p{}</style></head>
        <body><h1>Chapter ${i + 1}</h1>
        <p>It was a <b>dark</b> and <i>stormy</i>&nbsp;night&mdash;the <a href="ch${i + 1}.xhtml#end">rain</a> fell.</p>
        ${"<p>Lorem ipsum dolor sit amet consectetur adipiscing elit sed do.</p>".repeat(50)}
        <blockquote><p>Quoted <sup>1</sup> text</p></blockquote><hr/>
        <img src="../images/fig.png" alt="Figure"/><br>
        <p id="end">The end<br/>of part ${i + 1}.</p></body></html>
    """.trimIndent()

    private fun book(): File {
        val file = File.createTempFile("quire", ".epub").apply { deleteOnExit() }
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""")
            put(
                "OEBPS/content.opf",
                """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Omnibus</dc:title><dc:creator>Anon</dc:creator></metadata><manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="cover" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                ${(0 until chapters).joinToString("") { """<item id="c$it" href="text/ch$it.xhtml" media-type="application/xhtml+xml"/>""" }}
                </manifest><spine>${(0 until chapters).joinToString("") { """<itemref idref="c$it"/>""" }}</spine></package>""",
            )
            put(
                "OEBPS/nav.xhtml",
                """<html xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>
                ${(0 until chapters).joinToString("") { """<li><a href="text/ch$it.xhtml">Chapter ${it + 1}</a><ol><li><a href="text/ch$it.xhtml#end">End</a></li></ol></li>""" }}
                </ol></nav></body></html>""",
            )
            put("OEBPS/images/cover.jpg", "jpg")
            repeat(chapters) { put("OEBPS/text/ch$it.xhtml", chapter(it)) }
        }
        return file
    }

    @Test
    fun readsPackageAndParsesOneChapter() {
        ZipFile(book()).use { zip ->
            val start = System.nanoTime()
            val pkg = readPackage(zip)
            val openMs = (System.nanoTime() - start) / 1_000_000
            println("readPackage for $chapters chapters: $openMs ms")

            assertEquals("Omnibus", pkg.title)
            assertEquals("Anon", pkg.author)
            assertEquals("OEBPS/images/cover.jpg", pkg.coverHref)
            assertEquals(chapters, pkg.spine.size)
            assertEquals(chapters * 2, pkg.toc.size)
            assertEquals(TocItem("End", 1, 41, "end"), pkg.toc[83])
            assertEquals("Chapter 42", pkg.chapterTitles()[41])

            val href = pkg.spine[41].href
            val parsed = zip.getInputStream(zip.getEntry(href)).use { parseChapter(it, 41, href, "Chapter 42") }
            val blocks = parsed.blocks
            assertEquals(ReaderBlock.ChapterHeader(41, null), blocks[0])
            assertEquals("Chapter 42", (blocks[1] as ReaderBlock.Heading).text.text)
            val first = (blocks[2] as ReaderBlock.Paragraph).text
            assertEquals("It was a dark and stormy\u00a0night—the rain fell.", first.text)
            assertEquals("OEBPS/text/ch42.xhtml#end", first.getStringAnnotations(LINK_TAG, 36, 37).single().item)
            assertTrue(blocks.any { it is ReaderBlock.BlockQuote && it.text.text == "Quoted 1 text" })
            assertTrue(ReaderBlock.Divider in blocks)
            assertTrue(ReaderBlock.Image("OEBPS/images/fig.png", "Figure") in blocks)
            val end = parsed.anchors.getValue("end")
            assertEquals("The end\nof part 42.", (blocks[end] as ReaderBlock.Paragraph).text.text)

            val words = zip.getInputStream(zip.getEntry(href)).use(::countWords)
            assertEquals(2 + 9 + 50 * 10 + 3 + 5, words)
        }
    }
}
