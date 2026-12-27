package network.lapis.cloud.server.member.importing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportFileError
import network.lapis.cloud.shared.domain.MemberImportLimits

private fun rejection(block: () -> Unit): MemberImportFileError = shouldThrow<MemberImportFileRejected> { block() }.error

private fun parse(
    text: String,
    separator: Char = ';',
) = parseImportTable(text = text, separator = separator)

/** V1.9.401 -- decoding and parsing of an uploaded file, and every hard limit. */
class MemberImportFileTest :
    FunSpec({
        test("a UTF-8 BOM is stripped, strict UTF-8 is used and nothing is guessed") {
            val decoded = decodeImportFile(bytes = "\uFEFFName;E-Mail\nJörg;a@example.org\n".toByteArray(Charsets.UTF_8), requested = null)
            decoded.encoding shouldBe MemberImportEncoding.UTF_8
            decoded.guessed shouldBe false
            decoded.text.startsWith("Name") shouldBe true
        }

        test("bytes that are not UTF-8 are read as Windows-1252 and reported; a forced UTF-8 refuses them") {
            val bytes = "Name\nJörg\n".toByteArray(charset("windows-1252"))
            val decoded = decodeImportFile(bytes = bytes, requested = null)
            decoded.encoding shouldBe MemberImportEncoding.WINDOWS_1252
            decoded.guessed shouldBe true
            decoded.text.contains("Jörg") shouldBe true
            rejection { decodeImportFile(bytes = bytes, requested = MemberImportEncoding.UTF_8) } shouldBe
                MemberImportFileError.UNSUPPORTED_ENCODING
        }

        test("empty, UTF-16, NUL, ZIP/XLSX, PDF and oversized input are refused with their own code") {
            rejection { decodeImportFile(bytes = ByteArray(0), requested = null) } shouldBe MemberImportFileError.EMPTY
            rejection { decodeImportFile(bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 65, 0), requested = null) } shouldBe
                MemberImportFileError.UNSUPPORTED_ENCODING
            rejection { decodeImportFile(bytes = byteArrayOf(65, 0, 66), requested = null) } shouldBe MemberImportFileError.BINARY
            rejection { decodeImportFile(bytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1), requested = null) } shouldBe
                MemberImportFileError.XLSX_NOT_SUPPORTED
            rejection { decodeImportFile(bytes = "%PDF-1.7".toByteArray(), requested = null) } shouldBe MemberImportFileError.BINARY
            rejection {
                decodeImportFile(bytes = ByteArray(MemberImportLimits.MAX_BYTES.toInt() + 1) { 'a'.code.toByte() }, requested = null)
            } shouldBe
                MemberImportFileError.FILE_TOO_LARGE
        }

        test("10001 data rows, 61 columns and a field of 1001 characters abort; the limits themselves pass") {
            val ok = "a;b\n" + "1;2\n".repeat(MemberImportLimits.MAX_ROWS)
            parse(text = ok).rows.size shouldBe MemberImportLimits.MAX_ROWS
            rejection { parse(text = ok + "1;2\n") } shouldBe MemberImportFileError.TOO_MANY_ROWS
            val columns = (1..60).joinToString(";") { "c$it" }
            parse(text = "$columns\n$columns\n").headers.size shouldBe 60
            rejection { parse(text = "$columns;c61\nx\n") } shouldBe MemberImportFileError.TOO_MANY_COLUMNS
            rejection { parse(text = "a\n" + "x".repeat(1_001) + "\n") } shouldBe MemberImportFileError.FIELD_TOO_LONG
            parse(text = "a\n" + "x".repeat(1_000) + "\n").rows.size shouldBe 1
        }

        test("an unterminated quote and a duplicate header are file errors; blank header columns are tolerated") {
            rejection { parse(text = "a;b\n\"open;2\n") } shouldBe MemberImportFileError.UNTERMINATED_QUOTE
            rejection { parse(text = "Name; name\nx;y\n") } shouldBe MemberImportFileError.DUPLICATE_HEADER
            rejection { parse(text = ";\n1;2\n") } shouldBe MemberImportFileError.EMPTY
            rejection { parse(text = "a;b\n") } shouldBe MemberImportFileError.EMPTY
            parse(text = "a;;\n1;2;3\n").headers shouldBe listOf("a", "", "")
        }

        test("separator detection counts outside quotes on the header line; a tie is a semicolon") {
            detectSeparator("a;b;c\n1,2,3") shouldBe ';'
            detectSeparator("a,b,c\n") shouldBe ','
            detectSeparator("a\tb\tc\n") shouldBe '\t'
            detectSeparator("\"a;b;c\",d\n") shouldBe ','
            detectSeparator("a\n") shouldBe ';'
        }

        test("CRLF and LF are equivalent, a quoted separator or newline stays inside the field, blank lines keep the numbering") {
            val table = parse(text = "a;b\r\n\"x;y\";\"line1\nline2\"\r\n\r\n3;4\n")
            table.rows.map { it.recordNumber } shouldBe listOf(1, 3)
            table.rows[0].cells shouldBe listOf("x;y", "line1\nline2")
        }
    })
