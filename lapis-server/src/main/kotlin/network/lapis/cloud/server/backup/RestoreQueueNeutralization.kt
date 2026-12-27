package network.lapis.cloud.server.backup

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import network.lapis.cloud.shared.domain.AccountingExportItemStatus
import network.lapis.cloud.shared.domain.AccountingExportRunStatus
import network.lapis.cloud.shared.domain.DeliveryStatus
import network.lapis.cloud.shared.domain.MailingMessageStatus
import network.lapis.cloud.shared.domain.WebhookDeliveryStatus

/** Marker written into the error columns of queue rows that a restore stopped. */
internal const val RESTORED_FROM_BACKUP_MARKER = "restored-from-backup"
private const val RESTORED_ERROR_CODE = "RESTORED_FROM_BACKUP"
private const val RESTORED_ITEM_MESSAGE =
    "Aus einer Sicherung wiederhergestellt. Bitte vor erneutem Senden beim Anbieter prüfen, ob der Beleg bereits übertragen wurde."

/**
 * V1.9.395 -- work that was queued when the backup was taken is never resumed by a restore: it may long have been done by the source
 * instance. Written in the SAME transaction as the row (the content checksum is computed over the original line). Finished rows stay.
 */
internal fun neutralizeQueueRow(
    table: String,
    row: JsonObject,
    now: LocalDateTime,
): JsonObject {
    fun status(column: String = "status") = (row[column] as? JsonPrimitive)?.contentOrNull
    return when (table) {
        "webhook_delivery" ->
            if (status() == WebhookDeliveryStatus.PENDING.name || status() == WebhookDeliveryStatus.DELIVERING.name) {
                row.with(
                    "status" to JsonPrimitive(WebhookDeliveryStatus.ABANDONED.name),
                    "last_error" to JsonPrimitive(RESTORED_FROM_BACKUP_MARKER),
                    "next_attempt_at" to JsonNull,
                )
            } else {
                row
            }
        "mailing_delivery_log" ->
            if ((row["delivery_status"] as? JsonPrimitive)?.contentOrNull == DeliveryStatus.PENDING.name) {
                row.with(
                    "delivery_status" to JsonPrimitive(DeliveryStatus.INTERRUPTED.name),
                    "next_attempt_at" to JsonNull,
                )
            } else {
                row
            }
        // A QUEUED message to a dynamic list has no recipient rows yet: the worker would resolve them and send.
        "mailing_message" ->
            if (status() == MailingMessageStatus.QUEUED.name) {
                row.with(
                    "status" to JsonPrimitive(MailingMessageStatus.FAILED.name),
                    "sent_at" to JsonPrimitive(now.toString()),
                )
            } else {
                row
            }
        "accounting_export_run" ->
            if (status() == AccountingExportRunStatus.PLANNED.name || status() == AccountingExportRunStatus.RUNNING.name) {
                row.with(
                    "status" to JsonPrimitive(AccountingExportRunStatus.ABORTED.name),
                    "active_key" to JsonNull,
                    "finished_at" to JsonPrimitive(now.toString()),
                )
            } else {
                row
            }
        // V1.9.400: a restored run is never continued (the worker only takes RUNNING runs); PLANNED rows stay as evidence.
        "collective_receipt_run" ->
            if (status("state") == "RUNNING") {
                row.with(
                    "state" to JsonPrimitive("ABORTED"),
                    "active_key" to JsonNull,
                    "finished_at" to JsonPrimitive(now.toString()),
                )
            } else {
                row
            }
        // V1.9.396: a PENDING notice may long have been sent by the source instance.
        "notice_delivery" ->
            if (status() == "PENDING") {
                row.with(
                    "status" to JsonPrimitive("RESTORED"),
                    "next_attempt_at" to JsonNull,
                    "claimed_at" to JsonNull,
                    "finished_at" to JsonPrimitive(now.toString()),
                )
            } else {
                row
            }
        // A retry would reopen an aborted run and send its still PENDING items (same split as AccountingExportStore.abortRun).
        "accounting_export_item" ->
            when (status()) {
                AccountingExportItemStatus.PENDING.name -> stoppedItem(row = row, status = AccountingExportItemStatus.FAILED, now = now)
                AccountingExportItemStatus.SENDING.name -> stoppedItem(row = row, status = AccountingExportItemStatus.UNKNOWN, now = now)
                else -> row
            }
        else -> row
    }
}

private fun stoppedItem(
    row: JsonObject,
    status: AccountingExportItemStatus,
    now: LocalDateTime,
): JsonObject =
    row.with(
        "status" to JsonPrimitive(status.name),
        "error_code" to JsonPrimitive(RESTORED_ERROR_CODE),
        "error_message" to JsonPrimitive(RESTORED_ITEM_MESSAGE),
        "next_attempt_at" to JsonNull,
        "finished_at" to JsonPrimitive(now.toString()),
    )

private fun JsonObject.with(vararg values: Pair<String, JsonPrimitive>): JsonObject = JsonObject(this + values)

/** Switches that start automatic mail; a restore always writes them off (V1.9.396 adds the two notice switches). */
private val RESTORE_OFF_SWITCHES =
    listOf("dunning_enabled", "receivable_dunning_enabled", "decision_notices_enabled", "appointment_reminders_enabled")

/**
 * V1.9.395 -- `dunning_enabled` and `receivable_dunning_enabled` of a restored `organization_settings` row are ALWAYS written off: the
 * pollers would send reminders for contributions and open items that may have been paid since the backup. An absent value takes the default
 * `false`; a non-boolean value is refused.
 */
internal fun withDunningSwitchesOff(row: JsonObject): JsonObject {
    var result = row
    for (column in RESTORE_OFF_SWITCHES) {
        val value = result[column]
        if (value != null && value != JsonNull) {
            val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
            if (text != "true" && text != "false") {
                throw RestoreIncompleteException(
                    "Column '$column' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                        "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
                )
            }
        }
        result = JsonObject(result + (column to JsonPrimitive(false)))
    }
    return result
}
