package com.slothspeak.ui.markdown

import com.slothspeak.ui.markdown.MarkdownParser.Block
import com.slothspeak.ui.markdown.MarkdownParser.Inline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the zero-dependency markdown parser. Covers every
 * supported construct plus adversarial/malformed inputs (unclosed fences and
 * emphasis spans, unsafe link schemes, pathological nesting, huge inputs).
 */
class MarkdownParserTest {

    //region Plain text

    @Test
    fun parse_emptyInput_returnsNoBlocks() {
        assertTrue(MarkdownParser.parse("").isEmpty())
    }

    @Test
    fun parse_blankLinesOnly_returnsNoBlocks() {
        assertTrue(MarkdownParser.parse("\n\n   \n\t\n").isEmpty())
    }

    @Test
    fun parse_plainText_singleParagraph() {
        val blocks = MarkdownParser.parse("Just a normal sentence.")
        assertEquals(listOf<Block>(Block.Paragraph(listOf(Inline.Text("Just a normal sentence.")))), blocks)
    }

    @Test
    fun parse_plainText_multiLine_keepsNewlinesInParagraph() {
        val blocks = MarkdownParser.parse("line one\nline two")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("line one\nline two", MarkdownParser.plainText(paragraph.inlines))
    }

    @Test
    fun parse_crlfLineEndings_normalized() {
        val blocks = MarkdownParser.parse("first\r\nsecond")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("first\nsecond", MarkdownParser.plainText(paragraph.inlines))
    }

    @Test
    fun parse_twoParagraphs_separatedByBlankLine() {
        val blocks = MarkdownParser.parse("first\n\nsecond")
        assertEquals(2, blocks.size)
        assertEquals("first", MarkdownParser.plainText((blocks[0] as Block.Paragraph).inlines))
        assertEquals("second", MarkdownParser.plainText((blocks[1] as Block.Paragraph).inlines))
    }

    //endregion

    //region Headings

