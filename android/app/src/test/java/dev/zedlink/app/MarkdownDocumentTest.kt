package dev.zedlink.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownDocumentTest {
    @Test fun preservesParagraphsAndNestedListMarkers() {
        assertEquals(listOf(
            MarkdownBlock.Paragraph("Intro\ncontinued"),
            MarkdownBlock.Heading(2, "List"),
            MarkdownBlock.Item("•", 0, "**Bold**"),
            MarkdownBlock.Item("•", 2, "Nested `code`"),
            MarkdownBlock.Item("1.", 0, "First"),
            MarkdownBlock.Paragraph("Final paragraph")
        ), MarkdownDocument.parse("Intro\ncontinued\n\n## List\n- **Bold**\n  - Nested `code`\n1. First\n\nFinal paragraph"))
    }
    @Test fun buildsAlignedTablesWithoutLosingEmptyOrEscapedCells() {
        val table = MarkdownDocument.parse("| Feature | Status | Notes |\n| :--- | :---: | ---: |\n| Bullets | ✅ | a\\|b |\n| Files | | `x|y` |").single() as MarkdownBlock.Table
        assertEquals(listOf("Feature", "Status", "Notes"), table.headers)
        assertEquals(listOf(ColumnAlignment.LEADING, ColumnAlignment.CENTER, ColumnAlignment.TRAILING), table.alignments)
        assertEquals(listOf(listOf("Bullets", "✅", "a|b"), listOf("Files", "", "`x|y`")), table.rows)
    }
    @Test fun keepsStreamingCodeAndLiteralMarkdownInFences() {
        assertEquals(listOf(MarkdownBlock.Code("rust", "- literal\n| not a table |")), MarkdownDocument.parse("```rust\n- literal\n| not a table |"))
        assertEquals(listOf(MarkdownBlock.Code("", "hello"), MarkdownBlock.Paragraph("After")), MarkdownDocument.parse("~~~\nhello\n~~~\nAfter"))
    }
    @Test fun malformedTableRemainsReadableAndListContinuationStaysWithItem() {
        assertTrue(MarkdownDocument.parse("a | b\n-- | nope").single() is MarkdownBlock.Paragraph)
        assertEquals(listOf(MarkdownBlock.Item("•", 0, "long\ncontinued"), MarkdownBlock.Item("•", 0, "next")), MarkdownDocument.parse("- long\n  continued\n- next"))
    }
    @Test fun splitsIndentedFencedCodeInsideListItemsAndDedentsCode() {
        val md = "1. Deploy Worker:\n   ```bash\n   npx wrangler login\n   bash tools/fcm-relay/deploy.sh\n   ```\n   *(Or paste `worker.js`)*\n2. Next step"
        assertEquals(
            listOf(
                MarkdownBlock.Item("1.", 0, "Deploy Worker:"),
                MarkdownBlock.Code("bash", "npx wrangler login\nbash tools/fcm-relay/deploy.sh"),
                MarkdownBlock.Paragraph("   *(Or paste `worker.js`)*"),
                MarkdownBlock.Item("2.", 0, "Next step"),
            ),
            MarkdownDocument.parse(md),
        )
    }

    @Test fun highlightsInlineCodeAndSupportsMultilineBoldAndStrikethrough() {
        val codeBg = Color(0xFF2B2D30)
        val styled = inlineMarkdown(
            "Use `**literal**` with **multi\nline bold** and ~~old\ntext~~.",
            codeBackground = codeBg,
        )
        assertEquals("Use **literal** with multi\nline bold and old\ntext.", styled.text)
        assertTrue(styled.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && it.item.background == codeBg })
        assertTrue(styled.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(styled.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })

        // Double-underscore identifiers across lines must NOT be stripped or bolded.
        val dunder = inlineMarkdown("Call FOO__BAR\nand BAZ__QUX with __real bold__.")
        assertEquals("Call FOO__BAR\nand BAZ__QUX with real bold.", dunder.text)
        assertEquals(1, dunder.spanStyles.count { it.item.fontWeight == FontWeight.Bold })
    }
}
