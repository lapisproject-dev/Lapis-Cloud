package network.lapis.cloud.client

import io.kvision.form.select.select
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.domain.SeriesExtensionPreviewDto
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IEventService

private const val EXTEND_DEBOUNCE_MS = 400

/** Mirrors the server's `MAX_EXTRA_DATES_PER_REQUEST`; the server stays the gate. */
private const val CLIENT_MAX_EXTRA_DATES = 52

/**
 * V1.9.356 -- "Serie verlängern": up to a date by the series rule, or single additional dates. The list shown is the server's own preview; the
 * preview token goes back with the confirmation, so a series changed in the meantime is refused and the preview is loaded again.
 */
internal fun extendSeriesDialog(
    eventId: String,
    onExtended: () -> Unit,
) {
    val modal = Modal(caption = tr("Serie verlängern"))
    val body = modal.vPanel(spacing = 6)
    val modeSelect =
        body.select(
            options =
                listOf(
                    SeriesExtensionMode.UNTIL_DATE.name to tr("Bis Datum"),
                    SeriesExtensionMode.EXTRA_DATES.name to tr("Einzelne Termine"),
                ),
            value = SeriesExtensionMode.UNTIL_DATE.name,
        )
    val dateInput = body.localDateInput(label = gettext("Datum"))
    val addButton = body.actionButton(ActionIcon.ADD, tr("Termin hinzufügen"), style = ButtonStyle.OUTLINESECONDARY)
    val chosenBox = body.vPanel(spacing = 2)
    val templateBox = body.div { addCssClasses("text-muted small") }
    val errorBox =
        body.div {
            addCssClasses("text-danger")
            setAttribute("role", "status")
        }
    val listBox = body.vPanel(spacing = 2)
    val counterBox = body.div { addCssClasses("fw-bold") }

    val chosen = mutableListOf<LocalDate>()
    val confirmButton = newActionButton(ActionIcon.ADD, tr("Termine anlegen"), ButtonStyle.PRIMARY).apply { disabled = true }
    val cancelButton = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } }
    var preview: SeriesExtensionPreviewDto? = null
    var shownInput: SeriesExtensionInput? = null
    var handle: Int? = null
    var generation = 0
    var busy = false
    var confirmed = ConfirmOnce()

    fun mode(): SeriesExtensionMode =
        SeriesExtensionMode.entries.firstOrNull { it.name == modeSelect.value } ?: SeriesExtensionMode.UNTIL_DATE

    fun currentInput(): SeriesExtensionInput =
        if (mode() == SeriesExtensionMode.UNTIL_DATE) {
            SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = dateInput.dateOrNull())
        } else {
            SeriesExtensionInput(mode = SeriesExtensionMode.EXTRA_DATES, extraDates = chosen.toList())
        }

    fun renderPreview(dto: SeriesExtensionPreviewDto) {
        listBox.removeAll()
        dto.candidates.forEach { candidate ->
            listBox.div {
                val reason = candidate.skipReason
                calendarDayIcon()
                span(formatWeekdayDateTime(candidate.startsAt)) {
                    if (reason != null) addCssClasses("text-muted text-decoration-line-through")
                }
                if (reason != null) {
                    span(" – ")
                    span(skipReasonText(reason))
                }
            }
        }
        templateBox.content = dto.templateStartsAt?.let { gettext("Übernommen vom Termin am %1", formatWeekdayDateTime(it)) } ?: ""
        counterBox.content =
            gettext("%1 neue Termine · %2 von %3 künftigen Terminen", dto.newCount, dto.futureCountAfter, dto.maxFuture)
        untrustedContent(errorBox, dto.errors.joinToString("; "))
        dateInput.setMin(dto.minDate)
        dateInput.setMax(dto.maxDate)
        confirmButton.text = gettext("%1 Termine anlegen", dto.newCount)
        confirmButton.disabled = busy || dto.newCount == 0 || dto.errors.isNotEmpty()
    }

    fun load() {
        val mine = ++generation
        val input = currentInput()
        confirmButton.disabled = true
        AppScope.launch {
            val dto = guarded { rpcService<IEventService>().previewSeriesExtension(eventId, input) } ?: return@launch
            // A newer input has been typed meanwhile: its own answer wins.
            if (mine != generation) return@launch
            preview = dto
            shownInput = input
            renderPreview(dto)
        }
    }

    fun schedule() {
        confirmButton.disabled = true
        handle?.let { window.clearTimeout(it) }
        handle = window.setTimeout({ load() }, EXTEND_DEBOUNCE_MS)
    }

    fun renderChosen() {
        chosenBox.removeAll()
        chosen.sorted().forEach { date ->
            val row = chosenBox.hPanel(spacing = 6) { addCssClasses("align-items-center") }
            row.span(formatDate(date))
            row
                .actionButton(ActionIcon.REMOVE, tr("Entfernen"), style = ButtonStyle.OUTLINEDANGER)
                .onClick {
                    chosen.remove(date)
                    renderChosen()
                    schedule()
                }
        }
        addButton.disabled = chosen.size >= CLIENT_MAX_EXTRA_DATES
    }

    fun syncMode() {
        val extra = mode() == SeriesExtensionMode.EXTRA_DATES
        addButton.visible = extra
        chosenBox.visible = extra
    }

    addButton.onClick {
        val date = dateInput.dateOrNull() ?: return@onClick
        if (date !in chosen && chosen.size < CLIENT_MAX_EXTRA_DATES) chosen += date
        dateInput.setDate(null)
        renderChosen()
        schedule()
    }
    modeSelect.subscribe {
        syncMode()
        schedule()
    }
    dateInput.subscribe { if (mode() == SeriesExtensionMode.UNTIL_DATE) schedule() }

    confirmButton.onClick {
        val dto = preview ?: return@onClick
        val input = shownInput ?: return@onClick
        confirmed.run(confirmButton) {
            busy = true
            AppScope.launch {
                try {
                    val result = rpcService<IEventService>().extendSeries(eventId, input, dto.previewToken)
                    modal.hide()
                    showSeriesResult(updatedCount = result.affectedEventCount, skipped = result.skipped)
                    onExtended()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ConflictException) {
                    // The series changed since the preview: say so and show the current state; the button works once more.
                    notifyError(tr("Die Serie wurde inzwischen geändert. Bitte Vorschau neu laden."))
                    busy = false
                    confirmed = ConfirmOnce()
                    load()
                } catch (e: Throwable) {
                    guarded<Unit> { throw e }
                    busy = false
                    confirmed = ConfirmOnce()
                    load()
                }
            }
        }
    }

    modal.addButton(cancelButton)
    modal.addButton(confirmButton)
    syncMode()
    renderChosen()
    modal.show()
    load()
}