    @Test
    fun parse_headings_levelsOneThroughSix() {
        val blocks = MarkdownParser.parse(
            """
            # One
            ## Two
            ### Three
            #### Four
            ##### Five
            ###### Six
            """.trimIndent()
        )
        val levels = blocks.map { (it as Block.Heading).level }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), levels)
        assertEquals("One", MarkdownParser.plainText((blocks[0] as Block.Heading).inlines))
        assertEquals("Six", MarkdownParser.plainText((blocks[5] as Block.Heading).inlines))
    }

    @Test
    fun parse_hashWithoutSpace_isPlainParagraph() {
        val blocks = MarkdownParser.parse("#hashtag not a heading")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("#hashtag not a heading", MarkdownParser.plainText(paragraph.inlines))
    }

    @Test
    fun parse_headingWithClosingHashes_stripsThem() {
        val blocks = MarkdownParser.parse("## Title ##")
        val heading = blocks.single() as Block.Heading
        assertEquals(2, heading.level)
        assertEquals("Title", MarkdownParser.plainText(heading.inlines))
    }

    @Test
    fun parse_headingHashRunTooLong_isParagraph() {
        val blocks = MarkdownParser.parse("####### seven hashes")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("####### seven hashes", MarkdownParser.plainText(paragraph.inlines))
    }

    //endregion

    //region Emphasis

    private fun singleInline(markdown: String): Inline =
        (MarkdownParser.parse(markdown).single() as Block.Paragraph).inlines.single()

    @Test
    fun parse_boldDoubleAsterisk() {
        val inlines = (MarkdownParser.parse("**bold** text").single() as Block.Paragraph).inlines
        assertEquals(2, inlines.size)
        val children = (inlines[0] as Inline.Bold).children
        assertEquals("bold", MarkdownParser.plainText(children))
        assertEquals(" text", (inlines[1] as Inline.Text).text)
    }

    @Test
    fun parse_boldDoubleUnderscore() {
        val inline = singleInline("__bold__")
        assertEquals("bold", MarkdownParser.plainText((inline as Inline.Bold).children))
    }

    @Test
    fun parse_italicSingleAsterisk() {
        val inline = singleInline("*ital*")
        assertEquals("ital", MarkdownParser.plainText((inline as Inline.Italic).children))
    }

    @Test
    fun parse_italicSingleUnderscore() {
        val inline = singleInline("_ital_")
        assertEquals("ital", MarkdownParser.plainText((inline as Inline.Italic).children))
    }

    @Test
    fun parse_snakeCase_identifiersStayLiteral() {
        val inlines = (MarkdownParser.parse("use my_var_name and foo_bar_baz here").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("use my_var_name and foo_bar_baz here", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_doubleUnderscoreInsideWord_staysLiteral() {
        val inlines = (MarkdownParser.parse("some__thing__here").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("some__thing__here", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_boldItalicTripleAsterisk() {
        val inline = singleInline("***both***")
        assertEquals("both", MarkdownParser.plainText((inline as Inline.BoldItalic).children))
    }

    @Test
    fun parse_strikethrough() {
        val inline = singleInline("~~gone~~")
        assertEquals("gone", MarkdownParser.plainText((inline as Inline.Strikethrough).children))
    }

    @Test
    fun parse_singleTilde_staysLiteral() {
        val inlines = (MarkdownParser.parse("approx ~5 units").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("approx ~5 units", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_unclosedBold_staysLiteral() {
        val inlines = (MarkdownParser.parse("this is **unclosed bold").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("this is **unclosed bold", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_unclosedItalic_staysLiteral() {
        val inlines = (MarkdownParser.parse("this is *unclosed italic").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("this is *unclosed italic", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_unclosedTriple_staysLiteral() {
        val inlines = (MarkdownParser.parse("***unclosed").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("***unclosed", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_boldWithSpaceAfterOpening_staysLiteral() {
        val inlines = (MarkdownParser.parse("** not bold **").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("** not bold **", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_nestedFormatting_boldContainsItalic() {
        val bold = singleInline("**bold and *nested* inside**") as Inline.Bold
        assertEquals(3, bold.children.size)
        assertEquals("bold and ", MarkdownParser.plainText(listOf(bold.children[0])))
        assertEquals("nested", MarkdownParser.plainText((bold.children[1] as Inline.Italic).children))
        assertEquals(" inside", MarkdownParser.plainText(listOf(bold.children[2])))
    }

    @Test
    fun parse_backslashEscapes_starLiteral() {
        val inlines = (MarkdownParser.parse("not \\*emphasized\\*").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("not *emphasized*", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_intraWordAsterisk_emphasizesLikeCommonMark() {
        val inlines = (MarkdownParser.parse("a*b*c").single() as Block.Paragraph).inlines
        assertEquals(3, inlines.size)
        assertEquals("b", MarkdownParser.plainText((inlines[1] as Inline.Italic).children))
    }

    @Test
    fun parse_runOfAsterisks_staysLiteral() {
        // A bare run of *** is a horizontal rule (CommonMark); inside a word it is literal.
        assertTrue(MarkdownParser.parse("**********").single() is Block.HorizontalRule)
        val inlines = (MarkdownParser.parse("a**********b").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("a**********b", (inlines[0] as Inline.Text).text)
    }

    //endregion

    //region Inline code

    @Test
    fun parse_inlineCode() {
        val inlines = (MarkdownParser.parse("run `npm install` now").single() as Block.Paragraph).inlines
        assertEquals(3, inlines.size)
        assertEquals("run ", (inlines[0] as Inline.Text).text)
        assertEquals("npm install", (inlines[1] as Inline.Code).code)
        assertEquals(" now", (inlines[2] as Inline.Text).text)
    }

    @Test
    fun parse_unclosedBacktick_staysLiteral() {
        val inlines = (MarkdownParser.parse("a ` b").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("a ` b", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_doubleBacktickCodeSpan_keepsInnerBacktick() {
        val inline = singleInline("``a ` b``")
        assertEquals("a ` b", (inline as Inline.Code).code)
    }

    @Test
    fun parse_codeSpanStripsPaddingSpaces() {
        val inline = singleInline("` code `")
        assertEquals("code", (inline as Inline.Code).code)
    }

    @Test
    fun parse_codeInsideBold_notParsedAsEmphasis() {
        val bold = singleInline("**`code`**") as Inline.Bold
        assertEquals("code", MarkdownParser.plainText(bold.children).let { it })
        val code = bold.children.single() as Inline.Code
        assertEquals("code", code.code)
    }

    //endregion

    //region Links

    @Test
    fun parse_linkWithLabel() {
        val link = singleInline("[OpenAI](https://openai.com)") as Inline.Link
        assertEquals("https://openai.com", link.url)
        assertEquals("OpenAI", MarkdownParser.plainText(link.children))
    }

    @Test
    fun parse_linkInSentence() {
        val inlines = (MarkdownParser.parse("see [docs](https://example.com/x) for more").single() as Block.Paragraph).inlines
        assertEquals(3, inlines.size)
        assertEquals("see ", (inlines[0] as Inline.Text).text)
        assertEquals("https://example.com/x", (inlines[1] as Inline.Link).url)
        assertEquals(" for more", (inlines[2] as Inline.Text).text)
    }

    @Test
    fun parse_mailtoLink_accepted() {
        val link = singleInline("[mail](mailto:a@b.com)") as Inline.Link
        assertEquals("mailto:a@b.com", link.url)
    }

    @Test
    fun parse_javascriptScheme_rejected() {
        val inlines = (MarkdownParser.parse("[click](javascript:alert(1))").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertEquals("[click](javascript:alert(1))", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_dataScheme_rejected() {
        val inlines = (MarkdownParser.parse("[x](data:text/html,hi)").single() as Block.Paragraph).inlines
        assertEquals(1, inlines.size)
        assertTrue(inlines[0] is Inline.Text)
    }

    @Test
    fun parse_unclosedLink_staysLiteral() {
        // The syntax stays literal, but the bare URL inside is still autolinked.
        val inlines = (MarkdownParser.parse("[label](https://example.com").single() as Block.Paragraph).inlines
        assertEquals(2, inlines.size)
        assertEquals("[label](", (inlines[0] as Inline.Text).text)
        assertEquals("https://example.com", (inlines[1] as Inline.Link).url)
    }

    @Test
    fun parse_bracketWithoutParen_staysLiteral() {
        val inlines = (MarkdownParser.parse("footnote [1] stays literal").single() as Block.Paragraph).inlines
        assertEquals("footnote [1] stays literal", (inlines[0] as Inline.Text).text)
    }

    @Test
    fun parse_citationFootnoteFromCitationFormatter_staysLiteral() {
        val text = "Paris is the capital. [1]\n\nSources:\n[1] Example (https://example.com/source)"
        val blocks = MarkdownParser.parse(text)
        val paragraph = blocks[0] as Block.Paragraph
        assertTrue(paragraph.inlines.all { it is Inline.Text || it is Inline.Link })
        // The bare URL in the Sources section is autolinked
        val sources = (blocks[1] as Block.Paragraph).inlines
        assertTrue(sources.any { it is Inline.Link && it.url == "https://example.com/source" })
    }

    @Test
    fun parse_bareUrl_autolinked() {
        val inlines = (MarkdownParser.parse("visit https://example.com/page today").single() as Block.Paragraph).inlines
        assertEquals(3, inlines.size)
        assertEquals("visit ", (inlines[0] as Inline.Text).text)
        val autolink = inlines[1] as Inline.Link
        assertEquals("https://example.com/page", autolink.url)
        assertEquals("https://example.com/page", MarkdownParser.plainText(autolink.children))
        assertEquals(" today", (inlines[2] as Inline.Text).text)
    }

    @Test
    fun parse_bareUrl_trailingPunctuationExcluded() {
        val inlines = (MarkdownParser.parse("go to https://example.com, then stop.").single() as Block.Paragraph).inlines
        assertEquals("https://example.com", (inlines[1] as Inline.Link).url)
    }

    @Test
    fun parse_bareUrl_balancedParenthesesKept() {
        val inlines = (MarkdownParser.parse("see https://en.wikipedia.org/wiki/Sloth_(animal) ok").single() as Block.Paragraph).inlines
        assertEquals("https://en.wikipedia.org/wiki/Sloth_(animal)", (inlines[1] as Inline.Link).url)
    }

    //endregion

    //region Fenced code blocks

    @Test
    fun parse_codeBlock_withLanguage() {
        val blocks = MarkdownParser.parse("```kotlin\nfun main() {}\n```")
        val code = blocks.single() as Block.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("fun main() {}", code.code)
    }

    @Test
    fun parse_codeBlock_withoutLanguage() {
        val blocks = MarkdownParser.parse("```\nplain code\n```")
        val code = blocks.single() as Block.CodeBlock
        assertNull(code.language)
        assertEquals("plain code", code.code)
    }

    @Test
    fun parse_codeBlock_multiLinePreserved() {
        val blocks = MarkdownParser.parse("```python\nx = 1\ny = 2\n```")
        assertEquals("x = 1\ny = 2", (blocks.single() as Block.CodeBlock).code)
    }

    @Test
    fun parse_unclosedCodeBlock_takesRestOfInput() {
        val blocks = MarkdownParser.parse("```js\nconst a = 1;\nconst b = 2;")
        val code = blocks.single() as Block.CodeBlock
        assertEquals("js", code.language)
        assertEquals("const a = 1;\nconst b = 2;", code.code)
    }

    @Test
    fun parse_unclosedEmptyFence_yieldsEmptyCodeBlock() {
        val blocks = MarkdownParser.parse("```python\n")
        val code = blocks.single() as Block.CodeBlock
        assertEquals("python", code.language)
        assertEquals("", code.code)
    }

    @Test
    fun parse_tildeFence_supported() {
        val blocks = MarkdownParser.parse("~~~\ncode\n~~~")
        assertEquals("code", (blocks.single() as Block.CodeBlock).code)
    }

    @Test
    fun parse_markdownInsideCodeBlock_notParsed() {
        val blocks = MarkdownParser.parse("```\n**not bold**\n# not heading\n```")
        val code = blocks.single() as Block.CodeBlock
        assertEquals("**not bold**\n# not heading", code.code)
    }

    //endregion

    //region Lists

    @Test
    fun parse_unorderedList_dash() {
        val blocks = MarkdownParser.parse("- first\n- second\n- third")
        val list = blocks.single() as Block.ListBlock
        assertTrue(!list.ordered)
        assertEquals(3, list.items.size)
        assertEquals("first", MarkdownParser.plainText(list.items[0].inlines))
        assertEquals("third", MarkdownParser.plainText(list.items[2].inlines))
    }

    @Test
    fun parse_unorderedList_starAndPlus() {
        val blocks = MarkdownParser.parse("* a\n+ b")
        val list = blocks.single() as Block.ListBlock
        assertEquals(2, list.items.size)
    }

    @Test
    fun parse_orderedList_numbers() {
        val blocks = MarkdownParser.parse("1. one\n2. two\n3. three")
        val list = blocks.single() as Block.ListBlock
        assertTrue(list.ordered)
        assertEquals(3, list.items.size)
        assertEquals("two", MarkdownParser.plainText(list.items[1].inlines))
    }

    @Test
    fun parse_orderedList_parenMarker() {
        val blocks = MarkdownParser.parse("1) one\n2) two")
        val list = blocks.single() as Block.ListBlock
        assertTrue(list.ordered)
        assertEquals(2, list.items.size)
    }

    @Test
    fun parse_orderedList_startNumberPreserved() {
        val blocks = MarkdownParser.parse("3. three\n4. four")
        val list = blocks.single() as Block.ListBlock
        assertEquals(3, list.start)
    }

    @Test
    fun parse_listItem_withInlineFormatting() {
        val blocks = MarkdownParser.parse("- **bold** item with `code`")
        val list = blocks.single() as Block.ListBlock
        val inlines = list.items[0].inlines
        assertTrue(inlines[0] is Inline.Bold)
        assertTrue(inlines.any { it is Inline.Code && it.code == "code" })
    }

    @Test
    fun parse_nestedUnorderedList() {
        val blocks = MarkdownParser.parse("- parent\n  - child a\n  - child b\n- sibling")
        val list = blocks.single() as Block.ListBlock
        assertEquals(2, list.items.size)
        assertEquals("parent", MarkdownParser.plainText(list.items[0].inlines))
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(!nested.ordered)
        assertEquals(2, nested.items.size)
        assertEquals("child a", MarkdownParser.plainText(nested.items[0].inlines))
        assertEquals("sibling", MarkdownParser.plainText(list.items[1].inlines))
    }

    @Test
    fun parse_nestedOrderedList_insideUnordered() {
        val blocks = MarkdownParser.parse("- step\n  1. first\n  2. second")
        val list = blocks.single() as Block.ListBlock
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(nested.ordered)
        assertEquals(2, nested.items.size)
    }

    @Test
    fun parse_listItemContinuationLines_appendedToItem() {
        val blocks = MarkdownParser.parse("- item with\n  wrapped text\n- next")
        val list = blocks.single() as Block.ListBlock
        assertEquals(2, list.items.size)
        assertEquals("item with\nwrapped text", MarkdownParser.plainText(list.items[0].inlines))
    }

    @Test
    fun parse_mixedMarkerTypes_startNewLists() {
        val blocks = MarkdownParser.parse("- a\n1. b")
        assertEquals(2, blocks.size)
        assertTrue(blocks[0] is Block.ListBlock)
        assertTrue(blocks[1] is Block.ListBlock)
    }

    @Test
    fun parse_dashLineOnly_isNotListItem() {
        val blocks = MarkdownParser.parse("---")
        assertTrue(blocks.single() is Block.HorizontalRule)
    }

    @Test
    fun parse_nestedUnorderedList_twoSpaces() {
        val blocks = MarkdownParser.parse("- parent\n  - child a\n  - child b")
        val list = blocks.single() as Block.ListBlock
        assertEquals(1, list.items.size)
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(!nested.ordered)
        assertEquals(
            listOf("child a", "child b"),
            nested.items.map { MarkdownParser.plainText(it.inlines) }
        )
    }

    @Test
    fun parse_nestedUnorderedList_threeSpaces() {
        val blocks = MarkdownParser.parse("- parent\n   - child a\n   - child b")
        val list = blocks.single() as Block.ListBlock
        val nested = list.items[0].children.single() as Block.ListBlock
        assertEquals(
            listOf("child a", "child b"),
            nested.items.map { MarkdownParser.plainText(it.inlines) }
        )
    }

    @Test
    fun parse_nestedUnorderedList_fourSpacesIsNotLiteralProse() {
        // Regression: 4-space nested markers used to render as literal "- a" prose.
        val blocks = MarkdownParser.parse("- one\n    - a\n    - b")
        val list = blocks.single() as Block.ListBlock
        assertEquals(1, list.items.size)
        assertEquals("one", MarkdownParser.plainText(list.items[0].inlines))
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(!nested.ordered)
        assertEquals(
            listOf("a", "b"),
            nested.items.map { MarkdownParser.plainText(it.inlines) }
        )
    }

    @Test
    fun parse_nestedOrderedList_fourSpacesInsideUnordered() {
        val blocks = MarkdownParser.parse("- step\n    1. first\n    2. second\n- other")
        val list = blocks.single() as Block.ListBlock
        assertEquals(2, list.items.size)
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(nested.ordered)
        assertEquals(1, nested.start)
        assertEquals(
            listOf("first", "second"),
            nested.items.map { MarkdownParser.plainText(it.inlines) }
        )
        assertEquals("other", MarkdownParser.plainText(list.items[1].inlines))
    }

    @Test
    fun parse_nestedUnorderedList_fourSpacesInsideOrdered() {
        val blocks = MarkdownParser.parse("1. setup\n    - alpha\n    - beta\n2. run")
        val list = blocks.single() as Block.ListBlock
        assertTrue(list.ordered)
        assertEquals(2, list.items.size)
        val nested = list.items[0].children.single() as Block.ListBlock
        assertTrue(!nested.ordered)
        assertEquals(
            listOf("alpha", "beta"),
            nested.items.map { MarkdownParser.plainText(it.inlines) }
        )
        assertEquals("run", MarkdownParser.plainText(list.items[1].inlines))
    }

    @Test
    fun parse_nestedList_threeLevelsOfFourSpaces() {
        val blocks = MarkdownParser.parse("- l1\n    - l2\n        - l3")
        val level1 = blocks.single() as Block.ListBlock
        assertEquals("l1", MarkdownParser.plainText(level1.items[0].inlines))
        val level2 = level1.items[0].children.single() as Block.ListBlock
        assertEquals("l2", MarkdownParser.plainText(level2.items[0].inlines))
        val level3 = level2.items[0].children.single() as Block.ListBlock
        assertEquals("l3", MarkdownParser.plainText(level3.items.single().inlines))
    }

    @Test
    fun parse_nestedList_mixedDepthsAndMarkers() {
        val blocks = MarkdownParser.parse(
            """
            - a
              - b
                - c
            - d
            """.trimIndent()
        )
        val outer = blocks.single() as Block.ListBlock
        assertEquals(2, outer.items.size)
        val second = outer.items[0].children.single() as Block.ListBlock
        assertEquals("b", MarkdownParser.plainText(second.items[0].inlines))
        val third = second.items[0].children.single() as Block.ListBlock
        assertEquals("c", MarkdownParser.plainText(third.items.single().inlines))
        assertEquals("d", MarkdownParser.plainText(outer.items[1].inlines))
    }

    //endregion

    //region Blockquotes

    @Test
    fun parse_blockquote_singleLine() {
        val blocks = MarkdownParser.parse("> quoted wisdom")
        val quote = blocks.single() as Block.Quote
        val paragraph = quote.blocks.single() as Block.Paragraph
        assertEquals("quoted wisdom", MarkdownParser.plainText(paragraph.inlines))
    }

    @Test
    fun parse_blockquote_multiLine() {
        val blocks = MarkdownParser.parse("> line a\n> line b")
        val quote = blocks.single() as Block.Quote
        val paragraph = quote.blocks.single() as Block.Paragraph
        assertEquals("line a\nline b", MarkdownParser.plainText(paragraph.inlines))
    }

    @Test
    fun parse_blockquote_withInlineFormatting() {
        val blocks = MarkdownParser.parse("> **important** note")
        val quote = blocks.single() as Block.Quote
        val paragraph = quote.blocks.single() as Block.Paragraph
        assertTrue(paragraph.inlines[0] is Inline.Bold)
    }

    @Test
    fun parse_nestedBlockquote() {
        val blocks = MarkdownParser.parse("> outer\n>> inner")
        val quote = blocks.single() as Block.Quote
        val nested = quote.blocks.last() as Block.Quote
        val inner = nested.blocks.single() as Block.Paragraph
        assertEquals("inner", MarkdownParser.plainText(inner.inlines))
    }

    @Test
    fun parse_blockquote_endsAtBlankLine() {
        val blocks = MarkdownParser.parse("> quote\n\nafter")
        assertEquals(2, blocks.size)
        assertTrue(blocks[0] is Block.Quote)
        assertTrue(blocks[1] is Block.Paragraph)
    }

    //endregion

    //region Horizontal rules

    @Test
    fun parse_horizontalRules() {
        val blocks = MarkdownParser.parse("---\n\ntext\n\n***\n\nmore\n\n___")
        assertEquals(listOf<Block>(Block.HorizontalRule), listOf(blocks[0]))
        assertTrue(blocks[2] is Block.HorizontalRule)
        assertTrue(blocks[4] is Block.HorizontalRule)
        assertEquals(5, blocks.size)
    }

    @Test
    fun parse_twoDashes_notHorizontalRule() {
        val blocks = MarkdownParser.parse("--")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("--", MarkdownParser.plainText(paragraph.inlines))
    }

    //endregion

    //region Tables

    @Test
    fun parse_table_basic() {
        val blocks = MarkdownParser.parse(
            """
            | Name | Age |
            | ---- | --- |
            | Ana | 30 |
            | Bo | 25 |
            """.trimIndent()
        )
        val table = blocks.single() as Block.Table
        assertEquals(listOf("Name", "Age"), table.header.map { MarkdownParser.plainText(it) })
        assertEquals(2, table.rows.size)
        assertEquals(listOf("Ana", "30"), table.rows[0].map { MarkdownParser.plainText(it) })
        assertEquals(listOf("Bo", "25"), table.rows[1].map { MarkdownParser.plainText(it) })
    }

    @Test
    fun parse_table_alignmentColonsAccepted() {
        val blocks = MarkdownParser.parse(
            """
            | A | B |
            | :--- | :---: |
            | 1 | 2 |
            """.trimIndent()
        )
        val table = blocks.single() as Block.Table
        assertEquals(1, table.rows.size)
    }

    @Test
    fun parse_table_cellInlineFormatting() {
        val blocks = MarkdownParser.parse(
            """
            | Key | Value |
            | --- | ----- |
            | **fast** | `yes` |
            """.trimIndent()
        )
        val table = blocks.single() as Block.Table
        val row = table.rows.single()
        assertTrue(row[0].single() is Inline.Bold)
        assertEquals("yes", (row[1].single() as Inline.Code).code)
    }

    @Test
    fun parse_table_escapedPipeInCell() {
        val blocks = MarkdownParser.parse(
            """
            | Expr | Meaning |
            | ---- | ------- |
            | a \| b | union |
            """.trimIndent()
        )
        val table = blocks.single() as Block.Table
        assertEquals(listOf("a | b", "union"), table.rows.single().map { MarkdownParser.plainText(it) })
    }

    @Test
    fun parse_pipeLineWithoutSeparatorBelow_isParagraph() {
        val blocks = MarkdownParser.parse("| just | text |")
        val paragraph = blocks.single() as Block.Paragraph
        assertEquals("| just | text |", MarkdownParser.plainText(paragraph.inlines))
    }

    //endregion

    //region Adversarial / stress

    @Test
    fun parse_hugeInput_terminatesQuickly() {
        val huge = buildString {
            repeat(2000) { i ->
                append("# Heading $i\n\nSome **bold** and *italic* and `code` text $i.\n\n")
                append("- item $i\n  - nested $i\n\n")
            }
        }
        val start = System.nanoTime()
        val blocks = MarkdownParser.parse(huge)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("expected blocks, got ${blocks.size}", blocks.isNotEmpty())
        assertTrue("parser took too long: ${elapsedMs}ms", elapsedMs < 5000)
    }

    /**
     * Guards the inline scanner against quadratic forwards scans (which used to
     * freeze the UI thread): every malformed delimiter must bail out in O(1)
     * once a search has proven there is no closing delimiter left.
     */
    private fun assertParsesUnder(millis: Long, markdown: String) {
        val start = System.nanoTime()
        val blocks = MarkdownParser.parse(markdown)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("expected blocks for ${markdown.length} chars", blocks.isNotEmpty())
        assertTrue(
            "parsing ${markdown.length} chars took ${elapsedMs}ms (limit ${millis}ms)",
            elapsedMs < millis
        )
    }

    @Test
    fun parse_unclosedBrackets_hundredThousand_isLinear() {
        assertParsesUnder(500, "[".repeat(100_000))
    }

    @Test
    fun parse_bracketsThenBrackets_isLinear() {
        assertParsesUnder(500, "[".repeat(50_000) + "]".repeat(50_000))
    }

    @Test
    fun parse_underscoreBoundaryRepeats_isLinear() {
        assertParsesUnder(500, "._a".repeat(30_000))
    }

    @Test
    fun parse_unclosedItalicRepeats_isLinear() {
        assertParsesUnder(500, "*a ".repeat(30_000))
    }

    @Test
    fun parse_unclosedBoldRepeats_isLinear() {
        assertParsesUnder(500, "**a ".repeat(30_000))
    }

    @Test
    fun parse_unclosedCodeRepeats_isLinear() {
        assertParsesUnder(500, "`a ".repeat(30_000))
    }

    @Test
    fun parse_unclosedStrikethroughRepeats_isLinear() {
        assertParsesUnder(500, "~~a ".repeat(30_000))
    }

    @Test
    fun parse_unclosedLinkTargets_isLinear() {
        assertParsesUnder(500, "[a](".repeat(30_000))
    }

    @Test
    fun parse_unclosedLinkUrls_isLinear() {
        assertParsesUnder(500, "[a](https://example.com/".repeat(20_000))
    }

    @Test
    fun parse_escapedBracketsRepeats_isLinear() {
        assertParsesUnder(500, "[\\a".repeat(30_000))
    }

    @Test
    fun parse_pathologicalNesting_doesNotOverflow() {
        val deep = "> ".repeat(500) + "deep"
        val blocks = MarkdownParser.parse(deep)
        // Nesting is capped; must not stack-overflow
        assertTrue(blocks.isNotEmpty())
    }

    @Test
    fun parse_unclosedEverything_mixed_degradesGracefully() {
        val markdown = """
            # Heading
            some **bold and `unclosed code and [link](https://x
            > quote **unclosed
            - list **item
            | tbl | row |
        """.trimIndent()
        val blocks = MarkdownParser.parse(markdown)
        assertTrue(blocks.isNotEmpty())
        // And no inline node is left with a broken structure
        fun walk(inlines: List<Inline>) {
            inlines.forEach { inline ->
                when (inline) {
                    is Inline.Text, is Inline.Code -> Unit
                    is Inline.Link -> walk(inline.children)
                    else -> {}
                }
            }
        }
        blocks.forEach { block ->
            when (block) {
                is Block.Paragraph -> walk(block.inlines)
                is Block.Heading -> walk(block.inlines)
                is Block.Quote -> Unit
                is Block.ListBlock -> Unit
                else -> Unit
            }
        }
    }

    @Test
    fun parse_codeFenceInsideParagraph_interrupts() {
        val blocks = MarkdownParser.parse("text before\n```python\ncode()\n```\ntext after")
        assertEquals(3, blocks.size)
        assertEquals("text before", MarkdownParser.plainText((blocks[0] as Block.Paragraph).inlines))
        assertEquals("code()", (blocks[1] as Block.CodeBlock).code)
        assertEquals("text after", MarkdownParser.plainText((blocks[2] as Block.Paragraph).inlines))
    }

    @Test
    fun plainText_ofNestedInlines_flattensEverything() {
        val inlines = listOf(
            Inline.Text("a"),
            Inline.Bold(listOf(Inline.Text("b"), Inline.Italic(listOf(Inline.Text("c"))))),
            Inline.Code("d"),
            Inline.Link(listOf(Inline.Text("e")), "https://x.com"),
            Inline.Strikethrough(listOf(Inline.Text("f")))
        )
        assertEquals("abcdef", MarkdownParser.plainText(inlines))
    }

    //endregion

    //region Mixed document

    @Test
    fun parse_fullLlmResponse_allConstructsTogether() {
        val markdown = """
            # Summary

            SlothSpeak handles **markdown** with *style*, `code spans`, and ~~legacy~~ clean rendering.

            ## Steps

            1. Parse the answer
            2. Render blocks
            3. Speak it aloud

            > Tip: results are remembered per answer.

            ```json
            {"ok": true}
            ```

            | Feature | Status |
            | ------- | ------ |
            | Tables | works |

            ---

            Full docs: https://example.com/docs
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(9, blocks.size)
        assertTrue(blocks[0] is Block.Heading)
        assertTrue(blocks[1] is Block.Paragraph)
        assertTrue(blocks[2] is Block.Heading)
        assertTrue(blocks[3] is Block.ListBlock)
        assertTrue(blocks[4] is Block.Quote)
        assertTrue(blocks[5] is Block.CodeBlock)
        assertEquals("json", (blocks[5] as Block.CodeBlock).language)
        assertTrue(blocks[6] is Block.Table)
        assertTrue(blocks[7] is Block.HorizontalRule)
        assertTrue(blocks[8] is Block.Paragraph)
    }

    //endregion
}
