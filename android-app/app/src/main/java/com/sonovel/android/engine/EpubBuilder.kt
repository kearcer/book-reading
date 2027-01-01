package com.sonovel.android.engine

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin EPUB 3 / EPUB 2 compatible writer with zero external native dependencies.
 */
object EpubBuilder {

    fun writeEpub(
        outputFile: File,
        bookTitle: String,
        author: String,
        intro: String,
        chapters: List<ChapterContent>,
    ) {
        outputFile.parentFile?.mkdirs()
        val bookId = "urn:uuid:${UUID.randomUUID()}"
        val safeTitle = escapeXml(bookTitle.ifBlank { "未命名书籍" })
        val safeAuthor = escapeXml(author.ifBlank { "未知作者" })
        val safeIntro = escapeXml(intro.trim())

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zip ->
            // EPUB spec requires 'mimetype' as the very first entry, uncompressed (STORED).
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val crc = CRC32().apply { update(mimeBytes) }.value
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                this.crc = crc
            }
            zip.putNextEntry(mimeEntry)
            zip.write(mimeBytes)
            zip.closeEntry()

            writeTextEntry(
                zip,
                "META-INF/container.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent(),
            )

            writeTextEntry(
                zip,
                "OEBPS/style.css",
                """
                body { font-family: serif; line-height: 1.75; margin: 1.2em; }
                h1, h2 { line-height: 1.3; margin-bottom: 0.8em; }
                p { text-indent: 2em; margin: 0.5em 0; }
                .intro p { text-indent: 0; color: #555; }
                """.trimIndent(),
            )

            val chapterFiles = chapters.mapIndexed { idx, ch ->
                val fileName = String.format("chapter_%05d.xhtml", idx + 1)
                val bodyParagraphs = if (ch.paragraphs.isEmpty()) {
                    "<p>（本章暂无内容）</p>"
                } else {
                    ch.paragraphs.joinToString("\n") { p -> "<p>${escapeXml(p)}</p>" }
                }
                val chTitle = escapeXml(ch.title.ifBlank { "第${idx + 1}章" })
                val xhtml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <!DOCTYPE html>
                    <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN">
                    <head>
                      <meta charset="UTF-8"/>
                      <title>$chTitle</title>
                      <link rel="stylesheet" type="text/css" href="style.css"/>
                    </head>
                    <body>
                      <h2>$chTitle</h2>
                      $bodyParagraphs
                    </body>
                    </html>
                """.trimIndent()
                writeTextEntry(zip, "OEBPS/$fileName", xhtml)
                Triple("ch_${idx + 1}", fileName, chTitle)
            }

            // Write intro / title page.
            val introHtml = if (safeIntro.isNotEmpty()) {
                "<div class=\"intro\"><p>$safeIntro</p></div>"
            } else {
                ""
            }
            writeTextEntry(
                zip,
                "OEBPS/cover.xhtml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html>
                <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN">
                <head>
                  <meta charset="UTF-8"/>
                  <title>$safeTitle</title>
                  <link rel="stylesheet" type="text/css" href="style.css"/>
                </head>
                <body>
                  <h1>$safeTitle</h1>
                  <p>作者：$safeAuthor</p>
                  $introHtml
                </body>
                </html>
                """.trimIndent(),
            )

            // Write EPUB 3 nav.xhtml.
            val navItems = chapterFiles.joinToString("\n") { (_, href, title) ->
                """<li><a href="$href">$title</a></li>"""
            }
            writeTextEntry(
                zip,
                "OEBPS/nav.xhtml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN">
                <head>
                  <meta charset="UTF-8"/>
                  <title>目录</title>
                </head>
                <body>
                  <nav epub:type="toc" id="toc">
                    <h1>目录</h1>
                    <ol>
                      <li><a href="cover.xhtml">书籍信息</a></li>
                      $navItems
                    </ol>
                  </nav>
                </body>
                </html>
                """.trimIndent(),
            )

            // Write EPUB 2 toc.ncx for older e-readers (Kindle / KOReader / etc.).
            val ncxPoints = buildString {
                append(
                    """
                    <navPoint id="nav_cover" playOrder="1">
                      <navLabel><text>书籍信息</text></navLabel>
                      <content src="cover.xhtml"/>
                    </navPoint>
                    """.trimIndent()
                )
                chapterFiles.forEachIndexed { idx, (id, href, title) ->
                    append("\n")
                    append(
                        """
                        <navPoint id="nav_$id" playOrder="${idx + 2}">
                          <navLabel><text>$title</text></navLabel>
                          <content src="$href"/>
                        </navPoint>
                        """.trimIndent()
                    )
                }
            }
            writeTextEntry(
                zip,
                "OEBPS/toc.ncx",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <head>
                    <meta name="dtb:uid" content="$bookId"/>
                    <meta name="dtb:depth" content="1"/>
                    <meta name="dtb:totalPageCount" content="0"/>
                    <meta name="dtb:maxPageNumber" content="0"/>
                  </head>
                  <docTitle><text>$safeTitle</text></docTitle>
                  <navMap>
                    $ncxPoints
                  </navMap>
                </ncx>
                """.trimIndent(),
            )

            // Write content.opf.
            val manifestItems = buildString {
                append("""<item id="css" href="style.css" media-type="text/css"/>""" + "\n")
                append("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""" + "\n")
                append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""" + "\n")
                append("""<item id="cover" href="cover.xhtml" media-type="application/xhtml+xml"/>""" + "\n")
                chapterFiles.forEach { (id, href, _) ->
                    append("""<item id="$id" href="$href" media-type="application/xhtml+xml"/>""" + "\n")
                }
            }
            val spineItems = buildString {
                append("""<itemref idref="cover"/>""" + "\n")
                chapterFiles.forEach { (id, _, _) ->
                    append("""<itemref idref="$id"/>""" + "\n")
                }
            }
            writeTextEntry(
                zip,
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0" unique-identifier="BookId">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="BookId">$bookId</dc:identifier>
                    <dc:title>$safeTitle</dc:title>
                    <dc:creator>$safeAuthor</dc:creator>
                    <dc:language>zh-CN</dc:language>
                  </metadata>
                  <manifest>
                    $manifestItems
                  </manifest>
                  <spine toc="ncx">
                    $spineItems
                  </spine>
                </package>
                """.trimIndent(),
            )
        }
    }

    fun writeTxt(
        outputFile: File,
        bookTitle: String,
        author: String,
        intro: String,
        chapters: List<ChapterContent>,
    ) {
        outputFile.parentFile?.mkdirs()
        outputFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.appendLine(bookTitle)
            if (author.isNotBlank()) writer.appendLine("作者：$author")
            if (intro.isNotBlank()) {
                writer.appendLine()
                writer.appendLine(intro.trim())
            }
            writer.appendLine()
            for (ch in chapters) {
                writer.appendLine(ch.title)
                writer.appendLine()
                for (p in ch.paragraphs) {
                    writer.appendLine("    $p")
                }
                writer.appendLine()
            }
        }
    }

    private fun writeTextEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun escapeXml(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    // Strip invalid XML 1.0 control characters.
                    val code = ch.code
                    if (code == 0x9 || code == 0xA || code == 0xD || code >= 0x20) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }
}
