package ai.pa.android.local

import android.test.InstrumentationTestCase
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

@Suppress("DEPRECATION")
class ReadableMarkdownTest : InstrumentationTestCase() {
    fun testHeadingsBulletsQuotesAndParagraphLines() {
        val blocks = parseReadableMarkdown("# Title\n## Next\n- first\n+ second\n* third\n> quoted\nplain\nnext")
        assertEquals(
            listOf(
                ReadableMarkdownKind.Heading, ReadableMarkdownKind.Heading,
                ReadableMarkdownKind.Bullet, ReadableMarkdownKind.Bullet, ReadableMarkdownKind.Bullet,
                ReadableMarkdownKind.Quote, ReadableMarkdownKind.Paragraph, ReadableMarkdownKind.Paragraph,
            ),
            blocks.map { it.kind },
        )
        assertEquals(listOf("Title", "Next", "first", "second", "third", "quoted", "plain", "next"), blocks.map { it.text })
        assertEquals(1, blocks[0].level)
        assertEquals(2, blocks[1].level)
    }

    fun testAllSixHeadingLevelsAndMalformedHeadingsStayLiteral() {
        for (level in 1..6) {
            val block = parseReadableMarkdown("#".repeat(level) + " heading").single()
            assertEquals(ReadableMarkdownKind.Heading, block.kind)
            assertEquals(level, block.level)
        }
        for (source in listOf("####### heading", "#nospace", "###", "#   ", "-", "-   ")) {
            assertEquals(source, parseReadableMarkdown(source).single().text)
        }
    }

    fun testFenceProtectsMarkdownAndRetainsInfoAndWhitespace() {
        val blocks = parseReadableMarkdown("before\n```kotlin\n# literal\n  **bold**\n[x](https://example.com)\n\n```\nafter")
        assertEquals(3, blocks.size)
        val code = blocks[1]
        assertEquals(ReadableMarkdownKind.Code, code.kind)
        assertEquals("kotlin", code.info)
        assertEquals("# literal\n  **bold**\n[x](https://example.com)\n", code.text)
        assertEquals("after", blocks[2].text)
    }

    fun testFenceRequiresMatchingMarkerAndSufficientLength() {
        val code = parseReadableMarkdown("```` text\n```\n~~~\n```` trailing\n`````\n").first()
        assertEquals(ReadableMarkdownKind.Code, code.kind)
        assertEquals("```\n~~~\n```` trailing", code.text)
        assertEquals("text", code.info)
        val tilde = parseReadableMarkdown("  ~~~ log\nvalue\n ~~~~ \t").single()
        assertEquals(ReadableMarkdownKind.Code, tilde.kind)
        assertEquals("value", tilde.text)
    }

    fun testUnclosedFencePreservesEveryLineAndDisablesInlineParsing() {
        val source = "```kotlin\n# heading\n**literal**\n\n"
        val blocks = parseReadableMarkdown(source)
        assertTrue(blocks.all { it.kind == ReadableMarkdownKind.Literal })
        assertEquals(source, blocks.joinToString("\n") { it.text })
        assertEquals("**literal**", blocks[2].text)
    }

    fun testIndentedFencesAndMalformedFenceInfoRemainLiteral() {
        val indented = "    ```\n    **text**\n    ```"
        val blocks = parseReadableMarkdown(indented)
        assertTrue(blocks.all { it.kind == ReadableMarkdownKind.Literal })
        assertEquals(indented, blocks.joinToString("\n") { it.text })
        val malformed = "```bad`info"
        assertEquals(malformed, parseReadableInline(parseReadableMarkdown(malformed).single().text).text)
    }

    fun testUnknownStructuresTablesAndRulesPreserveCharacters() {
        val source = "| A | B |\n| --- | --- |\n| x | y |\n1. numbered\n- - -\n* * *\n___\n<div>raw &amp; text</div>"
        val blocks = parseReadableMarkdown(source)
        assertEquals(source, blocks.joinToString("\n") { it.text })
        assertEquals(source, blocks.joinToString("\n") {
            if (it.kind == ReadableMarkdownKind.Literal) it.text else parseReadableInline(it.text).text
        })
    }

    fun testBlankLinesTrailingNewlineAndLineEndings() {
        assertTrue(parseReadableMarkdown("").isEmpty())
        val blocks = parseReadableMarkdown("first\r\n\r\nlast\r")
        assertEquals(listOf("first", "", "last", ""), blocks.map { it.text })
        assertEquals(ReadableMarkdownKind.Blank, blocks[1].kind)
        assertEquals(ReadableMarkdownKind.Blank, blocks[3].kind)
        assertEquals(listOf("", ""), parseReadableMarkdown("\n").map { it.text })
        assertEquals("  \t", parseReadableMarkdown("  \t").single().text)
    }

