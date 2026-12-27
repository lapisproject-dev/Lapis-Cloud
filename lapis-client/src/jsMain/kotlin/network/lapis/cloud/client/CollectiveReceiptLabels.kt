package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.CollectiveReceiptExclusionReason
import network.lapis.cloud.shared.domain.CollectiveReceiptRunState
import network.lapis.cloud.shared.domain.CollectiveReceiptSkipReason
import network.lapis.cloud.shared.domain.CollectiveReceiptState

// V1.9.400 -- the words of the collective receipt screen. The status words of one file must differ in every language.

internal fun receiptRunStateLabel(state: CollectiveReceiptRunState): String =
    when (state) {
        CollectiveReceiptRunState.RUNNING -> gettext("Läuft")
        CollectiveReceiptRunState.COMPLETED -> gettext("Fertig")
        CollectiveReceiptRunState.ABORTED -> gettext("Abgebrochen")
    }

internal fun receiptStateLabel(state: CollectiveReceiptState): String =
    when (state) {
        CollectiveReceiptState.PLANNED -> gettext("Ausstehend")
        CollectiveReceiptState.ISSUED -> gettext("Ausgestellt")
        CollectiveReceiptState.SKIPPED -> gettext("Übersprungen")
        CollectiveReceiptState.EXCLUDED -> gettext("Ausgeschlossen")
    }

internal fun receiptStateColor(state: CollectiveReceiptState): String =
    when (state) {
        CollectiveReceiptState.PLANNED -> "info"
        CollectiveReceiptState.ISSUED -> "success"
        CollectiveReceiptState.SKIPPED -> "warning"
        CollectiveReceiptState.EXCLUDED -> "secondary"
    }

internal fun receiptSkipReasonLabel(reason: CollectiveReceiptSkipReason): String =
    when (reason) {
        CollectiveReceiptSkipReason.CHANGED -> gettext("Die Buchungen haben sich geändert.")
        CollectiveReceiptSkipReason.NO_ADDRESS -> gettext("Es fehlt die Anschrift.")
        CollectiveReceiptSkipReason.NO_TAX_EXEMPTION -> gettext("Die Angaben zur Steuerbefreiung fehlen.")
        CollectiveReceiptSkipReason.NOTHING_LEFT -> gettext("Es ist nichts mehr zu bescheinigen.")
    }

internal fun receiptExclusionLabel(reason: CollectiveReceiptExclusionReason): String =
    when (reason) {
        CollectiveReceiptExclusionReason.SINGLE -> gettext("Bereits einzeln bescheinigt")
        CollectiveReceiptExclusionReason.COLLECTIVE -> gettext("Bereits in einer Sammelbestätigung")
        CollectiveReceiptExclusionReason.REVERSED_PAIR -> gettext("Storniert oder Storno")
        CollectiveReceiptExclusionReason.NO_INCOME -> gettext("Ohne Spendenbetrag")
    }
