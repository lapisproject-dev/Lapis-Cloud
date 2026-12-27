package network.lapis.cloud.client

import io.kvision.i18n.gettext
import io.kvision.i18n.tr

/** V1.9.404: the one source of the texts why a reversal is not possible; used by the journal detail and by the RPC error texts. */
internal fun reversalRefusalText(
    reason: String?,
    hasSourceWorkflow: Boolean = false,
): String? =
    when (reason) {
        "IS_REVERSAL" -> tr("Ein Storno kann nicht storniert werden. Ist das Storno falsch, buchen Sie den Vorgang neu.")
        "ALREADY_REVERSED" -> tr("Diese Buchung wurde inzwischen bereits storniert.")
        "SOURCE_OWNED" ->
            if (hasSourceWorkflow) {
                tr("Diese Buchung gehört zu einem anderen Vorgang. Stornieren Sie sie dort.")
            } else {
                tr("Diese Buchung gehört zu einem anderen Vorgang und kann hier nicht storniert werden.")
            }
        "CHAPTER_DONATION" -> tr("Spenden können nur auf Bundesebene gebucht werden.")
        "CERTIFIED" -> tr("Diese Spende ist bereits bescheinigt und kann nicht storniert werden.")
        "DONATION_YEAR_CLOSED" -> tr("Das Jahr dieser Spende ist abgeschlossen. Sie kann nicht mehr storniert werden.")
        else -> null
    }

/** "Storniert" / "Storno" or `null` for an entry outside a pair. */
internal fun journalStateText(
    reversedByEntryId: String?,
    reversalOfEntryId: String?,
): String? =
    when {
        reversedByEntryId != null -> gettext("Storniert")
        reversalOfEntryId != null -> gettext("Storno")
        else -> null
    }
