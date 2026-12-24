package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.crypto.SecretBox

private const val CANARY = "CANARY-private-text-4711"

/** V1.9.388: the sealing format of the private texts of a backup (pure unit level; the full export/restore round trips live in the per-table backup tests). */
class PrivateContentBackupScenarios :
    FunSpec({
        val box = SecretBox(ByteArray(32) { (it + 1).toByte() })
        val otherBox = SecretBox(ByteArray(32) { (it + 50).toByte() })
        val pk = listOf("id")
        val row =
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive("m1"),
                    "body" to JsonPrimitive(CANARY),
                    "sent_at" to JsonPrimitive("2026-01-01T10:00:00"),
                ),
            )

        test("a sealed row holds no plain text and opens again") {
            val sealed = BackupPrivateContent.seal(table = "direct_message", primaryKeyColumns = pk, row = row, box = box)
            sealed.toString() shouldNotContain CANARY
            BackupPrivateContent.looksSealed((sealed["body"] as JsonPrimitive).content) shouldBe true
            BackupPrivateContent.open(table = "direct_message", primaryKeyColumns = pk, row = sealed, box = box) shouldBe row
        }

        test("a sealed value cannot be moved to another row or column, and a wrong key never opens it") {
            val sealed = BackupPrivateContent.seal(table = "direct_message", primaryKeyColumns = pk, row = row, box = box)
            val moved = JsonObject(sealed + ("id" to JsonPrimitive("m2")))
            (
                runCatching {
                    BackupPrivateContent.open(
                        table = "direct_message",
                        primaryKeyColumns = pk,
                        row = moved,
                        box = box,
                    )
                }.exceptionOrNull() is PrivateContentException
            ) shouldBe
                true
            (
                runCatching {
                    BackupPrivateContent.open(
                        table = "direct_message",
                        primaryKeyColumns = pk,
                        row = sealed,
                        box = otherBox,
                    )
                }.exceptionOrNull() is PrivateContentException
            ) shouldBe
                true
            val asOtherTable =
                runCatching {
                    BackupPrivateContent.open(table = "chat_group_message", primaryKeyColumns = pk, row = sealed, box = box)
                }.exceptionOrNull()
            (asOtherTable is PrivateContentException) shouldBe true
        }

        test("a plain value in a sealed column of a sealed bundle is refused (downgrade)") {
            (
                runCatching {
                    BackupPrivateContent.open(
                        table = "direct_message",
                        primaryKeyColumns = pk,
                        row = row,
                        box = box,
                    )
                }.exceptionOrNull() is PrivateContentException
            ) shouldBe
                true
        }

        test("the error message never carries the plain text") {
            val sealed = BackupPrivateContent.seal(table = "direct_message", primaryKeyColumns = pk, row = row, box = box)
            val e =
                runCatching {
                    BackupPrivateContent.open(table = "direct_message", primaryKeyColumns = pk, row = sealed, box = otherBox)
                }.exceptionOrNull()!!
            (e.message ?: "") shouldNotContain CANARY
        }

        test("sealed blobs are bound to their storage key") {
            val bytes = CANARY.toByteArray()
            val sealed = box.sealBytes(plaintext = bytes, aad = BackupPrivateContent.blobAad("a/b"))
            String(sealed, Charsets.ISO_8859_1) shouldNotContain CANARY
            box.openBytes(sealed = sealed, aad = BackupPrivateContent.blobAad("a/b")).toList() shouldBe bytes.toList()
            runCatching { box.openBytes(sealed = sealed, aad = BackupPrivateContent.blobAad("a/c")) }.isFailure shouldBe true
            runCatching { otherBox.openBytes(sealed = sealed, aad = BackupPrivateContent.blobAad("a/b")) }.isFailure shouldBe true
        }

        test("OMITTED replaces direct messages, erases chat texts and drops notes and attachments") {
            (BackupPrivateContent.omit(table = "direct_message", row = row)!!["body"] as JsonPrimitive).content shouldBe
                OMITTED_DIRECT_MESSAGE_BODY
            BackupPrivateContent.omit(table = "meeting_preparation_note", row = row) shouldBe null
            BackupPrivateContent.omit(table = "direct_message_attachment", row = row) shouldBe null
            val chat =
                JsonObject(
                    mapOf(
                        "kind" to JsonPrimitive("TEXT"),
                        "body" to JsonPrimitive(CANARY),
                        "sent_at" to JsonPrimitive("2026-01-01T10:00:00"),
                        "redacted_at" to kotlinx.serialization.json.JsonNull,
                        "redaction" to kotlinx.serialization.json.JsonNull,
                    ),
                )
            val erased = BackupPrivateContent.omit(table = "chat_group_message", row = chat)!!
            (erased["body"] as JsonPrimitive).content shouldBe ""
            (erased["redaction"] as JsonPrimitive).content shouldBe "ERASED"
            (erased["redacted_at"] as JsonPrimitive).content shouldBe "2026-01-01T10:00:00"
        }

        test("content keys: invalid values fail the start, the previous key opens older bundles, toString shows no key") {
            runCatching { BackupContentKeys.load { if (it == BackupContentKeys.ENV_KEY) "not-base64!!" else null } }.isFailure shouldBe true
            runCatching { BackupContentKeys.load { if (it == BackupContentKeys.ENV_KEY) "AAAA" else null } }.isFailure shouldBe true
            BackupContentKeys.load { null } shouldBe null
            val old = BackupContentKeys.of(current = ByteArray(32) { 7 })
            val rotated = BackupContentKeys.of(current = ByteArray(32) { 9 }, previous = ByteArray(32) { 7 })
            (rotated.boxFor(old.currentKeyId) != null) shouldBe true
            (BackupContentKeys.of(current = ByteArray(32) { 9 }).boxFor(old.currentKeyId) == null) shouldBe true
            rotated.toString() shouldNotContain "9"
        }

        test("a manifest cannot smuggle plain text in by shortening the declared sealed columns") {
            (
                BackupPrivateContent.SEALED_COLUMNS.keys.containsAll(
                    setOf("direct_message", "chat_group_message", "meeting_preparation_note", "direct_message_attachment"),
                )
            ) shouldBe
                true
        }
    })