    fun testBoldAndCodeHaveAnnotatedStyles() {
        val parsed = parseReadableInline("a **bold** and __strong__ plus `x_y`.")
        assertEquals("a bold and strong plus x_y.", parsed.text)
        assertEquals(listOf("bold", "strong"), parsed.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }
            .map { parsed.text.substring(it.start, it.end) })
        val code = parsed.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals("x_y", parsed.text.substring(code.start, code.end))
    }

    fun testInlineCodeProtectsMarkdownAndSupportsMatchingBacktickRuns() {
        val parsed = parseReadableInline("``a ` b **raw** [x](https://example.com)``")
        assertEquals("a ` b **raw** [x](https://example.com)", parsed.text)
        assertEquals(1, parsed.spanStyles.size)
        assertEquals(FontFamily.Monospace, parsed.spanStyles.single().item.fontFamily)
        val nested = parseReadableInline("**before `**literal**` after**")
        assertEquals("before **literal** after", nested.text)
        assertEquals(2, nested.spanStyles.size)
    }

    fun testMalformedInlineAndUnsupportedEmphasisAreLossless() {
        for (source in listOf(
            "**unfinished", "__unfinished", "`unfinished **bold**", "``unfinished`",
            "***triple***", "*italic*", "_single_", "** padded **", "**",
            "[missing](https://example.com", "[reference][id]", "[**missing]", "![missing",
            "\\**escaped**", "a \\` literal",
        )) {
            assertEquals(source, parseReadableInline(source).text)
        }
    }

    fun testLinksShowLabelAndFullUrlWithoutAnnotationsOrNavigation() {
        val parsed = parseReadableInline("See [文档](https://example.com/a?q=1#part) and [local](HTTP://localhost:8080/path).")
        assertEquals("See 文档 (https://example.com/a?q=1#part) and local (HTTP://localhost:8080/path).", parsed.text)
        assertTrue(parsed.getStringAnnotations(0, parsed.length).isEmpty())
        assertEquals("wiki (https://example.com/a_(b))", parseReadableInline("[wiki](https://example.com/a_(b))").text)
    }

    fun testNonHttpLinksImagesAndComplexLinksStayLiteral() {
        for (source in listOf(
            "[run](javascript:alert(1))", "[file](file:///tmp/note)", "[mail](mailto:a@example.com)",
            "[relative](/path)", "[empty]()", "[title](https://example.com \"Title\")",
            "![image](https://example.com/pic.png)", "[a [nested]](https://example.com)",
        )) {
            assertEquals(source, parseReadableInline(source).text)
        }
    }

    fun testHttpUrlValidationIsStrictAndOffline() {
        assertTrue(isReadableHttpUrl("https://example.com/a?q=1#part"))
        assertTrue(isReadableHttpUrl("HTTP://localhost:8080/"))
        for (source in listOf("javascript:alert(1)", "https:", "https:///path", "https://", "//example.com", "/path", "https://example.com/a b", "https://example.com/\n")) {
            assertFalse(source, isReadableHttpUrl(source))
        }
    }

    fun testLongSourceLinesAreIndependentBlocks() {
        val first = "中".repeat(10000)
        val blocks = parseReadableMarkdown(first + "\nsecond\nthird")
        assertEquals(3, blocks.size)
        assertEquals(first, blocks[0].text)
        val chunks = splitReadableText(parseReadableInline(blocks[0].text))
        assertEquals(10, chunks.size)
        assertEquals(first, chunks.joinToString("") { it.text })
        assertTrue(chunks.all { it.length <= 1000 })
    }

    fun testChunkingRetainsStylesWhitespaceAndSurrogatePairs() {
        val parsed = parseReadableInline("**" + "ab 😀  ".repeat(30) + "end**")
        val chunks = splitReadableText(parsed, maxChars = 13)
        assertEquals(parsed.text, chunks.joinToString("") { it.text })
        assertTrue(chunks.all { it.length <= 13 && it.spanStyles.any { span -> span.item.fontWeight == FontWeight.Bold } })
        for (chunk in chunks) {
            assertFalse(chunk.text.first().isLowSurrogate())
            assertFalse(chunk.text.last().isHighSurrogate())
        }
        assertEquals(listOf(AnnotatedString("")), splitReadableText(AnnotatedString("")))
    }
}
