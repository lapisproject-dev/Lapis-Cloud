package network.lapis.cloud.server.pdf

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition

/** All text of a PDF with every run of whitespace (wrapping included) reduced to one space. */
internal fun pdfText(bytes: ByteArray): String =
    Loader
        .loadPDF(bytes)
        .use { PDFTextStripper().getText(it) }
        .replace(Regex("\\s+"), " ")
        .trim()

/** The text of each page on its own. */
internal fun pdfPageTexts(bytes: ByteArray): List<String> =
    Loader.loadPDF(bytes).use { doc ->
        (1..doc.numberOfPages).map { page ->
            PDFTextStripper()
                .apply {
                    startPage = page
                    endPage = page
                }.getText(doc)
                .trim()
        }
    }

/** The largest distance of a glyph's right edge from the left page edge, over the whole document. */
internal fun pdfRightmostGlyphEdge(bytes: ByteArray): Float {
    var rightmost = 0f
    Loader.loadPDF(bytes).use { doc ->
        object : PDFTextStripper() {
            override fun writeString(
                text: String,
                textPositions: MutableList<TextPosition>,
            ) {
                textPositions.forEach { rightmost = maxOf(rightmost, it.xDirAdj + it.widthDirAdj) }
                super.writeString(text, textPositions)
            }
        }.getText(doc)
    }
    return rightmost
}
