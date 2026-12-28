package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.ModalSize
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import kotlinx.coroutines.launch
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.PostingDto
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.rpc.IAccountingService

private const val DATE_FIELD = "reversalDate"

/** The date range of the reversal dialog: not before the original and the lock, not after today, a donation only within its year. */
internal fun reversalDateBounds(
    original: LocalDate,
    donation: Boolean,
    lockedThrough: LocalDate?,
    today: LocalDate,
): Pair<LocalDate, LocalDate> {
    val afterLock = lockedThrough?.plus(DatePeriod(days = 1))
    val min = if (afterLock != null && afterLock > original) afterLock else original
    val yearEnd = LocalDate(original.year, 12, 31)
    val max = if (donation && yearEnd < today) yearEnd else today
    return min to max
}

internal fun mirroredPostings(postings: List<PostingDto>): List<PostingDto> =
    postings.map { it.copy(side = if (it.side == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT) }

/** V1.9.404: the reversal part of a journal entry page: pair information, the button, or the sentence why there is none. */
internal fun renderReversalSection(
    panel: SimplePanel,
    entry: JournalEntryDto,
    canBook: Boolean,
    onChanged: () -> Unit,
) {
    renderPairInfo(panel, entry)
    if (entry.status != JournalEntryStatus.POSTED || !canBook) return
    if (entry.reversible) {
        val row = panel.hPanel(spacing = 8)
        val button = row.actionButton(ActionIcon.REVOKE, tr("Stornieren"), style = ButtonStyle.OUTLINEDANGER)
        button.onClick { openReversalDialog(entry, onChanged) }
    } else {
        val hasSourceWorkflow = entry.origin == "OPEN_ITEM" || entry.origin == "TRAVEL_LTR"
        reversalRefusalText(entry.notReversibleReason, hasSourceWorkflow)?.let { text ->
            panel.div(text) { addCssClasses("text-muted small journal-reversal-refusal") }
        }
    }
}

/** The badge of a list row or page plus the link to the other half of the pair. */
internal fun renderPairBadge(
    host: Container,
    entry: JournalEntryDto,
) {
    val state = journalStateText(entry.reversedByEntryId, entry.reversalOfEntryId) ?: return
    host.statusBadge(state, "secondary")
    val other = entry.reversedByEntryId ?: entry.reversalOfEntryId ?: return
    val label = if (entry.reversedByEntryId != null) tr("Zur Storno-Buchung") else tr("Zur ursprünglichen Buchung")
    host.recordLink(label, LEDGER_JOURNAL_BASE, other).addCssClass("small")
}

private fun renderPairInfo(
    panel: SimplePanel,
    entry: JournalEntryDto,
) {
    if (journalStateText(entry.reversedByEntryId, entry.reversalOfEntryId) == null) return
    val row = panel.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    renderPairBadge(row, entry)
    val at = entry.reversedAt
    if (entry.reversedByEntryId != null && at != null) {
        val person = entry.reversedByDisplayName ?: gettext("Unbekannte Person")
        panel.div(sanitizeUntrustedI18nText(gettext("Storniert am %1 von %2.", formatSystemDateTime(at), person))) {
            addCssClasses("text-muted small")
        }
    }
    entry.reversalReason?.let { reason ->
        panel.div(sanitizeUntrustedI18nText(gettext("Grund: %1", reason))) { addCssClasses("text-muted small") }
    }
}

/** What the reversal of a donation means, plus the warning about a possible receipt from before the register (V1.9.404). */
internal fun reversalDangerNote(entry: JournalEntryDto): String? {
    if (entry.donorCategory == null && entry.donorMemberId == null && entry.externalDonorId == null) return null
    val note = gettext("Für diese Spende wird danach keine Spendenbescheinigung ausgestellt.")
    if (!entry.possibleEarlierReceipt) return note
    val warning =
        gettext(
            "Achtung: Im Dokumentenarchiv liegt eine ältere Spendenbescheinigung, die zu dieser Spende passen könnte. Prüfen Sie vor dem Stornieren den Ordner „Spendenbescheinigungen“.",
        )
    return "$note $warning"
}

private fun openReversalDialog(
    entry: JournalEntryDto,
    onChanged: () -> Unit,
) {
    val requestIds = JournalRequestIds()
    AppScope.launch {
        // Without the lock date (a refusal for this caller) there is no lower bound here; the server still checks it.
        val lockedThrough = guarded { rpcService<IAccountingService>().getFiscalLock() }?.lockedThrough
        val donation = entry.donorCategory != null
        val today = organizationToday()
        val (min, max) = reversalDateBounds(entry.entryDate, donation, lockedThrough, today)
        reasonFormDialog(
            title = tr("Buchung stornieren"),
            body = tr("Es wird eine Gegenbuchung erzeugt. Die ursprüngliche Buchung bleibt unverändert erhalten."),
            dangerNote = reversalDangerNote(entry),
            confirmLabel = tr("Storno buchen"),
            confirmStyle = ButtonStyle.DANGER,
            initialFocus = DialogFocus.FIRST_FIELD,
            reason = ReasonSpec(),
            extraFields =
                listOf(
                    ReasonFormField.Date(
                        id = DATE_FIELD,
                        label = tr("Stornodatum"),
                        min = min,
                        max = max,
                        value = if (today in min..max) today else max,
                    ),
                ),
            content = { host ->
                host.add(io.kvision.html.Div(tr("Original"), className = "fw-semibold"))
                val original = io.kvision.panel.SimplePanel()
                host.add(original)
                renderPostingsTable(original, entry.postings)
                host.add(io.kvision.html.Div(tr("Storno"), className = "fw-semibold"))
                val mirrored = io.kvision.panel.SimplePanel()
                host.add(mirrored)
                renderPostingsTable(mirrored, mirroredPostings(entry.postings))
            },
            // V1.9.405: two six-column posting tables -- the default 500 px dialog cut them off; below 1200 px they scroll sideways.
            size = ModalSize.XLARGE,
            onReload = onChanged,
        ) { values ->
            val date = values.dates.getValue(DATE_FIELD)
            val input = JournalEntryReversalInput(entryId = entry.id, reversalDate = date, reason = values.reason.orEmpty())
            reasonFormCall {
                rpcService<IAccountingService>().reverseJournalEntry(input.copy(requestId = requestIds.forReversal(input)))
                notifySuccess(tr("Die Buchung wurde storniert."))
                onChanged()
            }
        }
    }
}
