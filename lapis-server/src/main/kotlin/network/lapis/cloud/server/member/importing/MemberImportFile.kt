package network.lapis.cloud.server.member.importing

import network.lapis.cloud.server.bootstrap.CsvLimitExceeded
import network.lapis.cloud.server.bootstrap.CsvLimitKind
import network.lapis.cloud.server.bootstrap.DelimitedCsvParser
import network.lapis.cloud.server.bootstrap.ParseLimits
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportFileError
import network.lapis.cloud.shared.domain.MemberImportLimits
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** A refused file. Value-free on purpose: neither the message nor the code ever holds file content. */
internal class MemberImportFileRejected(
    val error: MemberImportFileError,
) : RuntimeException("member import file rejected: $error")

internal data class DecodedFile(
    val text: String,
    val encoding: MemberImportEncoding,
    /** `true` when UTF-8 failed and Windows-1252 was chosen without the user asking for it. */
    val guessed: Boolean,
)

internal data class ImportRecord(
    /** 1-based position among the data rows (blank lines counted), so it matches the line in the source file. */
    val recordNumber: Int,
    val cells: List<String>,
)

internal data class ParsedTable(
    val headers: List<String>,
    val rows: List<ImportRecord>,
)

private val SEPARATORS = charArrayOf(';', ',', '\t')

private fun startsWith(
    bytes: ByteArray,
    prefix: IntArray,
): Boolean = bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }

private fun strictDecode(
    bytes: ByteArray,
    charset: Charset,
): String? =
    try {
        charset
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        null
    }

/** Bytes to text: strict UTF-8, else Windows-1252 (reported), never a replacement character. Throws [MemberImportFileRejected]. */
internal fun decodeImportFile(
    bytes: ByteArray,
    requested: MemberImportEncoding?,
): DecodedFile {
    fun reject(error: MemberImportFileError): Nothing = throw MemberImportFileRejected(error)
    if (bytes.isEmpty()) reject(MemberImportFileError.EMPTY)
    if (bytes.size > MemberImportLimits.MAX_BYTES) reject(MemberImportFileError.FILE_TOO_LARGE)
    // ZIP (also every XLSX/ODS) and the old OLE2 Excel container.
    val zip =
        startsWith(bytes = bytes, prefix = intArrayOf(0x50, 0x4B, 0x03, 0x04)) ||
            startsWith(bytes = bytes, prefix = intArrayOf(0x50, 0x4B, 0x05, 0x06))
    if (zip || startsWith(bytes = bytes, prefix = intArrayOf(0xD0, 0xCF, 0x11, 0xE0))) reject(MemberImportFileError.XLSX_NOT_SUPPORTED)
    if (startsWith(bytes = bytes, prefix = intArrayOf(0xFF, 0xFE)) ||
        startsWith(bytes = bytes, prefix = intArrayOf(0xFE, 0xFF)) ||
        startsWith(bytes = bytes, prefix = intArrayOf(0x00, 0x00, 0xFE, 0xFF))
    ) {
        reject(MemberImportFileError.UNSUPPORTED_ENCODING)
    }
    if (startsWith(bytes = bytes, prefix = intArrayOf(0x25, 0x50, 0x44, 0x46)) ||
        bytes.any { it == 0.toByte() }
    ) {
        reject(MemberImportFileError.BINARY)
    }

    val utf8 = if (requested != MemberImportEncoding.WINDOWS_1252) strictDecode(bytes = bytes, charset = Charsets.UTF_8) else null
    val decoded =
        if (utf8 != null) {
            DecodedFile(text = utf8.removePrefix("\uFEFF"), encoding = MemberImportEncoding.UTF_8, guessed = false)
        } else {
            if (requested == MemberImportEncoding.UTF_8) reject(MemberImportFileError.UNSUPPORTED_ENCODING)
            val text =
                strictDecode(bytes = bytes, charset = Charset.forName("windows-1252")) ?: reject(MemberImportFileError.UNSUPPORTED_ENCODING)
            DecodedFile(text = text, encoding = MemberImportEncoding.WINDOWS_1252, guessed = requested == null)
        }
    if (decoded.text.isBlank()) reject(MemberImportFileError.EMPTY)
    return decoded
}

/** Counts `;`, `,` and TAB on the header line outside quotes; a tie (or none) is `;`. */
internal fun detectSeparator(text: String): Char {
    val counts = IntArray(SEPARATORS.size)
    var inQuotes = false
    for (c in text) {
        if (c == '"') {
            inQuotes = !inQuotes
        } else if (!inQuotes) {
            if (c == '\n' || c == '\r') break
            val index = SEPARATORS.indexOf(c)
            if (index >= 0) counts[index]++
        }
    }
    val best = counts.indices.maxByOrNull { counts[it] } ?: 0
    return SEPARATORS[best]
}

/** Header plus data rows under the hard limits of [MemberImportLimits]. Throws [MemberImportFileRejected]. */
internal fun parseImportTable(
    text: String,
    separator: Char,
): ParsedTable {
    fun reject(error: MemberImportFileError): Nothing = throw MemberImportFileRejected(error)
    val table =
        try {
            DelimitedCsvParser.parse(
                text = text,
                delimiter = separator,
                limits =
                    ParseLimits(
                        maxRows = MemberImportLimits.MAX_ROWS + 1,
                        maxColumns = MemberImportLimits.MAX_COLUMNS,
                        maxFieldChars = MemberImportLimits.MAX_FIELD_CHARS,
                    ),
            )
        } catch (e: CsvLimitExceeded) {
            reject(
                when (e.kind) {
                    CsvLimitKind.ROWS -> MemberImportFileError.TOO_MANY_ROWS
                    CsvLimitKind.COLUMNS -> MemberImportFileError.TOO_MANY_COLUMNS
                    CsvLimitKind.FIELD_CHARS -> MemberImportFileError.FIELD_TOO_LONG
                    CsvLimitKind.UNTERMINATED_QUOTE -> MemberImportFileError.UNTERMINATED_QUOTE
                },
            )
        }
    val headers = table.firstOrNull()?.map { it.trim() }.orEmpty()
    if (headers.all { it.isEmpty() }) reject(MemberImportFileError.EMPTY)
    if (headers.any { it.length > MemberImportLimits.MAX_HEADER_CHARS }) reject(MemberImportFileError.FIELD_TOO_LONG)
    // Trailing unnamed columns are common in spreadsheet exports; only a repeated NAME is ambiguous.
    val named = headers.filter { it.isNotEmpty() }.map { it.lowercase() }
    if (named.size != named.toSet().size) reject(MemberImportFileError.DUPLICATE_HEADER)
    val rows =
        table.drop(1).mapIndexedNotNull { index, cells ->
            if (cells.isEmpty()) null else ImportRecord(recordNumber = index + 1, cells = cells)
        }
    if (rows.isEmpty()) reject(MemberImportFileError.EMPTY)
    return ParsedTable(headers = headers, rows = rows)
}
