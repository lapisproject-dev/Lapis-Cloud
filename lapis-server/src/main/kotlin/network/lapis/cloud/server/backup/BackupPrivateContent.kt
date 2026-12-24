package network.lapis.cloud.server.backup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.crypto.SecretBoxException

/** How a bundle of format 3 carries the private texts. There is no third value: a plain-text bundle does not exist any more. */
enum class PrivateContentMode {
    /** Sealed with [BackupContentKeys]; restoring needs the key. */
    ENCRYPTED,

    /** Left out (placeholders); restoring needs no key, the texts are gone. */
    OMITTED,
}

/** Thrown for a bundle whose private-content declaration is missing, inconsistent or whose sealed values do not open. Mapped to HTTP 400. */
class PrivateContentException(
    message: String,
) : RuntimeException(message)

/** The replacement text of a direct message whose body was left out of the backup. */
internal const val OMITTED_DIRECT_MESSAGE_BODY = "(Inhalt nicht im Backup enthalten)"

internal const val SEALED_BLOB_ENTRY_PREFIX = "sealed-blobs/"

/**
 * V1.9.388 -- which values of which tables are the private texts, how they are sealed (column values: `SecretBox.seal`, blobs: `sealBytes`),
 * what binds them (the AAD names table, column and primary key, so a sealed value cannot be moved to another row or column) and what
 * replaces them in an [PrivateContentMode.OMITTED] bundle. `BackupSealedColumnTripwireTest` pins the list against the schema.
 */
internal object BackupPrivateContent {
    /** Table to the columns whose values are sealed in an ENCRYPTED bundle. */
    val SEALED_COLUMNS: Map<String, List<String>> =
        mapOf(
            "direct_message" to listOf("body"),
            "direct_message_attachment" to listOf("original_filename", "name_key", "sha256"),
            "chat_group_message" to listOf("body"),
            "meeting_preparation_note" to listOf("body"),
        )

    /** Tables whose file blobs are sealed (under `sealed-blobs/`). */
    val SEALED_BLOB_TABLES: Set<String> = setOf("direct_message_attachment")

    /** Tables whose rows are dropped completely from an OMITTED bundle. */
    val DROPPED_WHEN_OMITTED: Set<String> = setOf("direct_message_attachment", "meeting_preparation_note")

    private val SEAL_SHAPE = Regex("^v1:[A-Za-z0-9_-]+:[A-Za-z0-9_-]+$")

    fun looksSealed(value: String?): Boolean = value != null && SEAL_SHAPE.matches(value)

    fun columnAad(
        table: String,
        column: String,
        row: JsonObject,
        primaryKeyColumns: List<String>,
    ): String {
        val pk = JsonArray(primaryKeyColumns.map { row[it] ?: JsonNull })
        return "lapis-backup-v3|col|$table|$column|$pk"
    }

    fun blobAad(storageKey: String): String = "lapis-backup-v3|blob|$storageKey"

    /** Seals the private columns of [row] (a row of a sealed table; others are returned unchanged). */
    fun seal(
        table: String,
        primaryKeyColumns: List<String>,
        row: JsonObject,
        box: SecretBox,
    ): JsonObject {
        val columns = SEALED_COLUMNS[table] ?: return row
        val replaced = row.toMutableMap()
        for (column in columns) {
            val value = (row[column] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: continue
            replaced[column] =
                JsonPrimitive(
                    box.seal(
                        plaintext = value,
                        aad = columnAad(table = table, column = column, row = row, primaryKeyColumns = primaryKeyColumns),
                    ),
                )
        }
        return JsonObject(replaced)
    }

    /** Reverses [seal]; a value that is not a seal, or does not open, is a [PrivateContentException] (never the plaintext, never the crypto message). */
    fun open(
        table: String,
        primaryKeyColumns: List<String>,
        row: JsonObject,
        box: SecretBox,
    ): JsonObject {
        val columns = SEALED_COLUMNS[table] ?: return row
        val replaced = row.toMutableMap()
        for (column in columns) {
            val element: JsonElement = row[column] ?: continue
            if (element is JsonNull) continue
            val value = (element as? JsonPrimitive)?.contentOrNull
            if (!looksSealed(value)) throw PrivateContentException("Bundle holds a plain-text value in the sealed column $table.$column")
            val plain =
                try {
                    box.open(
                        sealed = value!!,
                        aad = columnAad(table = table, column = column, row = row, primaryKeyColumns = primaryKeyColumns),
                    )
                } catch (_: SecretBoxException) {
                    throw PrivateContentException("A sealed value of $table.$column could not be opened (wrong key or manipulated bundle)")
                }
            replaced[column] = JsonPrimitive(plain)
        }
        return JsonObject(replaced)
    }

    /**
     * The OMITTED form of [row], or `null` when the whole row is dropped. A direct message keeps its place with a placeholder, a text row of a
     * group chat becomes an erased message (same shape as an erased account).
     */
    fun omit(
        table: String,
        row: JsonObject,
    ): JsonObject? =
        when (table) {
            in DROPPED_WHEN_OMITTED -> null
            "direct_message" -> JsonObject(row + ("body" to JsonPrimitive(OMITTED_DIRECT_MESSAGE_BODY)))
            "chat_group_message" ->
                if ((row["kind"] as? JsonPrimitive)?.contentOrNull == "TEXT" && row["redacted_at"] is JsonNull) {
                    JsonObject(
                        row +
                            mapOf(
                                "body" to JsonPrimitive(""),
                                "redacted_at" to (row["sent_at"] ?: JsonNull),
                                "redaction" to JsonPrimitive("ERASED"),
                            ),
                    )
                } else {
                    row
                }
            else -> row
        }
}
